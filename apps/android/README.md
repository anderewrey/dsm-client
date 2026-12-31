# DSM Audio, the Android app

Shares the music of a Synology NAS with the music players of an Android phone, as a folder of the system's file picker.
It does not play music, and installs nothing on the NAS.

**Unofficial.** Not affiliated with or endorsed by Synology; DSM and Synology are their trademarks.

**No release yet.** The CI builds an APK for each commit, to download from its run with a GitHub account.

## Use

1. Log in with the address of the NAS or its QuickConnect ID. The OTP is asked once.
2. In the player, choose to add a folder. In Android's picker, open the menu and choose DSM Audio: it opens on the
   music folders of the NAS. Take one of them, or several, one after the other.

The playlist files of the NAS (`.m3u`, `.m3u8`, `.pls`) are in their folder, next to the songs, as they are. For them, the
account also needs the File Station permission in DSM (Control Panel, Application Privileges), and to read the folder.
Without it, only the songs show, and the log of the app says "no playlist files".

| Player | State |
|---|---|
| [Fermata](https://github.com/AndreyPavlenko/Fermata) | Tried on a phone and in a car. Opens a folder at once |
| Musicolet | Tried on a phone. Reads each song once to know its tags: about 0.3 s per song at home |

These trials were made with the test app this one comes from.

## Known limits

- Android 9 or later.
- The certificate of the NAS must be one that Android trusts, as for the library.
- After a restart of the phone, open the app once: Android may otherwise stop it while a player reads.
- No covers besides those inside the songs, nothing offline yet.
- Playlist files are not tried on a real NAS or a phone yet. The app does not change them: if the player finds the songs depends on how
  the file names them. A folder without music may be missing, with its playlist files, if Audio Station does not list it. The one where
  Audio Station writes its group playlists, `playlists`, is always shown when it holds some. Its personal playlists are not shown.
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

A release is signed when `APP_KEYSTORE` (path) and `APP_KEYSTORE_PASSWORD` are set; the alias of the key is `app`.

### The signing key

Made once by the owner of the repository, from any browser:

1. In a password manager, make a password of 20 characters or more. Save it in the repository's
   [Actions secrets](https://github.com/anderewrey/dsm-client/settings/secrets/actions) as `APP_KEYSTORE_PASSWORD`.
2. Run [Create the signing key](https://github.com/anderewrey/dsm-client/actions/workflows/create-signing-key.yml), and download
   `signing-key.txt` from the run. It is the key, encrypted with the password.
3. Save the text of that file as a second secret, `APP_KEYSTORE_BASE64`, and in the password manager. Then delete the run: the
   repository is public, so anyone with a GitHub account can download the file until it expires, a day later.

**Keep that copy.** GitHub never shows a secret again, and without the key no update can be installed over the app.

## How it works

| File | Role |
|---|---|
| `NasDocuments` | The `DocumentsProvider`: what the picker and the players see |
| `NasTree` | Names songs by their path on the NAS, `/Artist/song.mp3`, and finds them again after a restart. Players keep these names |
| `RangeReader` | Reads a song in blocks, and goes on after a lost network or an ended session |
| `BlockCache` | The blocks read last, in memory |
| `ScanAhead` | Recognises a player that scans tags, and fetches the next songs. Never on a metered network |
| `ShareService` | Keeps the app alive while a player reads |
| `SharedNas`, `KeystoreSecretStore` | The dsm-client of the process, and its secrets, encrypted |
| `MainActivity`, `LogActivity`, `AppLog` | The screens and the log |
