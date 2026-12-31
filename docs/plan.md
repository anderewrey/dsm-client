# Plan

Working document, rewritten freely. Only the current and next steps are detailed. Durable decisions
live in `docs/adr/`, facts about DSM in `spec/` (with their status), scope and rules in `CLAUDE.md`.

Each step answers one question, is time-boxed, and is approved once (dependencies included).
Open questions do not block: they wait here until a step produces the evidence to settle them.

## Done: step 0, capture (2026-11-30)

`tools/capture` captured the author's NAS; anonymized fixtures are committed in
`fixtures/dsm-7.4.1-90080-Update-2/`, and what they prove is listed in `spec/sources.md` §0.
Main surprises: a `sid` used after logout gives error 105 (not 106/119), v7 login succeeds without
the Noise handshake,
`sort_by=random` breaks `total`, transcode works without the path suffix.

## Done: step 1, UniFFI spike (2026-12-30)

An Android app logs in, lists albums and songs and plays a song from the real NAS through dsm-client:
ADR-0001 accepted for Android. The surface is in `crates/dsm-ffi`; the test screen is "DSM spike" in the
Sillon fork ("Sillon TEST" app). What it taught:

- Sizes (arm64-v8a, stripped): `libdsm_ffi.so` 3.6 MB, JNA 0.18 MB; 16 KB page aligned.
- Times on the phone: library load + JNI init 37.5 ms, first `discover` 1358 ms (one run), calls on an open
  connection 86 to 190 ms. In the fork's CI, dsm-client takes about 20 s to build with a warm cache.
- The Kotlin bindings must be compiled by dsm-client itself: a field called `message` broke them, and
  only the fork noticed.
- Without `DsmAndroid.init(context)` the first HTTPS connection panics. Android is the only platform
  that needs such a call; the packaged library should do it by itself.
