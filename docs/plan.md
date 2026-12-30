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

## Current step: 1, UniFFI spike (approved 2026-11-30)

Progress:

- 1a in dsm-client: workspace, CI, `dsm-core` discovery (fixture tests), `dsm-ffi` with
  `DsmClient.discover`, `Logger`, `DsmError`, cancellation proof, Android init for the platform
  verifier. Done.
- 1a in the fork: `scripts/build-dsm-client.sh`, Gradle wiring, "DSM spike" debug screen, CI build
  and measurements. dsm-client is public since 2026-12-29, no deploy key needed. The library builds
  for arm64-v8a and x86_64 and the app builds with it. First sizes (R8 release profile, stripped):
  `libdsm_ffi.so` 3.39 MB arm64-v8a, 3.93 MB x86_64; JNA adds 0.18 MB per ABI; all aligned for 16 KB
  pages.
- 1a on the phone (Android 17, 2026-12-30, NAS reached by its DDNS name over TLS, certificate checked
  by Android's trust manager): `discover` works, 982 APIs, Auth max v7, 27 Audio Station APIs.
  One run, debug APK with a release `.so`: library load + JNI init 37.5 ms, client creation 19.7 ms,
  first `discover` 1358 ms (DNS, connection, TLS handshake, download and decoding included).
  Logger callbacks arrive from library threads. Cancelling the coroutine stops the Rust request
  ("dropped before completion"). Refused connections and the 10 s connect timeout come back as
  `Network` errors. Not run on the phone: repeated calls (latency once warm) and the refusal of a LAN
  IP (covered by tests on Linux).
- **1a is done (2026-12-30): none of ADR-0001's rejection criteria is met.** The author
  gave the go for 1b the same day.
- 1b in dsm-client: login (OTP, device token through `SecretStore`), `listAlbums`, `listSongs`,
  `streamUrl`. Checked against a fake DSM that verifies password, OTP, token and session, from Rust and
  from Kotlin. Not yet run against the real NAS. Beyond the approved list: the errors
  `InvalidCredentials`, `OtpRejected` and `LoginRequired`, and the `SecretStore` as a constructor
  parameter.
- 1b on the phone (2026-12-30): login on the real NAS works and lists its 720 albums. `listSongs`
  returned no song for any album tried; suspected cause: spaces sent as `+` (now `%20`, for the
  password too). Calls on an open connection take 86 to 190 ms.
- **1b works end to end on the phone (2026-12-30)**: login, albums, songs of an album, and a song
  streamed from the real NAS by ExoPlayer from `streamUrl`. This is ADR-0001's own criterion for
  Android. The fix changed two things at once (`%20`, and no more `sort_by=track`), so which one made
  the songs appear is not isolated. The device token kept through `SecretStore` survives a full stop of
  the app: no OTP at the next login. Albums come in alphabetical order. Not confirmed: the order of the
  songs in an album, the delay between the tap and the sound. FLAC cannot be tested here: the author
  has none.
- Choices made in 1b: one login request, never retried; redirects are not followed (they could carry
  the password to another host); secrets only in POST bodies; a failing `SecretStore` costs an OTP,
  never a login; a device token DSM refuses is forgotten. Audio Station calls are GETs with the `sid`
  in the query, as captured, so the `sid` can appear in the NAS's own access logs.
- There is no logout yet: each login of the test screen leaves a session on the NAS until it expires.
- The NAS now lists 982 APIs instead of the 987 captured on 2026-11-30: the list changes over time
  (update or package change, not investigated), so nothing may depend on the exact number.

Notes from 1a:

- reqwest 0.13's default rustls backend already uses `rustls-platform-verifier` and the
  `aws-lc-rs` crypto provider; `ring` is the alternative if size or the Android build demands it.
- Generated Kotlin: `suspend fun discover()`, `DsmException` sealed class, JNA direct mapping.
- The Android verifier needs `jni` 0.22 (Android-only dependency of `dsm-ffi`) for
  `DsmAndroid.init(context)`.

- Checked from a real Kotlin program on Linux (JVM, 2026-12-29, not Android): `discover` on the
  captured fixture, cancellation from a coroutine drops the Rust future (3 ms), logger callback,
  typed exceptions, 50 concurrent clients.
- UniFFI limits met: an error field cannot be called `message` (clashes with `Throwable`), and
  bindings must be generated before the library is stripped.
- Threads: UniFFI polls Rust futures on the caller's thread, so an app calling from its UI thread
  would decode JSON there. `dsm-ffi` now runs every call on its own tokio runtime (two threads) and
  aborts the work when the call is cancelled. Same behaviour for Kotlin, Swift and Python.
- Without `DsmAndroid.init(context)` the first HTTPS connection panics. Android is the only platform
  that needs such a call; the packaged library should do it by itself.
- **HTTPS only (author's decision, 2026-12-30)**: `http://` URLs are refused, tests included.
  `crates/mock-nas` is an HTTPS mock with its own CA, trusted through `SSL_CERT_FILE`, so tests go
  through the certificate verification that ships. Self-signed, expired and wrong-name certificates
  are refused, including a valid certificate reached by LAN IP (the author's case).
- Network errors no longer contain the URL: later calls carry the `sid` in it.
- Distribution: **no Maven for now (author's decision)**. The fork builds dsm-client from source at a
  pinned commit. If that becomes a burden: a zip attached to a GitHub release, with the `.so` files, the
  Kotlin sources and the R8 rules, which the app's script downloads instead of compiling.

Question: **can the Android app call a Rust core that carries the real HTTP/TLS stack, through
UniFFI, with workable async, cancellation, callbacks, size and performance?**

Two parts, 1a then 1b, with a decision to continue or stop between them:

- **1a, plumbing.** Workspace (`Cargo.toml`, `rust-toolchain.toml`, `deny.toml`, CI: fmt, clippy,
  tests, cargo-deny). `dsm-core` discovery (`SYNO.API.Info`, registry, version clamping,
  `DsmError`) on the real stack. `dsm-ffi`: one async `discover(url)`, errors mapped to Kotlin
  exceptions, a `Logger` callback called from async code. Fork: its CI builds dsm-client at a pinned
  commit with cargo-ndk and packages it in the debug APK; a debug screen calls `discover`, shows the
  result and timing, and can cancel.
- **1b, the ADR-0001 criterion**, if 1a passes: login with OTP (asked through a callback to the
  app) and device token (stored through `SecretStore`), `Album.list`, and a stream URL played by
  ExoPlayer in the fork. Tested on the step 0 fixtures, then on the real NAS by DDNS name.
  This pulls the core of the auth work forward; renewal, the 105 policy and `dsm-cli` stay in
  step 2.

What `dsm-ffi` exposes to Kotlin in this step (approving the step approves this list; anything
added later is asked for):

- 1a: a `DsmClient` object created with the NAS base URL; `discover()` (async) returning a small
  summary (number of APIs, highest Auth version, Audio Station present); a `Logger` interface the
  app implements; a `DsmError` enum, thrown as a Kotlin exception.
- 1b (surface as built: see `crates/dsm-ffi`): `login(account, password, deviceName, otpCode?)` (async), which throws `OtpRequired` when an
  OTP is needed so the app asks the user and calls again; a `SecretStore` interface the app
  implements (get, set, remove) to keep the device token; `listAlbums(offset, limit)`;
  `listSongs(album, albumArtist, offset, limit)`; `streamUrl(songId)`.

No version number and no CHANGELOG yet: the fork builds dsm-client at a pinned commit and nothing
is released. The FFI stability rule of `CLAUDE.md` starts with the first release.

Measurements, recorded here, no pass/fail threshold:

1. APK size per ABI (arm64-v8a at least, release build with R8), before and after adding dsm-client.
2. Performance: native library load time, first and later `discover` latency, login and
   `Album.list` latency in 1b; memory if visible.
3. Cancellation: cancelling the Kotlin coroutine cancels the Rust future (`Drop` log line).
4. Callbacks: `Logger` (1a), OTP prompt and `SecretStore` (1b) called from async code without crash
   or deadlock.
5. 16 KB page alignment of the `.so`. Since Android 15, devices may use 16 KB memory pages instead of
   4 KB; a native library not built for that fails to load on them, and Google Play requires it.
   It is a linker setting to check, not a design question.
6. Added CI build time.

ADR-0001 is rejected if async or cancellation cannot be made reliable or callbacks are unworkable.
Size and performance are weighed from the measurements. ADR-0001 can be accepted for Android after
1b (its own criterion: login, album list, stream URL); the iOS part waits for the second consumer.

TLS: **rustls with `rustls-platform-verifier`** (decision; reasons in the open questions table).
The connection uses rustls; whether a certificate is trusted is decided by Android's own trust
manager, as for any Android app. Its integration cost is recorded (Kotlin component from a Maven
repository, Gradle setup reading `Cargo.lock`, a Proguard keep rule, JNI init with an Android
`Context`). Only if that integration fails: `webpki-roots` (Mozilla roots built in). No custom trust yet: the NAS is reached by its DDNS name,
whose certificate is public.

Dependencies to approve (one list):

| Where | Dependency | Why |
|---|---|---|
| dsm-core | `tokio` | async runtime required by reqwest |
| dsm-core | `reqwest` (no default features; rustls, `json`) | HTTP client |
| dsm-core | `rustls-platform-verifier`, fallback `webpki-roots` | certificate trust (OS or Mozilla roots) |
| dsm-core | `serde`, `serde_json` | DSM JSON envelope |
| dsm-core | `thiserror`, `url` | error type, endpoint parsing |
| dsm-ffi, uniffi-bindgen | `uniffi` (tokio support; `cli` for the bindgen) | bindings |
| dev | `rcgen`, `tokio-rustls`, `hyper` | HTTPS mock NAS (`crates/mock-nas`); only `rcgen` is new to the tree |
| fork | `net.java.dev.jna:jna` (aar), `org.rustls:rustls-platform-verifier` (aar) | runtime of UniFFI bindings; Android part of the verifier |
| fork CI | cargo-ndk, Rust Android targets | build the `.so` |

The phone reaches the NAS by its DDNS name, sometimes by QuickConnect (relay: later step).
Local Android builds on the author's machine are optional (NDK, Rust Android targets and
cargo-ndk are missing there); CI builds first.

## Horizon (one line each, will change)

- Step 2: `dsm-core` session hardening (renewal, single-flight re-login, 105 policy, logout,
  endpoint list) on the fixtures, and `examples/dsm-cli` as the live-test loop.
- QuickConnect resolution (`dsm-quickconnect`), on captured fixtures.
- Playback step: albums, songs, stream and cover URLs, music playing in the fork.
- Parity with what the fork uses (playlists, ratings, search, random, transcode); `SynoClient.kt` removed.
- Hardening: stable FFI surface, CHANGELOG, release process, AAR delivery to the fork.
- Swift / Python bindings if a consumer needs them; File Station only if needed.

## Open questions

Each one is settled by evidence (fixture, live test, spike), then recorded as an ADR if it is a decision.

| Question | How to settle it |
|---|---|
| Media URL contract: `_sid` in URL or cookie, TLS trust in the player, relay headers, expired URL detection (a `sid` after logout gives 200 + error 105), URLs after an endpoint switch. Constraint: URLs that leave the app (media session, widgets, Android Auto) must not carry the `sid` (Sillon F1) | Playback step in the fork; then an ADR |
| Re-login policy for 105 (a `sid` after logout gives 105): one re-login, then report a permission error? What does a `sid` expired by timeout answer? | Step with auth/session; live test (leave a session idle) |
| Do API calls work with a v7 `sid` without Noise and without sending the `synotoken`? | Live test in the auth step |
| `requestFormat: JSON` encoding of string parameters | Capture or live test when first needed |
| Catalog change detection: no field known (compare `total` + ids, albums by `time`?) | Parity step |
| Artist vs album artist filters: what `artist=` matches on Album.list and Song.list | Capture in the parity step |
| Parameter escaping (`,` → `\,`) still applied on DSM 7? Password with special characters | Live test in step 1 |
| Is an `AudioStation` session refused by other packages? | Only if File Station is needed |
| Session resume across app restarts via `SecretStore` (former ADR-0006 idea) | Playback step |
| Minimum DSM / Audio Station versions supported (only DSM 7.4.1 captured so far) | Decide in step 1; more captures if someone has another version |
| Error 150 when switching endpoints with the same `sid` | Live test (LAN, then mobile data) |
| A `*.quickconnect.to` address typed as the NAS URL gives a `Decode` error: recognise it and resolve the ID, or refuse it with a clear message? | QuickConnect step |
| QuickConnect regional variants (`sites` redirect), relay through `request_tunnel` data | QuickConnect step |
| Relay: cookies and headers for API calls and for streams played by ExoPlayer | Live test in the fork |
| Stream URL variants (`ext` vs path suffix) with ExoPlayer / AVPlayer | Playback step |
| Playlist append with `updatesongs` `offset=-1`, `limit=0` | Live test (parity step) |
| `profil.json` read through File Station by the fork | Parity step |
| ~~TLS stack~~ Decided for step 1: rustls + `rustls-platform-verifier`. Not OpenSSL: Android exposes none to apps (its BoringSSL is private), so we would bundle and patch it per ABI; iOS has none either. Not `native-tls`: on Android it falls back to bundled OpenSSL, because the OS TLS lives in Java (Conscrypt). rustls is pure Rust, behaves the same everywhere, and custom checks (pinning, expected-name override) are written once; the platform verifier keeps trust decisions with the OS. Not retained for now: the app performing HTTP itself through a callback | Confirmed or revised by step 1 |
| LAN access by IP to a NAS with a valid public certificate (DDNS name): verify the chain against the expected DDNS name instead of pinning a fingerprint? The author's NAS is in this case | Step 1 (dsm-core TLS) |

## Research and experiments (pick when a step needs them)

- mitmproxy (or HAR export) in front of the current fork and the Audio Station web UI:
  exact call traces as a parity checklist.
- virtual-dsm (DSM in Docker/KVM): several DSM versions without hardware, if Audio Station installs.
- N4S4 and hacf-fr issues: when Noise became mandatory and for which session types.
- Production Rust + UniFFI projects (matrix-rust-sdk, Mozilla application-services, Bitwarden SDK):
  AAR/XCFramework packaging, tokio runtime, error mapping, binary size.
