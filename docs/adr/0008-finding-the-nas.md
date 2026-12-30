# ADR-0008: The library finds the NAS, and finds it again

Status: accepted
Date: 2026-12-30

## Context

A NAS known by a QuickConnect ID has several addresses: LAN, external, DDNS, and Synology's relay. Which ones work
depends on where the phone is, and changes while a song plays. ADR-0005 puts the resolution of the ID in the library.

## Decision

- **One field.** `DsmClient(nas, …)` takes what the user typed. A single word or any `quickconnect.to` address is an ID;
  anything else is an address. Typing an ID is the user's choice to send it to Synology.
- **The first DSM to answer wins** among the direct addresses, tried together. The LAN is not preferred.
- **The relay comes last, on its own port only**, where the certificate is the NAS's. The web portal's address is never
  used: its certificate is Synology's, which can therefore read what goes through.
- **`dsm-core` searches; `dsm-quickconnect` only tells the addresses**; `dsm-ffi` keeps them in the `SecretStore`.
- **A call that loses the NAS finds it again and is repeated**: when the connection fails, after 3 s of silence, or at
  once if the app calls `networkChanged()`. A login is repeated only if it never left the phone.
- **The certificate is checked against the name used, at each connection.** Another machine with the same LAN IP
  receives neither the password nor the session.

## Alternatives considered

- An ordered list, LAN first: at home the LAN was not faster than the external address, and outside it only times out.
- Two ways to build a client, one for an ID and one for an address: it asks the user a technical question.
- Leaving the change of network to the apps: each would have to write it again.

## Evidence

On a real phone and NAS (2026-12-30), facts in `spec/sources.md` §3.3: one login, then the LAN, mobile data, Wi-Fi again
and the relay with the same session. Tests in `crates/dsm-core/tests/nas.rs` and `crates/dsm-ffi/tests/quickconnect.rs`.

One NAS only. Not proven on it: a whole song through the relay, and the gain of `networkChanged()`.

## Consequences

+ The user gives an ID once and does not see the changes of network.
+ Without `networkChanged()` everything works, with up to about 4 s of silence.
− The URL of a song is only good at the address of the moment: the app asks for a new one after a change.
− A local name of one word needs its `https://`, or it is taken for an ID.
− The directory and the relay are undocumented: Synology may change them without notice.
