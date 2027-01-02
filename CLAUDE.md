# CLAUDE.md — dsm-client

Context for Claude Code sessions. Read this file and everything in `docs/` before proposing or writing code.

## What this project is

`dsm-client` makes the music of a Synology NAS (Audio Station) available to the music players people already have.
It is **unofficial**, and holds two products (ADR-0010):

- **The library**: a cross-platform client of the Synology DSM Web API, usable alone. File Station is added only when a
  consumer needs it.
- **The Android app** (`apps/android`): shares the NAS with the players of the phone, through Android's `DocumentsProvider`.

- Not affiliated with or endorsed by Synology. DSM and Synology are their trademarks.
- The DSM Web API for Audio Station is not officially documented; it is reverse-engineered
  (browser devtools on the Audio Station web UI, existing open-source clients).
- First consumer: the Android app of this repository. The author does not want to maintain a music player.
- Former testbed, kept for trials: a personal fork of Sillon (`anderewrey/sillon`, an existing Android
  Audio Station player) with test screens on dsm-client. Not a consumer, and it does not track upstream.
  dsm-client never copies code or documentation from Sillon: it is written independently.
- Possible second consumer: an existing iOS Audio Station app whose author is discussing
  a shared library. Nothing is agreed yet.

## Where things are written

- `CLAUDE.md` (this file): scope and rules. Durable.
- `README.md`: for newcomers. What works on which platform, and **every known limit** an app developer
  would run into. Update it when a limit appears or goes away.
- `docs/adr/`: decisions. A `proposed` ADR may be edited until evidence settles it; once
  `accepted` it is never rewritten, only superseded by a new ADR.
- `docs/architecture.md`: intended design.
- `docs/plan.md`: current step, next step, open questions, research backlog. Volatile,
  rewritten freely. Status and next steps live there, not here.
- `spec/`: facts about the DSM Web API, each with a status (*documented*, *reported*,
  *hypothesis*, *verified*). Fixtures and tests are the executable spec.

## Scope

Library, in scope:
- Connection: multiple endpoints (LAN, then DDNS), HTTPS, trust of self-signed certificates.
- QuickConnect: resolution of a QuickConnect ID into candidate endpoints (separate crate, see ADR-0005).
- API discovery (`SYNO.API.Info` / `query.cgi`) and per-call API version negotiation.
- Authentication: login, OTP, device token, automatic `sid` renewal, logout.
- Per-package API mapping (Audio Station first): DSM endpoints -> typed calls.
- Stateless data-access primitives (e.g. complete paginated enumeration of a library).
- One stable error model.
- The FFI facade, its compatibility (semver) and packaging per language.
- Spec of the DSM Web API and anonymized fixtures.

Library, out of scope (belongs to apps, the one of this repository included):
- UI, audio playback, queue, system media integration (MediaSession, CarPlay, Android Auto…).
- Catalog sync policy, local persistence, offline storage, downloads (see ADR-0002).
- Secret storage implementation (apps implement `SecretStore`, see ADR-0004).
- Transporting audio or image bytes (the library returns URLs, see ADR-0003).

Android app, in scope: login screen, `SecretStore`, `DocumentsProvider`, reading and caching the bytes of songs, later
songs kept for listening offline, covers for folders without one, chosen by the user or found while they play. Music of Audio Station only.
Out of scope: playback, queue, playlists, media integration (the player's work), other files (Synology's DS file does it).

Never: anything running on the NAS.

## Architecture (summary)

See `docs/architecture.md` for details.

- `dsm-core`: transport, TLS, discovery, auth/session, errors. Pure Rust, no FFI concerns.
- `dsm-quickconnect`: QuickConnect ID -> ordered endpoint list for `dsm-core`. No session logic.
- `dsm-audiostation`: Audio Station API mapping. Pure Rust, thin, no persistent state.
- `dsm-ffi`: the only crate exposed to apps. Thin UniFFI facade, small and stable surface.
- `apps/android`: the app. Uses the library as any other app would.
- `uniffi-bindgen`: tiny binary pinned to the same UniFFI version as the dependency.
- Bindings: Kotlin (AAR), Swift (XCFramework + Swift Package), Python (wheel).

## Rules

- **Never commit secrets**: no credentials, `sid`, device tokens, OTP seeds. Use `.env` (git-ignored).
- **Never commit non-anonymized fixtures.** `sid`, device tokens, usernames, IPs, hostnames,
  NAS serial numbers must be replaced by the capture tool before commit.
- **Never commit generated bindings** (UniFFI output). They are build/CI artifacts.
- Keep `dsm-core` and `dsm-audiostation` free of UniFFI attributes; all FFI types live in `dsm-ffi`.
- The library never depends on the app, and gets nothing that only the app needs.
- The app's `applicationId`, the authority of its provider and the ids of its documents never change: players keep them.
  Its displayed name may. Its log masks addresses; real file names are only logged by a build with `tracePlayers=true`.
- FFI types are owned only: `String`, `Vec`, `Option`, `HashMap`, numbers, bools, records, enums.
- From the first release on, changes to the `dsm-ffi` public surface need explicit approval and a
  CHANGELOG entry, and new record fields get a default value. Before that, the surface is approved
  with the step that adds it (see `docs/plan.md`).
- Live tests against a real NAS run only when `DSM_LIVE_TESTS=1`; CI never talks to a real NAS.
- **Never give Claude NAS credentials.** Captures and live tests run on the author's machine.
  A Claude session running on that machine never reads `.env` or `captures/` (raw responses with
  real `sid` and device tokens), never prints their values, and only reviews anonymized fixtures.
  The OTP is typed by the author into the running script, not passed through Claude.
- Every source file starts with its two SPDX lines (`2026 anderewrey`, `LGPL-3.0-or-later`); CI runs
  `tools/check-spdx.sh`. New dependencies must have a licence compatible with it (`cargo deny check`).
- **Never commit Synology documentation** (copyrighted PDFs): link to it.
- Significant design decisions get an ADR in `docs/adr/` (one file per decision). An ADR is
  written when evidence (fixture, live test, spike) settles the question, not before.
  Accepted ADRs are never rewritten; a new ADR supersedes them.

## Working agreement for Claude

- Communicate in French, keeping technical terms in English (handshake, fixture, endpoint, token…).
  Repository content (code, docs, commits) is in English.
- Work in steps (see `docs/plan.md`): each step answers one question and is approved once,
  dependencies included. Propose the next step and wait for approval before writing its code.
- Commit directly on `main`, no PRs. Small commits, one concern each.
- Ask before adding a dependency outside an approved step; justify each one.
- Keep `docs/plan.md` up to date: the plan never lives only in the chat.
  Open questions go there instead of blocking work.
- For each bug, reproduce the faulty behaviour first: an automatic test that fails, then the correction that makes it pass. Automate as many
  checks as possible; ask the author to try by hand only what no test can show.
- When the DSM API behaviour is uncertain, say so and propose how to verify it
  (fixture capture or live test) instead of guessing. Record facts in `spec/` with their status.

## Development environment

- WSL2 on Windows 11, AlmaLinux 10. Repository lives in the Linux filesystem (`~/git/anderewrey/dsm-client`).
- Rust via rustup. Android NDK + cargo-ndk for the app (`apps/android/README.md`). iOS builds require macOS (CI runner).