- Spaces must be sent as `%20` (see `spec/sources.md`).
- Distribution: no Maven for now (author's decision). The fork builds dsm-client from source at a pinned
  commit; a zip attached to a GitHub release is the next option if that becomes a burden.
- Not confirmed: the order of the songs in an album, the delay between the tap and the sound.

## Done: step 2, a session that lasts (2026-12-30)

An app uses dsm-client without the user noticing that sessions end. Tested with `mock-nas` from Rust, Kotlin and
Swift, and on the phone against the real NAS. What it taught:

- The real NAS answers 105 to a closed session; `AudioStation.Info` `getinfo` tells it from a missing permission.
- **A session left alone for 8 h 39 overnight was still alive.** No session ended by DSM itself was seen, so the code
  it would answer, and how long a session lasts, stay open questions.
- Resume after a restart without typing anything; log out asks for the password again, not for the OTP.
- Times on the phone: renewal 1.1 to 1.5 s, almost all of it the login. Start of the app 1.6 to 3.7 s, of which 0.7
  to 2.4 s to connect and list 982 APIs. Step 3a shows that at home
  the list itself takes 0.1 s: most of it is the first connection of the app. Not explained. A song starts 0.45 s after the tap.
- iOS: builds for device and simulator, with `IPHONEOS_DEPLOYMENT_TARGET` set (else aws-lc does not link). The Swift
  bindings pass the smoke test on macOS. UniFFI does not forward the cancellation of a Swift `Task`. Nothing has run
  on an iPhone.
- Keeping the password and the session in the app's `SecretStore`: ADR-0007.

## Done: step 3a, what can reach the NAS (2026-12-30)

Two probes from the test app, at home on Wi-Fi and on mobile data. All the addresses given by QuickConnect work over
HTTPS with a valid certificate, for dsm-client and for the platform's HTTP client. Facts and times in
`spec/sources.md` §3.3. What it decides:

- The LAN works with a name of Synology's: no need to trust anything special, and the player can use it.
- Relay: only the address on its own port. The web portal's is decrypted by Synology, so it is never used.
- At home, the LAN is not faster than the external address: no need to prefer it, the first to answer wins.

The log of the test app no longer masks names and IPs (author's choice: it is a development tool). Session ids stay
masked. Nothing changes for the repository, which is public: no real name, ID or IP in it.

## Done: step 3b, one NAS, several addresses (2026-12-30)

With a QuickConnect ID given once, the author listens at home and outside without logging in again. The design is in
`docs/architecture.md`, the facts in `spec/sources.md` §3.3. On the phone, against the real NAS:

- One login with an OTP, then none: by the LAN, Wi-Fi cut during a song, back on Wi-Fi, by the relay, by the LAN again,
  all with the same session.
- Relay: login, albums, songs, skips of 60 s. Music starts 0.6 to 1.4 s after the tap, against 0.4 to 1.1 s directly.
- The start of the app takes 1.3 to 1.7 s, most of it in its first connection. Not explained.

Closed by the author without a whole song through the relay, which was used for about a minute. If music stops there one
day, look first for a connection cut (a `getinfo` in the middle of the song in the log), a tunnel that expires, or a
speed that drops. Decisions: ADR-0008.

## Done: step 3c, finishing touches (2026-12-30)

- **One field.** `DsmClient(nas, …)` takes an address or a QuickConnect ID; `DsmClient.quickConnect` is gone. The ID is
  taken out of any `quickconnect.to` address, the web portal's included, because Synology decrypts what goes through
  the portal. Typing an ID is the choice ADR-0005 asks for.
- **`networkChanged()`**, called by the app: the next call and those under way look for the NAS at once, without the 3 s
  of silence. With a single address, a call under way is made again on a new connection.
- **Test app only:** the account, password and OTP fields are declared as such to password managers. For the OTP the
  hint is `2faAppOTPCode`, not Compose's `SmsOtpCode`. Which manager offers the code is not up to the app: KeePassDX
  looks for this hint, Bitwarden for Android knows no OTP field and copies the code instead (sources read 2026-12-30).

Seen on the phone with the APK v13: login by the ID and by an address, OTP asked for each new form of the address (the
test app keeps one store per text typed), a wrong OTP refused then a good one accepted.

Closed by the author without more tests on the phone. Not measured there: how fast the music is back with
`networkChanged()` (4.1 s without it; tested with `mock-nas` only), and what Bitwarden and the keyboard offer.

The whole CI passes with these changes, Swift included (`05c71b2`). GitHub often has no macOS machine: the Swift job is
then cancelled after 15 min, which says nothing of the code.

## Current step: 4, the author's folders in an existing player

Question: can the author listen to the NAS in a player that already exists, browsing by folder, without a music app to
maintain and with nothing more installed on the NAS? The collection is organised by folder and its tags are often
wrong. The player must be free, show folders first, and give each song of a mixed folder its own title and artist.
No new dependency. Search, playlists and album covers wait.

- **4a, capture:** done (2026-12-30), from the test app. Folders are listed one at a time in about 0.1 s, so an app can
  browse without a catalog; the whole collection with its paths takes about 6 s for 7642 songs, if an app needs one.
- **4b, throwaway integration:** done (2026-12-30), in the test app of the Sillon fork. Android's own `DocumentsProvider`
  shows the NAS as a folder that players can open; dsm-client gives the URLs, the provider reads the bytes, and the
  `sid` stays in the app. A foreground service keeps the app alive while the player reads.
- **4c, dsm-client:** `listFolder(folderId?, offset, limit)`, and the path and size of a song. Tested with `mock-nas` from
  Rust and Kotlin, and used by the test app instead of its raw call. No folder cover: the NAS answered 404 for the
  folder tried. No list of every song either, until an app needs a catalog.
- **4d, the whole collection** in the player: the author used Fermata in the car the same day, and it worked well. In
  the log of that trip:
  - No read failed, and the app stayed alive in the background for the 80 minutes of the log.
  - Wi-Fi was lost while a song was open; the following ones opened on mobile data. No block had to be asked for twice, so
    the recovery after a cut has still not been seen on a phone.
  - On mobile data a song's first bytes come in 0.3 to 1.6 s, against 0.1 to 0.3 s at home. Some later reads also wait
    1 to 1.6 s, while the player fills its buffer.
  - Fermata sometimes opens the same song four to nine times within a few seconds, at home and in the car. Not explained
    (a seek opens the file again, but the log does not tell seeks). Each time the data comes at once, so it only costs traffic.

  That trip was with the version before `listFolder`: the next one uses it. To be observed in normal use, without a test
  session: a song that follows by itself with the screen off, a badly tagged folder, and `listFolder` on the phone.

Decided with it: ADR-0009, proposed, and ADR-0010: the app that holds the provider is a product of this repository.

- **4e, the app moves here:** in progress (2026-12-31). `apps/android`, "DSM Audio", takes over from the test app of the fork:
  same provider, a new screen, addresses masked in the log. It has a new identifier, so the author logs in, picks the
  folders and lets Musicolet scan once more. The first APK waits for the signing key (`apps/android/README.md`), which the
  author will make later. Not run on a phone yet.

- **4f, playlists:** written (2026-12-31, asked by the author), not tried on a NAS or a phone.
  - `listPlaylists` and `listPlaylistSongs`, from `Playlist.list` and `Playlist.getinfo`. The answer of `getinfo` is *reported*
    (Sillon uses it), and `mock-nas` imitates it: no fixture yet. `tools/capture --playlists` makes one, when the author is at
    a computer. The first use on the phone will tell sooner if it is wrong.
  - In DSM Audio, a second entry in Android's picker, with a folder per playlist. The ids begin with `playlists:/`, those of the
    music folders do not change. The displayed name of a song begins with its rank, its id does not.
  - Why not an `.m3u` per playlist, pointing at the songs of the music folders: Fermata joins the path of a song to the address
    of the folder, which means nothing for a folder of another app (from its code). Musicolet has
    "External playlists", which import a file into a playlist of its own (tried by the author, 2026-12-31): probably a copy, to
    import again after each change on the NAS. It exports them too. Two
    exports of the author (2026-12-31): a line is `<folder>/<file>`, with no address and no document id. *Hypothesis*: it is the
    displayed name of the folder picked in Musicolet, then the path below it. The other rules fit less: our ids then began
    with `Dossiers/`, which is not in the line, and one of the lines has a folder more than the other, so the first part is not
    just dropped. It is not relative to the file either, if the song is on the NAS: nothing can be saved next to it.
    So a line depends on the folder picked: the same song is `Artist/Album/01.mp3` from `Artist`, and `Album/01.mp3` from
    `Album`. The app does not know which one was picked. Before any code, to know: that the export was of NAS songs, that a
    file imported again finds and plays them, and whether a line with more folders than the pick is still found.
    If all is well, the files would best be saved by the app to a folder of the phone, or shown in the playlists storage: which
    of the two Musicolet's import accepts is open. The numbered folders stay in any case.
  - To see on the phone, in normal use: the order in Musicolet and in Fermata, whether Musicolet shows the songs twice, and
    whether it notices a playlist that changed.

Players, from their sources (2026-12-30; foobar2000 from its forum; tried with our provider: Fermata, and the start of a
Musicolet scan):

- [Fermata](https://github.com/AndreyPavlenko/Fermata) (GPL-3.0, active) is the first choice. It is made for folders,
  remembers the last song of each, opens any folder of the system picker, and lists a folder only when it is opened. It
  asks the provider itself for title, artist, album and duration, so no file has to be read to show them, and it can
  show file names instead of titles.
- [Symphony](https://github.com/zyrouge/symphony) (AGPL-3.0) opens such folders too, but reads the tags in every file
  of the collection during its scan: slow through the network.
- [foobar2000](https://play.google.com/store/apps/details?id=com.foobar2000.foobar2000) (free, closed source) is the next one to try: its author
  [opened it to folders of other apps](https://hydrogenaudio.org/index.php/topic,128884.0.html), and a user reports
  browsing one without a scan. Whether its folder view shows titles or file names is not known.
- [Resonus](https://github.com/juananzzz/resonus) (GPL-3.0) lists such folders, but keeps only the entries whose
  document id ends with an audio extension: ours do since v18, not tried yet. It also makes each folder an album.
- Musicolet (free, closed source, local files) accepts our folder and finds the songs, but opens each one. 1316 songs took
  22 min, two at a time, 2 s and 0.4 MB asked for each, so about 2 h 10 for the whole collection; the author stopped it.
  With less read ahead (v16), 0.5 to 0.6 s each: 1 h to 1 h 15. It shows the id of the chosen folder as a path. A stopped scan starts
  over. The
  author's verdict (2026-12-30, v21): it works, with the tree of folders, the albums and the artists, from three folders
  chosen apart; the first scan of a large folder is too long.
  From the trace of its calls (v19, 2026-12-30, 85 songs in 47 s):
  - It lists a folder with the id, name, type and modified date, not the size, and looks for a `.nomedia` file. So the date
    is the only sign of a changed file it has, and ours is empty. DSM gives none in the Audio Station answers captured;
    File Station would. Not needed for speed: a second scan, when it started again, listed the 85 songs and read none of
    them again. The other side, not tried: it may not notice a song whose tags were changed.
  - It plays: three songs in turn were read from their start, each held open until the next one (8 to 10 s).
  - It opens songs again to show them, for their cover it seems, and the song being played 7 or 8 times within 2 s. Each
    opening downloaded the same blocks again. Since v21 the test app keeps them in memory, 32 MB and 10 min at most, for
    every player; the gain is not measured yet.
  - It opens every song to read its start (the tags), its end, then about 32 KB at four places further on.
  - It asks `findDocumentPath` for the chosen folder within itself, is refused, and goes on: the answer would only repeat
    the id it has. Not worth adding.
  - One block failed and came back at the second attempt, without the player seeing it: the first recovery seen on a phone.
  - Almost all of a first scan is waiting for the NAS. Measured on 769 songs (v21): 1.06 s per song, two at a time, for
    about 7 blocks fetched one after the other, 85 to 95 ms each. The same 14 songs read again from the memory of the
    test app took 0.4 s instead of 6.3 s. The songs come in the order of our listing (781 times out of 781), and each is
    read at its start, at 20, 40, 60 and 80 %, and, by one of the two scanners of Musicolet, at its end.
  - So since v22 the test app fetches the next four songs ahead once it recognises a scan, four requests at a time, only on
    an unmetered network and while no song plays. Measured on the phone: 275 songs never scanned before in 79 s, 0.29 s per
    song instead of 0.43 to 0.54 s (v21, other folders), 1.04 MB downloaded per song, no failed read.
  - What is left is the NAS or the network answering, about 28 blocks (3.6 MB) per second, and the change of folder: the
    songs of the next folder are not known in advance, and the first one of each takes 0.7 s instead of about 0.2 s. More
    requests at a time might help; not worth it for a scan that is done once.
  - Musicolet also opens a few songs in a row to show their covers. v22 took this for a scan and prepared songs for nothing;
    v23 waits until a song of the row was read at four places or more.
- [Auxio](https://github.com/OxygenCobalt/Auxio) (GPL-3.0) accepts such folders, but has no folder view.
- If no player fits: a small OpenSubsonic server on the phone, in front of dsm-client, for free players such as Tempus.

## Horizon (one line each, will change)

- More of Audio Station: search, album covers, playlists, ratings, random, transcode. Each is tried in the test app of
  the Sillon fork, which is a sandbox to develop dsm-client, not an app to finish: replacing all of its
  `SynoClient.kt` is not a goal.
- Listening offline, once the player is chosen (asked by the author, 2026-12-30). It belongs to the small app that holds
  the provider: it keeps songs on the phone, those played and the folders marked for it, and the player sees the same
  folder. It also keeps the list of folders and songs, and shows all of it offline, so that no player takes the missing
  songs for deleted ones. dsm-client does not change (ADR-0002).
- Hardening: stable FFI surface, CHANGELOG, release process, automatic Android init.
- Python bindings if a consumer needs them; File Station only if needed.

## Open questions

Each one is settled by evidence (fixture, live test, spike), then recorded as an ADR if it is a decision.

| Question | How to settle it |
|---|---|
| Media URL contract: `_sid` in URL or cookie, TLS trust in the player, expired URL detection (a `sid` after logout gives 200 + error 105), URLs after an endpoint switch. Constraint: URLs that leave the app (media session, widgets, Android Auto) must not carry the `sid` (Sillon F1) | Playback step in the fork; then an ADR |
| What does a `sid` expired by timeout, or closed from DSM, answer? How long does a `format=sid` session last? At least 8 h 39 without use | The log of the test app, over time |
| After the phone is removed from DSM's trusted devices: does its open session go on, and is an OTP asked once it ends? The library then forgets the login (tested with the mock only). The NAS decides: no "forget this device" option in the library (2026-12-30) | If the need arises: remove the device in DSM, cut its connection there, tap an album, read the log |
| Do API calls work with a v7 `sid` without Noise and without sending the `synotoken`? | Only if v7 is ever needed: v6 works |
| `requestFormat: JSON` encoding of string parameters | Capture or live test when first needed |
| Does a song keep its id after Audio Station indexes the collection again? | Compare two captures; matters as soon as an integration keeps ids |
| Folder covers: `getfoldercover` gave 404 for the folder tried. No cover there, or a missing parameter? | Capture with a folder that has a cover in Audio Station; else use the cover of a song |
| Catalog change detection: no field known (compare `total` + ids, albums by `time`?) | When the app needs it |
| Artist vs album artist filters: what `artist=` matches on Album.list and Song.list | When browsing by artist is added |
| Parameter escaping (`,` → `\,`) still applied on DSM 7? | Live test when a parameter with a comma is needed |
| Is an `AudioStation` session refused by other packages? | Only if File Station is needed |
| Minimum DSM / Audio Station versions supported (only DSM 7.4.1 captured so far) | More captures if someone has another version |
| Stream URL variants (`ext` vs path suffix) with ExoPlayer / AVPlayer | When covers and players are done in the fork |
| Playlist append with `updatesongs` `offset=-1`, `limit=0` | Live test (when playlists are added) |
| `profil.json` read through File Station by the fork | When the app needs it |

## How the phone tests go

The CI builds DSM Audio at each push, signed with the author's key, and the run's page gives it as an `.apk`, without a zip.
The author uses it, then sends the log saved from its log screen. The log masks addresses and sessions. A build with
`-PtracePlayers=true` also tells the names of folders and files: nothing from such a log goes in a repository.

The fork `anderewrey/sillon` holds the earlier test app ("Sillon TEST", last one v23), with test buttons that DSM Audio does not
have: relay only, end of session, capture of folders. It pins a dsm-client commit in `dsm-client.properties`. The original
project, `Inobody92/sillon`, is never touched.

## Research and experiments (pick when a step needs them)

- mitmproxy (or HAR export) in front of the current fork and the Audio Station web UI:
  exact call traces as a parity checklist.
- virtual-dsm (DSM in Docker/KVM): several DSM versions without hardware, if Audio Station installs.
- N4S4 and hacf-fr issues: when Noise became mandatory and for which session types.
- Production Rust + UniFFI projects (matrix-rust-sdk, Mozilla application-services, Bitwarden SDK):
  AAR/XCFramework packaging, tokio runtime, error mapping, binary size.
