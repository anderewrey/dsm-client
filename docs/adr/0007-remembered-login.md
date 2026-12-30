# ADR-0007: The app's SecretStore may keep the password and the session

Status: accepted
Date: 2026-12-30

## Context

DSM ends sessions, and has no way to renew one but a new login, which needs the password. Without storage, the user
types it at each start of the app. ADR-0004 says that the library stores nothing itself and defines `SecretStore`.

## Decision

`login(…, remember = true)` puts the account, the password, the device name and the session id in the app's
`SecretStore`. `resume()` takes up the stored session, and logs in again only if DSM ended it. `logout()` removes
them. The device token is kept whatever `remember` says, and survives `logout()`: no OTP at the next login.

Without `remember`, the password stays in memory while the app runs, so that sessions are still renewed.

A password that DSM refuses is forgotten at once and never offered again.

## Alternatives considered

- Session only: the user types the password each time DSM ends the session.
- Nothing kept: the user types the password at each start.

## Evidence

On a real phone and NAS (2026-12-30): restart without typing anything, sessions renewed after code 105, a session
still alive after 8 h 39 without use, log out followed by a login without OTP. Tests in `crates/dsm-ffi/tests/session.rs`.

## Consequences

+ The user logs in once.
+ Taking up a session instead of opening one at each start does not leave old sessions open on the NAS.
− The password is on the phone: its safety is that of the app's `SecretStore`. A DSM account limited to Audio Station
  bounds the damage.
