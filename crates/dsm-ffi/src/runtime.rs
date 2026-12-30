// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! The tokio runtime owned by the library.
//!
//! UniFFI polls an async function on the thread of the foreign caller. Apps call from their UI
//! thread, so the work itself (network, TLS, JSON) runs here and the caller only waits.

use std::future::Future;
use std::sync::OnceLock;

use tokio::runtime::{Builder, Runtime};
use tokio::task::JoinHandle;

fn runtime() -> &'static Runtime {
    static RUNTIME: OnceLock<Runtime> = OnceLock::new();
    RUNTIME.get_or_init(|| {
        Builder::new_multi_thread()
            // The work is mostly waiting for the NAS; two threads keep one free if a callback
            // implemented by the app is slow.
            .worker_threads(2)
            .thread_name("dsm-client")
            .enable_all()
            .build()
            .expect("cannot start the dsm-client threads")
    })
}

/// Runs `work` on the library's threads. Dropping the returned future cancels the work.
pub(crate) async fn run<T: Send + 'static>(work: impl Future<Output = T> + Send + 'static) -> T {
    let mut task = AbortOnDrop(runtime().spawn(work));
    match (&mut task.0).await {
        Ok(value) => value,
        // The runtime is never shut down and only a drop aborts, so this is a panic: pass it on.
        Err(e) => std::panic::resume_unwind(e.into_panic()),
    }
}

/// Runs a callback of the app that may be slow (disk, keystore) without holding up the library's
/// threads. To be called from [`run`]; once started, the callback goes to its end.
pub(crate) async fn blocking<T: Send + 'static>(
    callback: impl FnOnce() -> T + Send + 'static,
) -> T {
    match runtime().spawn_blocking(callback).await {
        Ok(value) => value,
        Err(e) => std::panic::resume_unwind(e.into_panic()),
    }
}

/// Runs a quick callback of the app soon, for functions that run on the caller's thread.
pub(crate) fn later(callback: impl FnOnce() + Send + 'static) {
    runtime().spawn(async move { callback() });
}

/// Dropping a tokio `JoinHandle` leaves its task running; a cancelled call must stop.
struct AbortOnDrop<T>(JoinHandle<T>);

impl<T> Drop for AbortOnDrop<T> {
    fn drop(&mut self) {
        self.0.abort();
    }
}
