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

## Current step: 2, a session that lasts (approved 2026-12-30, option A in 2b)

Progress: 2a, 2b and `checkSession()` are written in dsm-client and tested with `mock-nas`, from Rust and from
Kotlin. The probe for 105 is `AudioStation.Info` `getinfo`, not yet confirmed on the real NAS with an account
limited to Audio Station. The test screen is ready in the fork (automatic resume, "Kill session", "Log out").
**On the phone (2026-12-30)**, the author reports that all three tests pass on the real NAS: resume after a
restart without typing anything, and a session closed behind the library's back followed by an album, then by a
song. The log of the test screen confirms it: twice "session renewed after code 105", and the probe
(`AudioStation.Info`) tells the closed session apart as intended. A renewal costs about 1.1 to 1.5 s, almost all
of it the login. Taking up a live session at start takes 1.6 s, of which 1.1 s to list 982 APIs: asking only for
the ones used, or remembering them, would shorten it (not planned yet).
Log out works too: the password is asked again, not the OTP (criterion 4).
Left: a session ended by DSM itself (criterion 3), with the app left alone overnight.

**iOS (2026-12-30, GitHub macOS runner)**: dsm-client builds for iOS device and simulator, with
`IPHONEOS_DEPLOYMENT_TARGET` set (else aws-lc does not link). The Swift bindings compile, and the smoke test
runs on macOS over TLS checked by Apple's verifier: login, OTP, resume, renewal, logout, callbacks off the
main thread. One limit: UniFFI 0.33 does not forward the cancellation of a Swift `Task`. Nothing has run on an
iPhone yet. Whether that limit matters, or needs a cancel function of our own, is for the iOS consumer.

Question: **can an app use dsm-client for days without the user noticing that DSM sessions end?**

Today a session ends silently: calls fail, and a player receives 200 + JSON instead of audio.

### 2a. Renewal and logout, in the library

- When DSM says that the session ended, dsm-client logs in again once and replays the call. The app sees
  a slower call, not an error.
- One renewal at a time: calls that fail together wait for the same login, which runs as its own task so
  that cancelling one of them does not cancel it for the others. A call that used an older `sid` than the
  current one is replayed without a new login.
- Codes 106, 107 and 119: renew and replay. **105 means both "session closed"** (observed after a logout)
  **and "no permission"**: a cheap call every account may make (candidate: `AudioStation.Info` `getinfo`)
  tells them apart. If it works, the refusal is real and the app gets `PermissionDenied`, without any
  login. If it answers 105 too, renew and replay.
- Renewal never insists. If DSM refuses the password or asks for an OTP, dsm-client forgets the password and
  the app gets `InvalidCredentials` or `OtpRequired`: DSM blocks an address after a few failures. A network
  failure keeps everything for the next attempt.
- 107 is "closed by another login". A second 107 within a minute of a renewal is not renewed, the app gets
  `LoginRequired`: two devices must not throw each other out in a loop.
- `logout()` closes the session on the NAS and forgets the session and the password. The device token stays:
  no OTP at the next login.
- Where: `dsm-core` detects the end of a session and replays; what to log in with comes from a small trait
  implemented by `dsm-ffi`, which owns the `SecretStore` and the threads where it may block.

### 2b. Staying logged in after a restart (A chosen by the author)

Renewal needs the password. Three choices, all through the app's `SecretStore` (Android Keystore on Android);
the library itself writes nothing (ADR-0004):

| | Kept on the phone, encrypted | The user types the password |
|---|---|---|
| **A (recommended)** | Password and session | Once |
| B | Session only | Each time DSM ends the session |
| C | Nothing | At each start of the app |

With A or B, `resume()` takes up the stored session instead of opening a new one at each start, which would
leave the old ones open on the NAS. Chosen per login: `login(…, remember = true)`. The choice becomes an
ADR once it works.

### 2c. Playback

A URL given to a player contains the `sid` and dies with the session. The test screen will try a Media3
`ResolvingDataSource`: the player item only holds the song id, and the URL is asked from dsm-client when the
connection opens. The `sid` then never enters the media session (constraint F1 of the open questions).
`checkSession()` makes the cheap call above, renewing if needed, for a player error in the middle of a song.

### 2d. Bindings tested by dsm-client's own CI

- Kotlin: the smoke test written during step 1, against `mock-nas`.
- Swift, on a macOS runner: build for iOS (device and simulator), generate and compile the Swift bindings, then
  run the same smoke test on macOS. The macOS certificate verifier ignores `SSL_CERT_FILE`, so the test CA goes
  into the runner's keychain. If that does not work, the job stops at "builds and compiles" and says so.

