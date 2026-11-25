# ADR-0003: No media bytes through the library

Status: accepted
Date: 2026-11-25

## Context

Audio streams and cover images could be fetched by the library and passed to apps across the FFI boundary.

## Decision

The library returns URLs (with the session id and any required headers) for streams and covers.
Each app's native player and image loader fetch the content directly from the NAS.

## Consequences

+ No large byte transfers across FFI; native players keep range requests, buffering and caching.
+ Simpler library.
− URLs embed the session id: apps must not log or persist them.
