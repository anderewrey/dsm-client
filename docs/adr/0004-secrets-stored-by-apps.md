# ADR-0004: Secrets are stored by the apps

Status: accepted
Date: 2026-11-25

## Context

The library needs credentials and a DSM device token (to avoid repeated OTP prompts).
Secure storage differs per platform (Android Keystore, iOS Keychain, libsecret on Linux).

## Decision

The library never persists secrets. It defines a `SecretStore` callback interface
(get / put / delete) that each app implements with its platform's secure storage.

## Consequences

+ Each app keeps control of secret storage, using platform best practices.
+ No platform-specific secure storage code in the library.
− Every consuming app must implement `SecretStore`.
