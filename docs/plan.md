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

## Next slice: 1, UniFFI spike (proposed, awaiting approval)

Question: **can the Android app call a Rust core that carries the real HTTP/TLS stack, through
UniFFI, with workable async, cancellation, callbacks, APK size and build?**
Time-box: a few sessions. Auth, renewal and `dsm-cli` move to slice 2.

Content:

- Workspace: `Cargo.toml`, `rust-toolchain.toml` (one pinned stable version), `deny.toml`, CI
  (fmt, clippy, tests, cargo-deny).
- `dsm-core`, discovery only: `SYNO.API.Info` on `query.cgi`, API registry, version clamping,
  `DsmError`. Built on the real stack (tokio, reqwest + rustls, `webpki-roots`) so that the measured
  size is representative. No custom TLS trust: the spike targets the NAS by its DDNS name, whose
  certificate is public. Tests on `fixtures/dsm-7.4.1-90080-Update-2/info_query_all.json` with a
  mock server.
- `dsm-ffi`: one object, one async function (`discover(url)` returning a small record), `DsmError`
  mapped to a Kotlin exception, and one callback interface (`Logger`) called from async code.
  **This surface is throwaway**: it is outside the FFI stability rule (no CHANGELOG) until the
  vertical slice defines the real one.
- `uniffi-bindgen` binary pinned to the same UniFFI version.
- Fork: the fork's CI checks out dsm-client at a pinned commit, builds the `.so` with cargo-ndk
  (GitHub runners have the Android SDK and NDK), generates the Kotlin bindings and packages them
  into the debug APK. A debug-only screen calls `discover`, shows the result and the time taken,
  and has a cancel button. No release pipeline, nothing published.

Exit criteria, recorded here with numbers:

1. `discover` works on the author's phone against the DDNS name.
2. Cancelling the Kotlin coroutine cancels the Rust future (a log line from `Drop` proves it).
3. The `Logger` callback is received from a tokio worker thread without crash or deadlock.
4. APK size delta per ABI (arm64-v8a at least, release build with R8).
5. The `.so` is aligned for 16 KB pages.
6. Added CI build time.

ADR-0001 would be **rejected** if async or cancellation cannot be made reliable, if callbacks from
async code are unworkable, or if the APK grows by more than 8 MB per ABI (threshold to confirm).
Passing the spike does not accept ADR-0001: its own criterion is login, album list and stream URL in
the apps. Proposal: keep it `proposed` and accept it after the vertical slice; the iOS part waits for
the second consumer.

Dependencies to approve (one list):

| Where | Dependency | Why |
|---|---|---|
| dsm-core | `tokio` (runtime) | async runtime required by reqwest |
| dsm-core | `reqwest` (no default features; `rustls-tls-webpki-roots`, `json`) | HTTP client, TLS without OpenSSL |
| dsm-core | `serde`, `serde_json` | DSM JSON envelope |
| dsm-core | `thiserror` | error type |
| dsm-core | `url` | endpoint parsing |
| dsm-ffi, uniffi-bindgen | `uniffi` (with `tokio` support; `cli` for the bindgen binary) | bindings |
| dev | `wiremock` | mock HTTP server for fixture tests |
| fork | `net.java.dev.jna:jna` (aar) | required at runtime by UniFFI Kotlin bindings |
| fork CI | cargo-ndk, Rust Android targets | build the `.so` |

Deferred: `rustls-platform-verifier` (changes Android packaging; to check in its docs when TLS
trust is designed), `sha2` and custom verifiers (pinning), `rcgen` (TLS tests).

Needs from the author: does the phone reach the NAS by its DDNS name; Android version of the phone.
Local Android builds on the author's machine are optional (they need an NDK, the Rust Android
targets and cargo-ndk); CI builds first.

## Horizon (one line each, will change)

- Slice 2: `dsm-core` auth and session (login, OTP, device token, renewal, 105 policy) on the
  fixtures, and `examples/dsm-cli` as the live-test loop on the author's machine.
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
| `webpki-roots` vs `rustls-platform-verifier` (user CAs on Android) | Slice 1 |
| LAN access by IP to a NAS with a valid public certificate (DDNS name): verify the chain against the expected DDNS name instead of pinning a fingerprint? The author's NAS is in this case | Slice 1 (dsm-core TLS) |

## Research and experiments (pick when a slice needs them)

- mitmproxy (or HAR export) in front of the current fork and the Audio Station web UI:
  exact call traces as a parity checklist.
- virtual-dsm (DSM in Docker/KVM): several DSM versions without hardware, if Audio Station installs.
- N4S4 and hacf-fr issues: when Noise became mandatory and for which session types.
- Production Rust + UniFFI projects (matrix-rust-sdk, Mozilla application-services, Bitwarden SDK):
  AAR/XCFramework packaging, tokio runtime, error mapping, binary size.
