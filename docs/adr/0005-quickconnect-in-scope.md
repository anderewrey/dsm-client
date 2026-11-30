# ADR-0005: QuickConnect is in scope from the start

Status: accepted
Date: 2026-11-30

## Context

The initial scope deferred QuickConnect to a later, separate module. Many Synology users only know
their QuickConnect ID, not a reachable address, and the integration testbed (a fork of an existing
Android Audio Station player) already offers QuickConnect login. Validating the library against that
app without QuickConnect would leave a gap in the connection path.

## Decision

QuickConnect is in scope now, in its own crate `dsm-quickconnect`:

- Input: a QuickConnect ID. Output: an ordered list of candidate endpoints
  (direct LAN / DDNS / external addresses first, Synology relay last), after probing reachability.
- It feeds `dsm-core`'s endpoint list and holds no session, credentials or persistent state.
- The app may re-run resolution when every known endpoint fails (the NAS address changed).
- `dsm-core` does not depend on it; `dsm-ffi` exposes it as an optional entry point.

## Consequences

+ Login by QuickConnect ID works for every app using the library.
+ The connection path is complete before the Audio Station mapping is built on top of it.
− The QuickConnect directory protocol is undocumented and may change without notice:
  behaviour must be pinned by anonymized fixtures and checked by opt-in live tests.
− Resolution contacts Synology's public servers with the user's QuickConnect ID; apps must
  only trigger it when the user chose QuickConnect.
− Relay connections are slow; the library must prefer direct endpoints and report which kind was chosen.

## Note (2026-11-30)

What is accepted here is the scope: QuickConnect resolution lives in `dsm-quickconnect`, outside
`dsm-core`. The protocol details above (direct endpoints first, relay last, probing) are
hypotheses based on community code until QuickConnect captures confirm them; they are tracked in
`docs/plan.md` and `spec/sources.md`.
