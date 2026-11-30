# Plan

Working document, rewritten freely. Only the current and next slices are detailed. Durable decisions
live in `docs/adr/`, facts about DSM in `spec/` (with their status), scope and rules in `CLAUDE.md`.

Each slice answers one question, is time-boxed, and is approved once (dependencies included).
Open questions do not block: they wait here until a slice produces the evidence to settle them.

## Done: slice 0, capture (2026-11-30)

`tools/capture` captured the author's NAS; anonymized fixtures are committed in
`fixtures/dsm-7.4.1-90080-Update-2/`, and what they prove is listed in `spec/sources.md` §0.
Main surprises: a `sid` used after logout gives error 105 (not 106/119), v7 login succeeds without
the Noise handshake,
`sort_by=random` breaks `total`, transcode works without the path suffix.

## Next slice: 1, UniFFI spike (proposed, revised after the author's review)

Question: **can the Android app call a Rust core that carries the real HTTP/TLS stack, through
UniFFI, with workable async, cancellation, callbacks, size and performance?**

Two steps with a go/no-go gate between them:

- **1a, plumbing.** Workspace (`Cargo.toml`, `rust-toolchain.toml`, `deny.toml`, CI: fmt, clippy,
  tests, cargo-deny). `dsm-core` discovery (`SYNO.API.Info`, registry, version clamping,
  `DsmError`) on the real stack. `dsm-ffi`: one async `discover(url)`, errors mapped to Kotlin
  exceptions, a `Logger` callback called from async code. Fork: its CI builds dsm-client at a pinned
  commit with cargo-ndk and packages it in the debug APK; a debug screen calls `discover`, shows the
  result and timing, and can cancel.
- **1b, the ADR-0001 criterion**, if 1a passes: login with OTP (asked through a callback to the
  app) and device token (stored through `SecretStore`), `Album.list`, and a stream URL played by
  ExoPlayer in the fork. Tested on the slice 0 fixtures, then on the real NAS by DDNS name.
  This pulls the core of the auth work forward; renewal, the 105 policy and `dsm-cli` stay in
  slice 2.

FFI surface: the stability rule applies from the first line. Version `0.x` (semver allows changes
before 1.0), every change of the surface listed in `CHANGELOG.md` under "Unreleased", and the
surface of this slice approved with the slice.

Measurements, no pass/fail threshold, compared with the fork's current Kotlin/OkHttp path for the
same calls:

1. APK size per ABI (arm64-v8a at least, release build with R8), with and without dsm-client.
2. Performance: native library load time, first and later `discover` latency, login and
   `Album.list` latency in 1b; memory if visible.
3. Cancellation: cancelling the Kotlin coroutine cancels the Rust future (`Drop` log line).
4. Callbacks: `Logger` (1a), OTP prompt and `SecretStore` (1b) called from async code without crash
   or deadlock.
5. 16 KB page alignment of the `.so` (the author's phone runs Android 17).
6. Added CI build time.

ADR-0001 is rejected if async or cancellation cannot be made reliable or callbacks are unworkable.
Size and performance are weighed from the measurements. ADR-0001 can be accepted for Android after
1b (its own criterion: login, album list, stream URL); the iOS part waits for the second consumer.

TLS stack: rustls (see the TLS open question). The spike tries `rustls-platform-verifier`, which
lets Android's own trust manager decide, and records its integration cost (Kotlin component from a
Maven repository, Gradle setup reading `Cargo.lock`, a Proguard keep rule, JNI init with an Android
`Context`). `webpki-roots` is the fallback. No custom trust yet: the NAS is reached by its DDNS name,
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
| dev | `wiremock` | mock HTTP server for fixture tests |
| fork | `net.java.dev.jna:jna` (aar), `org.rustls:rustls-platform-verifier` (aar) | runtime of UniFFI bindings; Android part of the verifier |
| fork CI | cargo-ndk, Rust Android targets | build the `.so` |

The phone reaches the NAS by its DDNS name, sometimes by QuickConnect (relay: later slice).
Local Android builds on the author's machine are optional (NDK, Rust Android targets and
cargo-ndk are missing there); CI builds first.

## Horizon (one line each, will change)

