# ADR-0006: LGPL-3.0-or-later

Status: accepted
Date: 2026-12-30

## Context

The repository is public and had no licence, so nobody could reuse it. The author wants as much work as possible
to come back to the project, and dsm-client to be clearly mentioned in any commercial product that uses it.

## Decision

LGPL-3.0-or-later, without a linking exception. The author, as copyright holder, may grant other terms case by
case. Contributors allow it in advance (`CONTRIBUTING.md`).

## Alternatives considered

- MIT or Apache-2.0: changes need not be published; a line in a licences screen is enough.
- MPL-2.0: widely accepted, also in closed mobile apps. Covers only the existing files that are modified, not files
  added to the library, and asks only to say where the source is.
- LGPL-3.0 with a linking exception: easier for closed iOS apps, but its wording leaves a doubt on whether the
  source of a modified library is still due. An exception can be added later; a removed one stays valid for the
  versions already published.
- LGPL-2.1: not compatible with dependencies under Apache-2.0 only (`sync_wrapper`).
- GPL-3.0: excludes every closed app.

## Consequences

+ The library and what is added to it stay open; its use must be mentioned prominently.
+ A commercial project that cannot meet the terms has a reason to contact the author.
− Fewer users: some companies refuse the LGPL, and complying in a closed mobile app is disputed on Android and
  very hard on iOS. The possible iOS consumer would need the author's written permission.
− No licence makes anyone send changes back: they must only be given to those who receive the app. A closed module
  next to the library, using only its public API, remains allowed.
− Rust crates linked statically by a Rust program are closer to the GPL in practice.

Not reviewed by a lawyer.