### Added for apps

`login` gains `remember`; new `resume()`, `logout()`, `checkSession()`; new error `PermissionDenied`.

### Done when

1. Tests with `mock-nas`: renewal for each code; 50 calls failing together make one login; a changed password
   makes one attempt; a revoked token asks for an OTP; a real 105 makes no login; cancelling a call does not
   break the renewal others wait for; a password with special characters.
2. On the phone, a debug button closes the session behind the library's back (a raw logout, the captured case).
   The next tap works and the log says "session renewed after code N". Without that line, it proves nothing.
3. A session ended by DSM itself. To try: ending the connection from DSM's list of connected users, DSM's logout
   timer, restarting the Audio Station package. The log says which code the NAS sends, which settles an open
   question. If none ends it, the step closes without this and the question stays open.
4. On the phone: the app restarts without asking anything, and `logout()` makes it ask for the password.
5. The Kotlin job is green, and the Swift job at the level stated in 2d.

Dependencies: `tokio` (`sync` only) in `dsm-core`. For the tests only: Kotlin Gradle plugin, coroutines and
JNA; a macOS runner (free for a public repository), no Swift package.

Not in this step: several addresses for one NAS (goes with QuickConnect), covers, `dsm-cli`.

## Horizon (one line each, will change)

- QuickConnect and several addresses per NAS (`dsm-quickconnect`), on captured fixtures.
- More of Audio Station, as the author's own app needs it: covers, playlists, ratings, search, random,
  transcode. Each is tried in the test screen of the Sillon fork, which is a sandbox to develop dsm-client,
  not an app to finish: replacing all of its `SynoClient.kt` is not a goal.
- Hardening: stable FFI surface, CHANGELOG, release process, automatic Android init.
- Python bindings if a consumer needs them; File Station only if needed.

## Open questions

Each one is settled by evidence (fixture, live test, spike), then recorded as an ADR if it is a decision.

| Question | How to settle it |
|---|---|
| Media URL contract: `_sid` in URL or cookie, TLS trust in the player, relay headers, expired URL detection (a `sid` after logout gives 200 + error 105), URLs after an endpoint switch. Constraint: URLs that leave the app (media session, widgets, Android Auto) must not carry the `sid` (Sillon F1) | Playback step in the fork; then an ADR |
| What does a `sid` expired by timeout, or closed from DSM, answer? How long does a `format=sid` session last? | Step 2, live |
| Do API calls work with a v7 `sid` without Noise and without sending the `synotoken`? | Only if v7 is ever needed: v6 works |
| `requestFormat: JSON` encoding of string parameters | Capture or live test when first needed |
| Catalog change detection: no field known (compare `total` + ids, albums by `time`?) | Parity step |
| Artist vs album artist filters: what `artist=` matches on Album.list and Song.list | Capture in the parity step |
| Parameter escaping (`,` → `\,`) still applied on DSM 7? | Live test when a parameter with a comma is needed |
| Is an `AudioStation` session refused by other packages? | Only if File Station is needed |
| Session resume across app restarts | Step 2, part 2b |
| Minimum DSM / Audio Station versions supported (only DSM 7.4.1 captured so far) | More captures if someone has another version |
| Error 150 when switching endpoints with the same `sid` | Live test (LAN, then mobile data) |
| A `*.quickconnect.to` address typed as the NAS URL gives a `Decode` error: recognise it and resolve the ID, or refuse it with a clear message? | QuickConnect step |
| QuickConnect regional variants (`sites` redirect), relay through `request_tunnel` data | QuickConnect step |
| Relay: cookies and headers for API calls and for streams played by ExoPlayer | Live test in the fork |
| Stream URL variants (`ext` vs path suffix) with ExoPlayer / AVPlayer | When covers and players are done in the fork |
| Playlist append with `updatesongs` `offset=-1`, `limit=0` | Live test (parity step) |
| `profil.json` read through File Station by the fork | Parity step |
| LAN access by IP to a NAS with a valid public certificate (DDNS name), refused today: check the certificate against the expected DDNS name? The author's NAS is in this case | Step with several addresses per NAS |

## Research and experiments (pick when a step needs them)

- mitmproxy (or HAR export) in front of the current fork and the Audio Station web UI:
  exact call traces as a parity checklist.
- virtual-dsm (DSM in Docker/KVM): several DSM versions without hardware, if Audio Station installs.
- N4S4 and hacf-fr issues: when Noise became mandatory and for which session types.
- Production Rust + UniFFI projects (matrix-rust-sdk, Mozilla application-services, Bitwarden SDK):
  AAR/XCFramework packaging, tokio runtime, error mapping, binary size.
