# ADR-0001: Rust core with UniFFI bindings

Status: accepted for Android (2026-12-30); iOS unproven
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

## Evidence (2026-12-30)

The time-boxed spike planned here (login, album list, stream URL) succeeded in an Android app, on a real
phone against a real NAS: `suspend` functions, cancellation that reaches the Rust request, callbacks
from library threads, typed exceptions, TLS checked by Android's trust manager. `libdsm_ffi.so` is
3.6 MB for arm64-v8a. Details: `docs/plan.md` of that date.

Not covered by that evidence: iOS. Nothing has been built or run there, and the iOS developer has not
been consulted. If iOS turns out not to work, a new ADR revisits this one.
