# ADR-0001: Rust core with UniFFI bindings

Status: proposed
Date: 2026-11-25

## Context

The DSM communication stack must be usable from apps on at least Android, iOS and Linux,
without imposing the app's programming language. A second developer (iOS app, Swift) may share the library.

## Decision

Implement the stack in Rust and expose it through UniFFI-generated bindings
(Kotlin, Swift, Python; third-party generators for other languages; a C API remains possible).

## Alternatives considered

- Kotlin Multiplatform + Ktor: excellent for Kotlin/Swift, but non-JVM consumers only get a raw C header.
- Swift core (Swift 6.3 Android SDK + swift-java): reuses existing Swift code, but Kotlin interop is young
  and other languages are poorly served.
- Dart/Flutter, .NET: lock consumers into one ecosystem.
- C++: maximal portability but manual bindings, TLS build pain and memory-safety risks.
- One native client per language with a shared spec and fixtures: no shared code; kept as fallback.

## Consequences

+ One implementation of discovery, auth, session and API mapping for all apps.
+ Idiomatic, typed APIs in each language; async maps to coroutines / async-await.
− Rust learning curve.
− More complex build (cross-compilation, XCFramework, macOS in CI).
− Native binary size to monitor, especially on iOS.
− UniFFI is pre-1.0; upgrades may need adjustments.

To be confirmed after discussion with the iOS developer and a time-boxed spike
(login, album list, stream URL integrated in both apps).
