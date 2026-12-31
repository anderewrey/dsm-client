# dsm-client

Makes the music of a Synology NAS available to the music players you already have. Two products:

- **[DSM Audio](apps/android/README.md)**, an Android app, shares the music of Audio Station as a folder of Android's file
  picker, which players such as Musicolet and Fermata can open. It is not a player, and installs nothing on the NAS.
- **The library** that it is built on: a client of the DSM Web API, written once in Rust and used from Kotlin and Swift. It
  handles what every app that talks to a NAS has to get right: HTTPS, login with 2FA, sessions that DSM ends without notice.

**Unofficial.** Not affiliated with or endorsed by Synology; DSM and Synology are their trademarks. The
Audio Station Web API is not officially documented.

**Early development.** No release of either, no stable API. The rest of this page is about the library.

## What the library does today

- Finds the APIs a NAS offers and picks compatible versions.
- Finds the NAS at the address the user gives, or from a QuickConnect ID: directly if possible, else through
  Synology's relay, and finds it again when the phone changes network.
- Logs in, asks for an OTP once per device, and keeps the device known afterwards.
- Renews the session by itself when DSM ends it, and takes it up again after a restart of the app.
- Browses the library by folder, artist, album or playlist, or as one list of every song, with the path and tags of each song.
- Gives the URL of a song to the app's own player, and the URL of the cover of a song or folder.

The library does not play audio, store secrets on disk by itself, or sync a catalog: those belong to the app
(see [`docs/adr/`](docs/adr)).

```kotlin
DsmAndroid.init(context)                                 // Android only, once
val dsm = DsmClient(typed, secretStore, logger)          // "nas.example.com:5001", or a QuickConnect ID: "my-nas"

if (!dsm.resume()) {                                     // nothing remembered
    dsm.login(account, password, "My phone", otpCode = null, remember = true)
}                                                        // throws OtpRequired: ask, then call again
val album = dsm.listAlbums(offset = 0u, limit = 100u).albums.first()
val songs = dsm.listSongs(album.name, album.albumArtist, offset = 0u, limit = 500u).songs
val url = dsm.streamUrl(songs.first().id)                // contains the session: never log or share it
```

`secretStore` is written by the app with the secure storage of its platform.

One field is enough for the user. A single word, or any `quickconnect.to` address, is a QuickConnect ID, which is sent
to Synology to find the NAS. Anything else is an address, `https://` being added if it is missing.

When the phone changes network, call `dsm.networkChanged()`: on Android, from `onAvailable` of a callback given to
`registerDefaultNetworkCallback`, except the first time, which only tells the current network.

## Platforms

| | State |
|---|---|
| Android (Kotlin) | Used on a real phone with a real NAS: login, browsing, playback, session renewal. QuickConnect, relay included |
| iOS (Swift) | Builds for device and simulator. The bindings are tested on macOS; nothing has run on an iPhone |
| Linux | Development and tests |

Checked against one NAS so far: DSM 7.4.1, Audio Station 7.2.1.

## Known limits

- **No search yet.**
- **Covers of songs and folders only**: how DSM answers for an album or an artist is not understood yet. The cover of a folder
  without an image file may be the one of a song in it. DSM seems to make covers smaller: 480 px at most so far.
- **Playlists are read only, and not checked against a real NAS yet**: how DSM answers comes from another client's use of it.
- **HTTPS with a certificate the system trusts, only.** Plain HTTP and self-signed certificates are refused.
  So is a valid certificate reached by the LAN IP: use the name it was issued for, or QuickConnect, which gives the
  LAN address a name of its own.
- **Without `networkChanged()`, the first call after a change of network may take about 4 s**: the time to notice that
  the old address is silent. With it, there should be no such wait: tested with a mock NAS, not measured on a phone.
- **A one-word local name needs its `https://`**: `nas` is taken for a QuickConnect ID, `https://nas` is not.
- **Synology's relay has only been used for about a minute at a time.** Whether it holds for a whole song is not known.
- **QuickConnect needs DNS**, even at home: without Internet, the name of the LAN address may not resolve.
- **After a change of network, ask for a new `streamUrl`.** One given before leads to the old address.
- **Swift: cancelling a `Task` does not stop the request**, which ends by itself, at worst after a timeout. UniFFI
  does not support it yet; Kotlin is not affected.
- **Android 9 (API 28) or later**: the generated Kotlin calls a function that older versions lack.
- **Android: `DsmAndroid.init(context)` is mandatory.** Without it, the first connection panics.
- **No packages.** Apps build the library from source: see [`bindings/kotlin`](bindings/kotlin/README.md).
- 2FA by OTP code only: no approval on another device, no passkey.

## Build and test

```sh
cargo test --workspace        # against crates/mock-nas, an HTTPS mock that replays captured responses
bindings/smoke.sh kotlin      # generates, compiles and runs the Kotlin bindings (JDK and Gradle)
bindings/smoke.sh swift       # same for Swift, on macOS; adds a test CA to the system keychain
```

No test talks to a real NAS. The Android app is built apart: see [its page](apps/android/README.md#build).

## Licence

Copyright © 2026 anderewrey. dsm-client is free software under the **GNU Lesser General Public License, version 3
or later**: see [`COPYING.LESSER`](COPYING.LESSER) and [`COPYING`](COPYING).

In short, and without replacing the text of the licence: any app may use dsm-client, open or closed, free or
paid. An app that is given to others must then:

1. **Say so prominently**, for example in its "About" or licences screen, with a copy of both licence texts:

   > This app uses dsm-client (https://github.com/anderewrey/dsm-client), copyright © 2026 anderewrey, under the GNU
   > Lesser General Public License, version 3 or later.

2. **Give the source of dsm-client** as used in the app, changes included, under the same licence.
3. **Let its users replace dsm-client** with a version of their own, and not forbid it in its terms.

The third point is hard for a closed app, above all on iOS. If it stops you,
[open an issue](https://github.com/anderewrey/dsm-client/issues): other terms can be agreed.

An app also carries the licences of the libraries dsm-client contains; `cargo deny list` shows them.

Contributions are welcome: see [`CONTRIBUTING.md`](CONTRIBUTING.md).

## Where to read more

- [`docs/plan.md`](docs/plan.md): roadmap, current step, open questions.
- [`docs/architecture.md`](docs/architecture.md): how it is built, and the rules it follows.
- [`docs/adr/`](docs/adr): decisions and their reasons.
- [`spec/sources.md`](spec/sources.md): what is known of the DSM Web API, and how sure each fact is.
- [`tools/capture`](tools/capture/README.md): recording anonymized responses of your own NAS.
