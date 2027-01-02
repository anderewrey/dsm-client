// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Where the NAS is: at the address the app gave, or at the first of several that answers.
//!
//! The certificate is checked against the name used at every connection. Another machine that has
//! the NAS's LAN address on some other network fails that check, and never receives a password or a
//! session id.

use std::collections::HashSet;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant};

use tokio::sync::watch;
use tokio::task::JoinSet;
use tokio::time::{sleep, sleep_until};
use url::Url;

use crate::DsmError;
use crate::client::Client;
use crate::discovery::ApiRegistry;
use crate::log::LogLevel;
use crate::session::Work;

/// How long the addresses of a stage have before those of the next one are tried too.
const HEAD_START: Duration = Duration::from_secs(3);

/// How long a call may wait at one address before the NAS is looked for at the others too. The LAN
/// address does not refuse a phone that left home: it says nothing.
const PATIENCE: Duration = Duration::from_secs(3);

/// How the NAS is reached.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Route {
    /// An address on the NAS's own network.
    Lan,
    /// Any other address of the NAS, including one typed by the user.
    Direct,
    /// Through a server of Synology: slower.
    Relay,
}

impl Route {
    /// The LAN, then any direct address, then the relay.
    fn beats(self, other: Self) -> bool {
        let rank = |route| match route {
            Self::Lan => 0,
            Self::Direct => 1,
            Self::Relay => 2,
        };
        rank(self) < rank(other)
    }
}

/// One address of the NAS: `https://host[:port]`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Address {
    pub route: Route,
    pub url: String,
}

/// The ways to learn addresses, in the order they are used.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Stage {
    /// Those kept from an earlier search. Nothing is asked to anyone.
    Remembered,
    /// The direct addresses Synology's directory knows.
    Directory,
    /// Synology's relay.
    Relay,
}

/// Gives the addresses to try. Implemented outside of dsm-core, which knows nothing of QuickConnect.
pub trait Locator: Send + Sync {
    fn addresses(&self, stage: Stage) -> Work<'_, Result<Vec<Address>, DsmError>>;

    /// While the relay is in use, how often to try the direct addresses again.
    fn relay_patience(&self) -> Duration {
        Duration::from_secs(5 * 60)
    }
}

/// What a client talks to.
#[derive(Clone)]
pub enum Nas {
    /// Always the same address: `https://host[:port]`.
    At(String),
    /// The first address that answers; another one when it stops answering.
    Find(Arc<dyn Locator>),
}

impl From<&String> for Nas {
    fn from(url: &String) -> Self {
        Self::At(url.clone())
    }
}

impl From<&str> for Nas {
    fn from(url: &str) -> Self {
        Self::At(url.to_owned())
    }
}

/// The address in use, and the APIs found there.
pub(crate) struct Connection {
    pub route: Route,
    pub webapi: Url,
    pub registry: RwLock<Option<Arc<ApiRegistry>>>,
    /// An API was not in `registry`: it may have started since.
    pub api_missing: AtomicBool,
    /// The network changed since: the NAS may be somewhere else.
    pub doubtful: AtomicBool,
    /// When the direct addresses were last tried. Only matters on the relay.
    direct_tried: Mutex<Instant>,
}

impl Connection {
    pub fn new(address: &Address) -> Result<Self, DsmError> {
        let invalid = |e: url::ParseError| DsmError::InvalidUrl(e.to_string());
        let mut base = Url::parse(&address.url).map_err(invalid)?;
        if base.scheme() != "https" || base.host_str().is_none() {
            return Err(DsmError::InvalidUrl(
                "expected https://host[:port]".to_owned(),
            ));
        }
        if !base.path().ends_with('/') {
            let path = format!("{}/", base.path());
            base.set_path(&path);
        }
        Ok(Self {
            route: address.route,
            webapi: base.join("webapi/").map_err(invalid)?,
            registry: RwLock::new(None),
            api_missing: AtomicBool::new(false),
            doubtful: AtomicBool::new(false),
            direct_tried: Mutex::new(Instant::now()),
        })
    }

    pub fn endpoint(&self, path: &str) -> Result<Url, DsmError> {
        let url = self
            .webapi
            .join(path)
            .map_err(|e| DsmError::InvalidUrl(e.to_string()))?;
        // Paths come from the NAS: an absolute one must not send a session elsewhere.
        if url.origin() != self.webapi.origin() {
            return Err(DsmError::Decode("API path on another host".to_owned()));
        }
        Ok(url)
    }

    pub fn known_registry(&self) -> Option<Arc<ApiRegistry>> {
        self.registry.read().unwrap().clone()
    }
}

