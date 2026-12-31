# ADR-0010: The Android app is a product of this repository

Status: accepted
Date: 2026-12-31

## Context

The author wants to listen to the music of a NAS in a music player that already exists, without maintaining one. A trial in
the Sillon fork showed how: an app with one screen exposes the NAS through Android's own `DocumentsProvider`, and any player
that opens a folder of the system can read it. Musicolet and Fermata did, unmodified.

It is what Synology's own music app does not offer, while DS file and Drive appear among the storages of Android. The
question was where that app belongs: in the fork, in a repository of its own, as an example here, or as a product here.

## Decision

The purpose of this repository is to make the music of Audio Station available to the music players people already have.
It holds two products:

1. **The library**, usable alone, on every platform it supports.
2. **The Android app**, in `apps/android`, which shares the NAS with the players of the phone.

Rules between the two:

- The app uses the public API of the library, like any other app. The library never depends on the app, and nothing is
  added to it that only this app needs (ADR-0009, principle 9).
- What ADR-0002, 0003 and 0004 leave to "the apps" is allowed in this one: reading bytes, a cache, secrets, and later the
  songs kept for listening offline.

Limits of the app:

- **No player.** No playback, queue, or media integration such as Android Auto: that is the player's work.
- **Music of Audio Station only.** Other files are left to Synology's DS file.
- Read only.
- Named "DSM Audio" (author's choice), and said to be unofficial in the app and in its page.

## Alternatives considered

- **An example.** It would have to stay minimal, while sharing a NAS well takes a cache, a service and care for slow networks.
- **A repository of its own.** A change of the library and of the app would take two commits and a pinned version between them.
- **The Sillon fork.** It is another person's player, of which the app uses nothing.

## Consequences

+ The library has a real user, built and tested with it at each commit.
+ Newcomers find something to install, not only something to build with.
− One app to maintain: Android versions, signing, releases.
− The CI also builds for Android.
