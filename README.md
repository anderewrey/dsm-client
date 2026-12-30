# dsm-client

A client library for the Synology DSM Web API, written once in Rust and used from Kotlin and Swift.
It handles what every app that talks to a NAS has to get right: HTTPS, login with 2FA, sessions that
DSM ends without notice. Audio Station is the first package covered.

**Unofficial.** Not affiliated with or endorsed by Synology; DSM and Synology are their trademarks. The
Audio Station Web API is not officially documented.

**Early development.** No release, no stable API, no licence chosen yet: the code can be read, not reused.

## What it does today

- Finds the APIs a NAS offers and picks compatible versions.
- Logs in, asks for an OTP once per device, and keeps the device known afterwards.
- Renews the session by itself when DSM ends it, and takes it up again after a restart of the app.
- Lists albums and the songs of an album, and gives the URL of a song to the app's own player.

It does not play audio, store secrets on disk by itself, or sync a catalog: those belong to the app
(see [`docs/adr/`](docs/adr)).

```kotlin
DsmAndroid.init(context)                                 // Android only, once
val dsm = DsmClient("https://nas.example.com:5001", secretStore, logger)

if (!dsm.resume()) {                                     // nothing remembered
    dsm.login(account, password, "My phone", otpCode = null, remember = true)
}                                                        // throws OtpRequired: ask, then call again
val album = dsm.listAlbums(offset = 0u, limit = 100u).albums.first()
val songs = dsm.listSongs(album.name, album.albumArtist, offset = 0u, limit = 500u).songs
val url = dsm.streamUrl(songs.first().id)                // contains the session: never log or share it
```

`secretStore` is written by the app with the secure storage of its platform.

## Platforms

| | State |
|---|---|
| Android (Kotlin) | Used on a real phone with a real NAS: login, browsing, playback. Session renewal: tested against the mock, not yet on the NAS |
| iOS (Swift) | Builds for device and simulator. The bindings are tested on macOS; nothing has run on an iPhone |
| Linux | Development and tests |

Checked against one NAS so far: DSM 7.4.1, Audio Station 7.2.1.

## Known limits

- **HTTPS with a certificate the system trusts, only.** Plain HTTP and self-signed certificates are refused.
  So is a valid certificate reached by the LAN IP: use the name it was issued for.
- **No QuickConnect yet.** A `quickconnect.to` address does not work as a NAS address.
- **Swift: cancelling a `Task` does not stop the request**, which ends by itself, at worst after a timeout. UniFFI
  does not support it yet; Kotlin is not affected.
- **Android: `DsmAndroid.init(context)` is mandatory.** Without it, the first connection panics.
- **No packages.** Apps build the library from source: see [`bindings/kotlin`](bindings/kotlin/README.md).
- 2FA by OTP code only: no approval on another device, no passkey.

## Build and test

```sh
cargo test --workspace        # against crates/mock-nas, an HTTPS mock that replays captured responses
bindings/smoke.sh kotlin      # generates, compiles and runs the Kotlin bindings (JDK and Gradle)
bindings/smoke.sh swift       # same for Swift, on macOS; adds a test CA to the system keychain
```

No test talks to a real NAS.

## Where to read more

- [`docs/plan.md`](docs/plan.md): roadmap, current step, open questions.
- [`docs/architecture.md`](docs/architecture.md): how it is built, and the rules it follows.
- [`docs/adr/`](docs/adr): decisions and their reasons.
- [`spec/sources.md`](spec/sources.md): what is known of the DSM Web API, and how sure each fact is.
- [`tools/capture`](tools/capture/README.md): recording anonymized responses of your own NAS.
