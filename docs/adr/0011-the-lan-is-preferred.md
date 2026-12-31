# ADR-0011: The LAN is preferred when it answers

Status: accepted
Date: 2026-12-31

## Context

ADR-0008 takes the first address that answers, whichever it is, because the LAN was not faster at home. In the author's log of
2026-12-31, on Wi-Fi, an external address won twice (1.2 s and 1.9 s). The other attempts were dropped at that moment, so the log
cannot tell whether the LAN would have answered. From then on every song goes through that address until the next search: the
router has to send the traffic back home, which some do slowly or not at all.

## Decision

This replaces one point of ADR-0008, "The LAN is not preferred"; the rest of it stays.

- The first address that answers is still used at once: nothing waits for the LAN.
- The attempts under way go on. If the LAN answers, the next calls and URLs use it, with the same session. In the same way,
  a direct address replaces the relay.
- A change of network ends these attempts: the search that follows makes its own.

## Alternatives considered

- Wait for the LAN a moment before using another address: every start away from home pays for it.
- Try the LAN again from time to time: nothing shows the need, and a change of network already starts a search.

## Evidence

On the author's phone and NAS, at home (2026-12-31): an external address answered in 822 ms and the LAN in 826 ms, the LAN took over,
and 538 songs were then scanned through it without a failure. Tests in `crates/dsm-core/tests/nas.rs`.

Not known: the gain in speed. Not seen on the phone: a LAN that answers much later.

## Consequences

+ At home the music stays on the local network, even when an external address answers first.
− A URL given just before the move leads to the other address. It stays good.
