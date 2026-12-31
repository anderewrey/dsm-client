# dsm-client — Architecture

Status: draft. Describes the intended design; decisions are recorded in `docs/adr/`.

## Goal

One implementation of the DSM Web API communication stack, usable from apps written in any
language, on at least Android, iOS and Linux, without imposing the app's language.

## Layers

```
Apps (Kotlin / Swift / Python / …)       UI, playback, sync policy, storage      apps/android is one of them
        │
Generated bindings (UniFFI)
        │
dsm-ffi            thin facade, stable surface          ◄── platform services (callbacks)
        │                                                   SecretStore, Logger, TrustPrompt
dsm-audiostation   API mapping
dsm-filestation    list and read files, nothing more
        │
dsm-core           transport, TLS, discovery, auth/session, errors   ◄── dsm-quickconnect (ID -> endpoints)
        │
NAS — DSM Web API  query.cgi, entry.cgi, AudioStation/*.cgi
```

Three responsibilities, kept separate:

1. **Protocol** (`dsm-core`): how to talk to DSM.
2. **API mapping** (`dsm-audiostation`, …): DSM endpoints as typed calls. Thin, no persistent state, no business logic.
3. **Application logic** (apps): what to do with the data and when.

Rule of thumb: *the library knows how to obtain data correctly; the app decides what to do with it and when.*

## dsm-core

- HTTP client (reqwest) with rustls. System roots plus optional pinned fingerprint for self-signed NAS certificates;
  first-use trust goes through the `TrustPrompt` callback.
- One address given by the app, or several given by a `Locator` (the trait that `dsm-ffi` implements with
  `dsm-quickconnect`). The direct ones are tried together and the first DSM to answer is used; the relay comes last.
  A call that loses the NAS, or waits for it for 3 s, starts one search, shared by all calls, and is made again. If the
  app tells that the network changed, there is no wait: the connections kept open are dropped, and a search under way
  starts again. A login is only sent again if it never left. The certificate is checked against the name used at each
  connection.
- Discovery via `SYNO.API.Info` (`query.cgi`): registry of API names, paths and version ranges.
- Version negotiation: highest version supported by both the NAS and the library.
- Session: login (`SYNO.API.Auth`), OTP, device token (stored through `SecretStore`), `sid` held behind a lock.
  On session expiry, a single re-login is performed even if several calls fail concurrently, then the request is replayed.
- HTTPS only: `http://` URLs are refused, tests included. Redirects are not followed and API paths must
  stay on the NAS, so that neither the password nor the session id can reach another host.
- Secrets (password, OTP, `sid`, device token) never appear in logs, errors or `Debug` output; network
  errors do not contain the URL.
- Async; calls are cancellable from Rust and Kotlin. UniFFI's Swift bindings do not forward cancellation
  yet: there, a call runs until it ends, at most 30 s per request. `dsm-ffi` runs them on a tokio runtime it owns, never on the caller's
  thread, and calls the app's `SecretStore` on threads where it may block.

## dsm-quickconnect

- Asks Synology's public directory for the addresses behind a QuickConnect ID: LAN, external, DDNS, and the relay on
  request. Never the web portal's address of the relay, which Synology decrypts.
- Trying them is `dsm-core`'s work; keeping them is `dsm-ffi`'s, in the app's `SecretStore`.
- The directory protocol is undocumented: behaviour is pinned by anonymized fixtures (see ADR-0005).

## dsm-audiostation

- Library browsing: artists, albums, songs, genres, folders, search, playlists (incrementally).
- `StreamSource`: URL (with `sid`), MIME type, headers, optional duration. Original or transcoded.
- Cover URLs. Lyrics and RemotePlayer later.
- Stateless primitives such as complete paginated enumeration, resumable after interruption,
  exposing change-detection fields when DSM provides them.

## dsm-ffi (facade)

- The only crate exposed to apps. Delegates to the core; converts types with `From` impls.
- Objects: `DsmClient` (entry point), `AudioStation`.
- Records: `ClientConfig`, `SessionInfo`, `Album`, `Song`, `Page`, `AlbumPage`, `StreamSource`, …
- Enums: `AlbumSort`, `Quality`, …
- Errors: one `DsmError` (`Network`, `Tls { fingerprint }`, `OtpRequired`, `InvalidCredentials`,
  `Permission`, `NotFound`, `Unsupported { api, version }`, `Api { code }`), mapped to exceptions.
- Callback interfaces implemented by apps: `SecretStore`, `Logger`, `TrustPrompt`.
- Rules: owned types only, objects `Send + Sync`, no large byte transfers, additive evolution,
  new record fields with defaults, breaking changes = major version.

## Bindings and packaging

- Generated in library mode by a `uniffi-bindgen` binary pinned to the workspace UniFFI version.
- Android: cargo-ndk per ABI, packaged as an AAR (JNA at runtime).
- iOS: device + simulator static libs in an XCFramework, shipped as a Swift Package (macOS required).
- Linux: `.so` + Python bindings, optionally a wheel via maturin.
- Generated files are never committed.

## Repository layout (target)

```
Cargo.toml              workspace
rust-toolchain.toml
deny.toml
crates/
  dsm-core/
  dsm-quickconnect/
  dsm-audiostation/
  dsm-filestation/
  dsm-ffi/              + uniffi.toml
  uniffi-bindgen/
spec/                   DSM Web API description and sources
fixtures/               anonymized JSON responses, per DSM version
tools/capture/          capture + anonymization script
bindings/kotlin|swift|python/   packaging + smoke tests
apps/android/           the Android app: its own Gradle build, public API of dsm-ffi only
examples/dsm-cli/
docs/architecture.md
docs/adr/
.github/workflows/
```

## Testing

- Rust unit tests and fixture-based tests against an HTTPS mock NAS (`crates/mock-nas`).
- Live tests against a real NAS, opt-in via environment variables.
- One smoke test per binding (Kotlin, Swift, Python) using fake callbacks and the mock server.

## CI (planned)

Does: fmt, clippy, tests, cargo-deny, Android cross-compilation, Kotlin and Python binding smoke tests,
FFI surface change detection; on main/releases also iOS build and Swift tests; on tags, build and publish artifacts.

Does not: talk to a real NAS, capture or update fixtures, run device/emulator UI tests,
commit generated code.
