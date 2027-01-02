# DSM Audio, the Android app

Shares the music of a Synology NAS with the music players of an Android phone, as a folder of the system's file picker.
It does not play music, and installs nothing on the NAS.

**Unofficial.** Not affiliated with or endorsed by Synology; DSM and Synology are their trademarks.

**No release yet.** The CI builds an APK for each commit, to download from its run with a GitHub account.

## Use

1. Log in with the address of the NAS or its QuickConnect ID. The OTP is asked once.
2. In the player, choose to add a folder. In Android's picker, open the menu and choose DSM Audio: it opens on the
   music folders of the NAS. Take one of them, or several, one after the other.

The app has three screens. **Home**: the login, and the preparation of the songs for a faster scan. **Explore**: what Audio Station
answers right now, beside what the app offers to the players and what they last asked for, to tell where a problem comes from.
**Settings**: what a player is told when a song cannot be read, the size of the one cache and a button to clear it, the network allowed, **Debug** (the log), the logout. The app is in English only. It plays nothing.

| Player | State |
|---|---|
| [Fermata](https://github.com/AndreyPavlenko/Fermata) | Tried on a phone and in a car. Opens a folder at once |
| Musicolet | Tried on a phone. Reads each song once to know its tags: about 0.3 s per song at home |

These trials were made with the test app this one comes from. Auxio, Symphony, mpv and VLC were tried in an emulator only:
see `players/README.md`.

## Known limits

- Android 9 or later.
- The certificate of the NAS must be one that Android trusts, as for the library.
- After a restart of the phone, open the app once: Android may otherwise stop it while a player reads.
- Besides the covers inside the songs, only one per folder, for a player that looks for a file named `folder.jpg`. Musicolet looks for it once its setting "Use folder.jpg, cover.jpg
  etc files" is on, and shows one that came later from the next song of the folder on; the song that was playing shows it once Musicolet was closed for good. Audio Station
  chooses it: a file such as `cover.jpg` in the folder, else maybe the cover of one of its songs. Seen in Musicolet.
- The preparation goes on while the phone sleeps when it was started from the screen, on Android 14 and later. Otherwise the
  sleep of the phone puts it off. When the network or the NAS is gone, it waits and goes on by itself. Two things stop it that the app cannot
  change: a battery setting that restricts the app (it then shows a button to the setting), and Samsung's "sleeping apps".
- Offline, only the songs that are whole on the phone play: those listened to (downloaded whole while they play, on mobile data too), and
  those preloaded in Explore, song by song or by folder, album, artist or playlist. A song left before its end is kept in part, and goes on the
  next time. A preloaded song follows the same clean-up as the others; it is not protected, and a folder is not followed: what is added to it later is not
  preloaded by itself.
- A preload that would pass "Clean up above" asks first: raise it, or clear the songs used least recently. Nothing is cleaned for it unasked when it starts.
- In Explore, the songs of an artist or of an album come from the list kept on the phone, by their tags. Where Audio Station groups them otherwise, the
  NAS is asked, one row at a time. Playlists always take the NAS.
- A song is kept once the player reads on for more than 3 seconds. The next song of the player is not downloaded before its turn.
- The cache holds these songs, and the start and the end of the others once prepared, for covers. An hour after a player has scanned a
  song, the places that only a scan reads leave. To scan everything again then takes the NAS, about as without preparation.
- Without a network, a song that is not whole on the phone cannot be played. From 10 s after Android lost the network, a player that opens it is
  refused, or gets the song without its sound, or its start then an end or an error: a choice in Settings, as players differ. Musicolet falls silent
  with the last two. Refused (the default), Musicolet stays at 0:00 until another song is chosen, and the song does not show the cover inside it either. With a network but no answer from the NAS, only
  the last two apply.
- A song that loses the network while it plays waits about 30 s for it, then ends. What was received stays, and is never taken for the whole song.
- Opened when the NAS does not answer, the app shows the list kept on the phone, and the songs that are whole play. It connects when asked again.
- When the NAS refuses the login, Home asks for the password again. Nothing leaves the phone, and nothing insists: DSM blocks after a few failures.
- When the list of the NAS is suddenly empty, or has over 100 songs fewer, the old list and its songs stay until the user accepts the new one on Home.
  Fewer gone than that leave the phone by themselves.
- The first time, a cover waits for the NAS. Later it comes from the phone, and a change on the NAS shows one time later.
- A folder that holds songs, and for which Audio Station has no cover, can get one in Explore: from its three dots, or from the list "Folders without a cover".
  The app then asks [MusicBrainz](https://musicbrainz.org) and the [Cover Art Archive](https://coverartarchive.org), which receive the names of the album
  and of the artist; that list sends them for every folder it shows. A song that plays
  does it for its own folder, once, on mobile data too. Nothing is sent otherwise.
- The likeliest cover found, by that list or by a song that plays, goes to the players without a word of the user: it may be one of another album. Its folder stays in
  "Folders without a cover" until the user approves it there. It can be changed in Explore, or removed, and then none comes by itself for this folder.
  It never replaces one that the user chose. Musicolet keeps its own image for the song that was playing when a first search found one, until it is closed for good.
- A cover is saved at once in the small size (250 pixels) that the app already has. The large one (1200) comes after, four at a time, while the app runs: what is left
  goes on the next time a song plays or the list is opened.
- Instead of one found, an image of the phone, or one shared from the browser, where a search goes to DuckDuckGo.
- The covers chosen are only on the phone, and go to the players as `folder.jpg`: the NAS and the songs do not change. They stay when the cache is
  cleared and after a logout, until they are removed in Explore or the app is uninstalled. A folder that gets another path on the NAS loses its own.
- MusicBrainz takes one search per second from a phone, and refuses some when everybody asks at once: the app asks again a second later. 100 folders take
  2 minutes at best, several more when it refuses many. The search goes on while the app does
  something else, and what was found stays: if Android stops the app, it goes on from there when the list is opened again. An album it does not know, or writes otherwise, is not found.
- No playlists: make them in the player. Those of Audio Station are only shown in Explore.
- Two songs of a folder that have the same file name in a player's view are told apart by a number.

## Build

```sh
rustup target add aarch64-linux-android && cargo install cargo-ndk --locked
export ANDROID_NDK_HOME=...            # and ANDROID_HOME, or sdk.dir in local.properties
./build-library.sh                     # dsm-client, into library/
./gradlew testReleaseUnitTest assembleDebug
```

`-PtracePlayers=true` makes the log tell every call of the players, **with the real names of folders and files**. Without
it, that code is not compiled. The log masks the addresses of the NAS and the session in every build.

### Tests

- `./gradlew testReleaseUnitTest`: on the computer, in seconds. Each part alone, then `NasDocumentsTest`: a player in front of the real
  `NasDocuments`, under [Robolectric](https://robolectric.org). It replays the reads of Musicolet seen in the logs, and cuts the network before
  and during a song. The NAS is `FakeNas`, in the test itself, and the clock of the phone jumps. Android's own reading ahead, and real
  players, are not in it.
- `emulator/test.sh`: the whole app in an emulator, as the players see it. A test player (`testplayer`, another app) lists, scans, shows covers
  and plays songs of `mock-nas`, through Android, with airplane mode, a NAS that fails, and the change from Wi-Fi
  to mobile data and back, where the address at home says nothing. It also touches the screens as a person does, and copies songs with
  Android's Files, and opens, prepares and preloads a collection of 7600 songs, whose times are in its report. Needs an emulator without Google Play; how
  to build for it is at the top of the script. The CI runs it at each push.
- `players/run.sh`: real open source players (Auxio, Symphony, mpv, VLC, Fermata) on the app in an emulator, each through the same scenario.
  What each one does is in `players/README.md`. Not run at each push.

The test player uses Android's `MediaPlayer` and opens the next song a few seconds early, as Musicolet does by the logs of the app. It
is not Musicolet: what Musicolet makes of an error, the battery settings of a phone and the speed of a real NAS still take a phone.

A release is signed when `APP_KEYSTORE` (path) and `APP_KEYSTORE_PASSWORD` are set; the alias of the key is `dsm-client`.

### The signing key

Made once, on the computer of the owner of the repository (2026-12-31). To make another one would be to make another app: phones
refuse it as an update. For a fork, with a JDK:

```sh
keytool -genkeypair -keystore app.p12 -storetype PKCS12 -alias dsm-client \
    -keyalg EC -groupname secp256r1 -sigalg SHA256withECDSA -validity 18250 -dname "CN=dsm-client"
base64 -w 0 app.p12                    # the text of APP_KEYSTORE_BASE64
```

`keytool` asks for the password: 20 characters or more, made by a password manager. The CI takes both from the repository's
[Actions secrets](https://github.com/anderewrey/dsm-client/settings/secrets/actions), `APP_KEYSTORE_PASSWORD` and `APP_KEYSTORE_BASE64`.

SHA-256 of the certificate of DSM Audio, to check an APK with `apksigner verify --print-certs`:
`0713f05f55a29b88be8d2346bdf6da833a18b8d00c338c9343e7eef012b06a50`.

**Keep a copy of the file and of the password.** GitHub never shows a secret again, and without the key no update can be installed
over the app.

## How it works

| File | Role |
|---|---|
| `NasDocuments` | The `DocumentsProvider`: what the picker and the players see |
| `NasTree` | Names songs by their path on the NAS, `/Artist/song.mp3`, and finds them again after a restart. Players keep these names |
| `RangeReader` | Reads a song in blocks, and goes on after a lost network or an ended session |
| `BlockCache` | The blocks read last, in memory |
| `Catalog` | Every song of the NAS, kept on disk: the folders are listed from it, at once |
| `ScanStore`, `ScanSync` | The parts of the songs that a scan reads, kept on disk, and their download ahead |
| `Layout` | Where an MP3, FLAC or MP4 file holds its tags and its cover |
| `MediaStore`, `MediaKeeper` | The songs played, kept whole on disk, and their download ahead of the player |
| `SongCache` | Both stores as the one cache of the user: its size, and what leaves first |
| `SyncJob` | Runs that download in the background, on an unmetered network only |
| `Power` | What the battery settings of the phone let it do, for the log and the screen |
| `NasLibrary` | What of these belongs to the NAS of the last login. Erased at logout |
| `ScanAhead` | Recognises a player that scans tags, and fetches the next songs. Never on a metered network |
| `ShareService` | Keeps the app alive while a player reads |
| `SharedNas`, `KeystoreSecretStore` | The dsm-client of the process, and its secrets, encrypted |
| `FolderCovers` | The cover of a folder, asked of the NAS when a player looks for `folder.jpg` |
| `NasCovers`, `ChosenCovers` | The cover of any folder, the one chosen by the user first. Chosen ones are not part of the cache |
| `BareFolders` | The folders without a cover and what was found for them, kept on disk |
| `WebCovers` | Searches MusicBrainz and the Cover Art Archive |
| `CoverView`, `BareView`, `PictureActivity` | The screens to choose a cover: for a folder, for all those without one, from another app |
| `MainActivity`, `DebugActivity`, `AppLog` | The screens and the log |
| `English` | Sizes and dates in English, whatever the language of the phone |
| `ExploreView`, `NasReport`, `PlayerCalls` | The Explore screen, what it asks of the NAS, and what the players asked of the app |