type Found = Result<Arc<Connection>, DsmError>;

/// The address that answered first, and the others that were tried with it and may still answer.
struct Winner {
    nas: Arc<Connection>,
    others: JoinSet<Found>,
}

/// At most one search runs at a time; calls that need one wait for its outcome.
pub(crate) type Search = Option<watch::Receiver<Option<Found>>>;

impl Client {
    /// How the NAS is reached now; `None` before it is found, and after it is lost.
    pub fn route(&self) -> Option<Route> {
        self.current().map(|nas| nas.route)
    }

    pub(crate) fn current(&self) -> Option<Arc<Connection>> {
        self.0.nas.read().unwrap().clone()
    }

    pub(crate) async fn connection(&self) -> Found {
        let nas = match self.current() {
            Some(nas) if self.0.locator.is_some() && nas.doubtful.load(Ordering::SeqCst) => {
                self.search(Some(&nas)).await?
            }
            Some(nas) => nas,
            None => self.search(None).await?,
        };
        self.leave_relay(&nas);
        Ok(nas)
    }

    /// Where to try again, once, what just failed at `nas` with `error`. `None` when only one
    /// address is known.
    pub(crate) async fn elsewhere(
        &self,
        nas: &Arc<Connection>,
        error: &DsmError,
    ) -> Result<Option<Arc<Connection>>, DsmError> {
        if self.0.locator.is_none() {
            return Ok(None);
        }
        self.log(LogLevel::Info, || {
            format!("the NAS no longer answers there: {error}")
        });
        self.search(Some(nas)).await.map(Some)
    }

    /// Resolves if the call at `nas` had better be made again at the address returned: the network
    /// changed, or the call lasts and another address answers meanwhile. If the NAS is found where
    /// it was, it is only slow, and the call goes on.
    pub(crate) async fn better_than(&self, nas: &Arc<Connection>) -> Arc<Connection> {
        let mut network = self.0.network.subscribe();
        // A single address: nowhere else to look.
        let mut patience = self.0.locator.is_some();
        loop {
            let changed = tokio::select! {
                _ = network.changed() => true,
                () = sleep(PATIENCE), if patience => false,
            };
            if changed {
                // The old connection is dead even if the address is still the right one.
                if let Ok(found) = self.connection().await {
                    return found;
                }
            } else {
                patience = false;
                self.log(LogLevel::Info, || {
                    "no answer yet: looking around".to_owned()
                });
                if let Ok(found) = self.search(Some(nas)).await
                    && found.webapi != nas.webapi
                {
                    return found;
                }
            }
        }
    }

    /// Finds the NAS, or waits for the search already running. It runs as its own task: cancelling
    /// a call does not stop the search other calls wait for.
    async fn search(&self, dead: Option<&Arc<Connection>>) -> Found {
        let nowhere = || DsmError::Unreachable("no address of the NAS answers".to_owned());
        let Some(locator) = self.0.locator.clone() else {
            return self.current().ok_or_else(nowhere);
        };
        let mut outcome = {
            let mut search = self.0.search.lock().unwrap();
            // Another call may have found it already.
            if let Some(current) = self.current()
                && dead.is_none_or(|dead| !Arc::ptr_eq(dead, &current))
            {
                return Ok(current);
            }
            match &*search {
                Some(running) => running.clone(),
                None => {
                    let (sender, receiver) = watch::channel(None);
                    *search = Some(receiver.clone());
                    let client = self.clone();
                    tokio::spawn(async move {
                        const ALL: [Stage; 3] = [Stage::Remembered, Stage::Directory, Stage::Relay];
                        let mut network = client.0.network.subscribe();
                        let found = loop {
                            tokio::select! {
                                biased;
                                // What was tried so far was tried on the old network.
                                _ = network.changed() => {}
                                found = client.look(&*locator, &ALL) => break found,
                            }
                        };
                        let mut search = client.0.search.lock().unwrap();
                        *search = None;
                        *client.0.nas.write().unwrap() =
                            found.as_ref().ok().map(|winner| winner.nas.clone());
                        drop(search);
                        let found = found.map(|winner| {
                            let nas = winner.nas.clone();
                            client.prefer_near(winner);
                            nas
                        });
                        let _ = sender.send(Some(found));
                    });
                    receiver
                }
            }
        };
        match outcome.wait_for(Option::is_some).await {
            Ok(found) => found.clone().unwrap_or_else(|| Err(nowhere())),
            // The task stopped without an answer.
            Err(_) => Err(nowhere()),
        }
    }