- Slice 2: `dsm-core` session hardening (renewal, single-flight re-login, 105 policy, logout,
  endpoint list) on the fixtures, and `examples/dsm-cli` as the live-test loop.
- QuickConnect resolution (`dsm-quickconnect`), on captured fixtures.
- Vertical slice: albums, songs, stream and cover URLs, music playing in the fork.
- Parity with what the fork uses (playlists, ratings, search, random, transcode); `SynoClient.kt` removed.
- Hardening: stable FFI surface, CHANGELOG, release process, AAR delivery to the fork.
- Swift / Python bindings if a consumer needs them; File Station only if needed.

## Open questions

Each one is settled by evidence (fixture, live test, spike), then recorded as an ADR if it is a decision.

| Question | How to settle it |
|---|---|
| Media URL contract: `_sid` in URL or cookie, TLS trust in the player, relay headers, expired URL detection (a `sid` after logout gives 200 + error 105), URLs after an endpoint switch. Constraint: URLs that leave the app (media session, widgets, Android Auto) must not carry the `sid` (Sillon F1) | Vertical slice in the fork; then an ADR |
| Re-login policy for 105 (a `sid` after logout gives 105): one re-login, then report a permission error? What does a `sid` expired by timeout answer? | Slice with auth/session; live test (leave a session idle) |
| Do API calls work with a v7 `sid` without Noise and without sending the `synotoken`? | Live test in the auth slice |
| `requestFormat: JSON` encoding of string parameters | Capture or live test when first needed |
| Catalog change detection: no field known (compare `total` + ids, albums by `time`?) | Parity slice |
| Artist vs album artist filters: what `artist=` matches on Album.list and Song.list | Capture in the parity slice |
| Parameter escaping (`,` → `\,`) still applied on DSM 7? Password with special characters | Live test in slice 1 |
| Is an `AudioStation` session refused by other packages? | Only if File Station is needed |
| Session resume across app restarts via `SecretStore` (former ADR-0006 idea) | Vertical slice |
| Minimum DSM / Audio Station versions supported (only DSM 7.4.1 captured so far) | Decide in slice 1; more captures if someone has another version |
| Plain HTTP on LAN (port 5000): allowed or not | Decide in slice 1 |
| Error 150 when switching endpoints with the same `sid` | Live test (LAN, then mobile data) |
| QuickConnect regional variants (`sites` redirect), relay through `request_tunnel` data | QuickConnect slice |
| Relay: cookies and headers for API calls and for streams played by ExoPlayer | Live test in the fork |
| Stream URL variants (`ext` vs path suffix) with ExoPlayer / AVPlayer | Vertical slice |
| Playlist append with `updatesongs` `offset=-1`, `limit=0` | Live test (parity slice) |
| `profil.json` read through File Station by the fork | Parity slice |
| TLS stack. Not OpenSSL: Android exposes no OpenSSL to apps (its BoringSSL is private), so it would be bundled and patched by us; iOS has none either. Not the OS TLS directly: on Android it lives in Java (Conscrypt), unreachable from Rust without JNI, and `native-tls` falls back to bundled OpenSSL there. rustls: pure Rust, same behaviour everywhere, custom verifiers (pinning, expected-name override) in one place. Open: OS trust through `rustls-platform-verifier` or Mozilla roots through `webpki-roots`. Alternative not retained for now: the app performs HTTP itself through a callback (OS TLS, shared with the player) | Slice 1 measures the verifier's cost |
| LAN access by IP to a NAS with a valid public certificate (DDNS name): verify the chain against the expected DDNS name instead of pinning a fingerprint? The author's NAS is in this case | Slice 1 (dsm-core TLS) |

## Research and experiments (pick when a slice needs them)

- mitmproxy (or HAR export) in front of the current fork and the Audio Station web UI:
  exact call traces as a parity checklist.
- virtual-dsm (DSM in Docker/KVM): several DSM versions without hardware, if Audio Station installs.
- N4S4 and hacf-fr issues: when Noise became mandatory and for which session types.
- Production Rust + UniFFI projects (matrix-rust-sdk, Mozilla application-services, Bitwarden SDK):
  AAR/XCFramework packaging, tokio runtime, error mapping, binary size.
