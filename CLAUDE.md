# CLAUDE.md — dsm-client

Context for Claude Code sessions. Read this file and everything in `docs/` before proposing or writing code.

## What this project is

`dsm-client` is an **unofficial**, cross-platform client library for the Synology DSM Web API.
It is the communication stack that apps use to talk to a Synology NAS. Audio Station is the first
DSM package covered; others may follow. File Station is added only when a consumer needs it.

- Not affiliated with or endorsed by Synology. DSM and Synology are their trademarks.
- The DSM Web API for Audio Station is not officially documented; it is reverse-engineered
  (browser devtools on the Audio Station web UI, existing open-source clients).
- First consumer: the author's own Android music app (separate repository, not started yet).
- Integration testbed: a personal fork of Sillon (`anderewrey/sillon`, an existing Android
  Audio Station player) with its DSM layer replaced by dsm-client. It only serves to validate
  the library against a real app; it is not an official consumer and does not track upstream.
  dsm-client never copies code or documentation from Sillon: it is written independently.
- Possible second consumer: an existing iOS Audio Station app whose author is discussing
  a shared library. Nothing is agreed yet.

## Status

Early design. No code yet. ADR-0001 (Rust + UniFFI) is **proposed**, not accepted.

## Scope

In scope:
- Connection: multiple endpoints (LAN, then DDNS), HTTPS, trust of self-signed certificates.
- QuickConnect: resolution of a QuickConnect ID into candidate endpoints (separate crate, see ADR-0005).
- API discovery (`SYNO.API.Info` / `query.cgi`) and per-call API version negotiation.
- Authentication: login, OTP, device token, automatic `sid` renewal, logout.
- Per-package API mapping (Audio Station first): DSM endpoints -> typed calls.
- Stateless data-access primitives (e.g. complete paginated enumeration of a library).
- One stable error model.
- The FFI facade, its compatibility (semver) and packaging per language.
- Spec of the DSM Web API and anonymized fixtures.

Out of scope (belongs to apps):
- UI, audio playback, queue, system media integration (MediaSession, CarPlay, Android Auto…).
- Catalog sync policy, local persistence, offline storage, downloads (see ADR-0002).
- Secret storage implementation (apps implement `SecretStore`, see ADR-0004).
- Transporting audio or image bytes (the library returns URLs, see ADR-0003).
- Anything running on the NAS. This is a pure client.

## Architecture (summary)

See `docs/architecture.md` for details.

- `dsm-core`: transport, TLS, discovery, auth/session, errors. Pure Rust, no FFI concerns.
- `dsm-quickconnect`: QuickConnect ID -> ordered endpoint list for `dsm-core`. No session logic.
- `dsm-audiostation`: Audio Station API mapping. Pure Rust, thin, no persistent state.
- `dsm-ffi`: the only crate exposed to apps. Thin UniFFI facade, small and stable surface.
- `uniffi-bindgen`: tiny binary pinned to the same UniFFI version as the dependency.
- Bindings: Kotlin (AAR), Swift (XCFramework + Swift Package), Python (wheel).

## Planned repository layout

```
Cargo.toml              workspace
rust-toolchain.toml
deny.toml
crates/
  dsm-core/
  dsm-quickconnect/
  dsm-audiostation/
  dsm-ffi/              + uniffi.toml
  uniffi-bindgen/
spec/                   DSM Web API description (core.md, audiostation.md)
fixtures/               anonymized JSON responses, per DSM version
tools/capture/          capture + anonymization script
bindings/kotlin|swift|python/   packaging + smoke tests
examples/dsm-cli/
docs/architecture.md
docs/adr/
.github/workflows/
```

## Rules

- **Never commit secrets**: no credentials, `sid`, device tokens, OTP seeds. Use `.env` (git-ignored).
- **Never commit non-anonymized fixtures.** `sid`, device tokens, usernames, IPs, hostnames,
  NAS serial numbers must be replaced by the capture tool before commit.
- **Never commit generated bindings** (UniFFI output). They are build/CI artifacts.
- Keep `dsm-core` and `dsm-audiostation` free of UniFFI attributes; all FFI types live in `dsm-ffi`.
- FFI types are owned only: `String`, `Vec`, `Option`, `HashMap`, numbers, bools, records, enums.
- Changes to the `dsm-ffi` public surface need explicit approval and a CHANGELOG entry.
  New record fields get a default value.
- Live tests against a real NAS run only when `DSM_LIVE_TESTS=1`; CI never talks to a real NAS.
- Significant design decisions get an ADR in `docs/adr/` (one file per decision, never rewritten;
  superseded by a new ADR instead).

## Working agreement for Claude

- Propose a plan and wait for approval before writing code for a new phase.
- Prefer small, reviewable changes, one concern per commit or PR.
- Ask before adding dependencies; justify each one.
- When the DSM API behaviour is uncertain, say so and propose how to verify it
  (fixture capture or live test) instead of guessing.

## Development environment

- WSL2 on Windows 11, AlmaLinux 10. Repository lives in the Linux filesystem (`~/git/anderewrey/dsm-client`).
- Rust via rustup. Android NDK + cargo-ndk later. iOS builds require macOS (CI runner).

## Next steps (phase 1, to be planned)

1. Cargo workspace skeleton.
2. `dsm-core`: discovery and login (with OTP and `sid` renewal), tests on fixtures with a mock HTTP server.
3. `dsm-quickconnect`: ID resolution and endpoint probing, tests on fixtures.
4. `tools/capture`: capture + anonymization of fixtures from a real NAS (QuickConnect included).
5. Then `dsm-audiostation` (albums, songs, stream source, cover URL) and the `dsm-ffi` facade with Kotlin bindings.