    /// Tries the addresses of each stage together, and returns the first that answers as a DSM.
    /// Those of a stage go on while the next one is asked for.
    async fn look(&self, locator: &dyn Locator, stages: &[Stage]) -> Result<Winner, DsmError> {
        let mut tried = HashSet::new();
        let mut trying: JoinSet<Found> = JoinSet::new();
        let mut last_error = None;
        let mut refusal = None;
        for (i, stage) in stages.iter().enumerate() {
            let mut asking = locator.addresses(*stage);
            let addresses = loop {
                tokio::select! {
                    biased;
                    Some(done) = trying.join_next() => match done {
                        Ok(Ok(nas)) => return Ok(Winner { nas, others: trying }),
                        Ok(Err(e)) => last_error = Some(e),
                        Err(_) => {}
                    },
                    addresses = &mut asking => break addresses,
                }
            };
            match addresses {
                Ok(addresses) => {
                    for address in addresses {
                        if tried.insert(address.url.clone()) {
                            let client = self.clone();
                            trying.spawn(async move { client.try_address(address).await });
                        }
                    }
                }
                Err(e) => {
                    self.log(LogLevel::Warn, || format!("addresses, {stage:?}: {e}"));
                    refusal = Some(e);
                }
            }
            let head_start = tokio::time::Instant::now() + HEAD_START;
            let more = i + 1 < stages.len();
            loop {
                tokio::select! {
                    done = trying.join_next() => match done {
                        Some(Ok(Ok(nas))) => return Ok(Winner { nas, others: trying }),
                        Some(Ok(Err(e))) => last_error = Some(e),
                        Some(Err(_)) => {}
                        None => break,
                    },
                    () = sleep_until(head_start), if more => break,
                }
            }
        }
        Err(match (refusal, last_error) {
            (Some(e @ DsmError::UnknownQuickConnectId), _) => e,
            (_, Some(e)) => DsmError::Unreachable(format!("no address of the NAS answers: {e}")),
            (Some(e), None) => e,
            (None, None) => DsmError::Unreachable("no address of the NAS is known".to_owned()),
        })
    }

    /// One question answers two: is this a DSM, and where are its APIs?
    async fn try_address(&self, address: Address) -> Found {
        let start = Instant::now();
        let result: Found = async {
            let nas = Connection::new(&address)?;
            self.registry(&nas).await?;
            Ok(Arc::new(nas))
        }
        .await;
        self.log(LogLevel::Info, || {
            let outcome = match &result {
                Ok(_) => "answers".to_owned(),
                Err(e) => e.to_string(),
            };
            let (route, url, ms) = (address.route, &address.url, start.elapsed().as_millis());
            format!("address: {route:?} {url}: {outcome}, {ms} ms")
        });
        result
    }

    /// Moves to the LAN address if it answers after another one won, without holding up calls. The
    /// URLs already given stay good: the other address still answers.
    fn prefer_near(&self, winner: Winner) {
        let Winner {
            mut nas,
            mut others,
        } = winner;
        if nas.route == Route::Lan || others.is_empty() {
            return;
        }
        let client = self.clone();
        let mut network = self.0.network.subscribe();
        tokio::spawn(async move {
            loop {
                let done = tokio::select! {
                    // What is tried here is tried on the old network.
                    _ = network.changed() => return,
                    done = others.join_next() => done,
                };
                match done {
                    Some(Ok(Ok(found))) if found.route.beats(nas.route) => {
                        client.move_to(&nas, found.clone());
                        nas = found;
                    }
                    Some(_) => {}
                    None => return,
                }
            }
        });
    }

    /// Only if `old` is still in use.
    fn move_to(&self, old: &Arc<Connection>, new: Arc<Connection>) {
        let mut current = self.0.nas.write().unwrap();
        if current.as_ref().is_some_and(|c| Arc::ptr_eq(c, old)) {
            self.log(LogLevel::Info, || format!("{:?} from now on", new.route));
            *current = Some(new);
        }
    }

    /// On the relay, tries the direct addresses again from time to time, without holding up calls.
    fn leave_relay(&self, nas: &Arc<Connection>) {
        let Some(locator) = self.0.locator.clone() else {
            return;
        };
        if nas.route != Route::Relay {
            return;
        }
        {
            let mut tried = nas.direct_tried.lock().unwrap();
            if tried.elapsed() < locator.relay_patience() {
                return;
            }
            *tried = Instant::now();
        }
        let (client, relay) = (self.clone(), nas.clone());
        tokio::spawn(async move {
            const DIRECT: [Stage; 2] = [Stage::Remembered, Stage::Directory];
            if let Ok(winner) = client.look(&*locator, &DIRECT).await {
                client.move_to(&relay, winner.nas.clone());
                client.prefer_near(winner);
            }
        });
    }
}
