# ADR-0002: Catalog sync belongs to the apps

Status: accepted
Date: 2026-11-25

## Context

Apps need a local copy of the Audio Station catalog. The question was whether sync logic
belongs in dsm-client.

## Decision

Sync policy (when to sync, what to keep, storage, retention, downloads, conflict handling) is
application business logic and stays in each app. dsm-client only provides stateless data-access
primitives: complete paginated enumeration, change-detection fields when DSM exposes them,
and resumption after interruption.

## Consequences

+ Each app keeps its own product decisions.
+ The library stays a protocol client with no persistent state.
− Some sync logic is duplicated across apps (accepted).
