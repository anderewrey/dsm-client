# Plan

Working document, rewritten freely. Only the current and next steps are detailed. Durable decisions
live in `docs/adr/`, facts about DSM in `spec/` (with their status), scope and rules in `CLAUDE.md`.

Each step answers one question, is time-boxed, and is approved once (dependencies included).
Open questions do not block: they wait here until a step produces the evidence to settle them.

## Done: step 0, capture (2026-11-30)

`tools/capture` captured the author's NAS; anonymized fixtures are committed in
`fixtures/dsm-7.4.1-90080-Update-2/`, and what they prove is listed in `spec/sources.md` §0.
Main surprises: a `sid` used after logout gives error 105 (not 106/119), v7 login succeeds without
the Noise handshake,
`sort_by=random` breaks `total`, transcode works without the path suffix.

## Done: step 1, UniFFI spike (2026-12-30)

An Android app logs in, lists albums and songs and plays a song from the real NAS through dsm-client:
ADR-0001 accepted for Android. The surface is in `crates/dsm-ffi`; the test screen is "DSM spike" in the
Sillon fork ("Sillon TEST" app). What it taught:

- Sizes (arm64-v8a, stripped): `libdsm_ffi.so` 3.6 MB, JNA 0.18 MB; 16 KB page aligned.
- Times on the phone: library load + JNI init 37.5 ms, first `discover` 1358 ms (one run), calls on an open
  connection 86 to 190 ms. In the fork's CI, dsm-client takes about 20 s to build with a warm cache.
- The Kotlin bindings must be compiled by dsm-client itself: a field called `message` broke them, and
  only the fork noticed.
- Without `DsmAndroid.init(context)` the first HTTPS connection panics. Android is the only platform
  that needs such a call; the packaged library should do it by itself.
- Spaces must be sent as `%20` (see `spec/sources.md`).
- Distribution: no Maven for now (author's decision). The fork builds dsm-client from source at a pinned
  commit; a zip attached to a GitHub release is the next option if that becomes a burden.
- Not confirmed: the order of the songs in an album, the delay between the tap and the sound.

## Done: step 2, a session that lasts (2026-12-30)

An app uses dsm-client without the user noticing that sessions end. Tested with `mock-nas` from Rust, Kotlin and
Swift, and on the phone against the real NAS. What it taught:

- The real NAS answers 105 to a closed session; `AudioStation.Info` `getinfo` tells it from a missing permission.
- **A session left alone for 8 h 39 overnight was still alive.** No session ended by DSM itself was seen, so the code
  it would answer, and how long a session lasts, stay open questions.
- Resume after a restart without typing anything; log out asks for the password again, not for the OTP.
- Times on the phone: renewal 1.1 to 1.5 s, almost all of it the login. Start of the app 1.6 to 3.7 s, of which 0.7
  to 2.4 s to connect and list 982 APIs. Step 3a shows that at home
  the list itself takes 0.1 s: most of it is the first connection of the app. Not explained. A song starts 0.45 s after the tap.
- iOS: builds for device and simulator, with `IPHONEOS_DEPLOYMENT_TARGET` set (else aws-lc does not link). The Swift
  bindings pass the smoke test on macOS. UniFFI does not forward the cancellation of a Swift `Task`. Nothing has run
  on an iPhone.
- Keeping the password and the session in the app's `SecretStore`: ADR-0007.

## Done: step 3a, what can reach the NAS (2026-12-30)

Two probes from the test app, at home on Wi-Fi and on mobile data. All the addresses given by QuickConnect work over
HTTPS with a valid certificate, for dsm-client and for the platform's HTTP client. Facts and times in
`spec/sources.md` §3.3. What it decides:

- The LAN works with a name of Synology's: no need to trust anything special, and the player can use it.
- Relay: only the address on its own port. The web portal's is decrypted by Synology, so it is never used.
- At home, the LAN is not faster than the external address: no need to prefer it, the first to answer wins.

The log of the test app no longer masks names and IPs (author's choice: it is a development tool). Session ids stay
masked. Nothing changes for the repository, which is public: no real name, ID or IP in it.

## Done: step 3b, one NAS, several addresses (2026-12-30)

With a QuickConnect ID given once, the author listens at home and outside without logging in again. The design is in
`docs/architecture.md`, the facts in `spec/sources.md` §3.3. On the phone, against the real NAS:

- One login with an OTP, then none: by the LAN, Wi-Fi cut during a song, back on Wi-Fi, by the relay, by the LAN again,
  all with the same session.
- Relay: login, albums, songs, skips of 60 s. Music starts 0.6 to 1.4 s after the tap, against 0.4 to 1.1 s directly.
- The start of the app takes 1.3 to 1.7 s, most of it in its first connection. Not explained.

Closed by the author without a whole song through the relay, which was used for about a minute. If music stops there one
day, look first for a connection cut (a `getinfo` in the middle of the song in the log), a tunnel that expires, or a
speed that drops. Decisions: ADR-0008.

## Done: step 3c, finishing touches (2026-12-30)

- **One field.** `DsmClient(nas, …)` takes an address or a QuickConnect ID; `DsmClient.quickConnect` is gone. The ID is
  taken out of any `quickconnect.to` address, the web portal's included, because Synology decrypts what goes through
  the portal. Typing an ID is the choice ADR-0005 asks for.
- **`networkChanged()`**, called by the app: the next call and those under way look for the NAS at once, without the 3 s
  of silence. With a single address, a call under way is made again on a new connection.
- **Test app only:** the account, password and OTP fields are declared as such to password managers. For the OTP the
  hint is `2faAppOTPCode`, not Compose's `SmsOtpCode`. Which manager offers the code is not up to the app: KeePassDX
  looks for this hint, Bitwarden for Android knows no OTP field and copies the code instead (sources read 2026-12-30).

Seen on the phone with the APK v13: login by the ID and by an address, OTP asked for each new form of the address (the
test app keeps one store per text typed), a wrong OTP refused then a good one accepted.

Closed by the author without more tests on the phone. Not measured there: how fast the music is back with
`networkChanged()` (4.1 s without it; tested with `mock-nas` only), and what Bitwarden and the keyboard offer.

The whole CI passes with these changes, Swift included (`05c71b2`). GitHub often has no macOS machine: the Swift job is
then cancelled after 15 min, which says nothing of the code.

## Current step: 4, the author's folders in an existing player

Question: can the author listen to the NAS in a player that already exists, browsing by folder, without a music app to
maintain and with nothing more installed on the NAS? The collection is organised by folder and its tags are often
wrong. The player must be free, show folders first, and give each song of a mixed folder its own title and artist.
No new dependency. Search, playlists and album covers wait.

- **4a, capture:** done (2026-12-30), from the test app. Folders are listed one at a time in about 0.1 s, so an app can
  browse without a catalog; the whole collection with its paths takes about 6 s for 7642 songs, if an app needs one.
- **4b, throwaway integration:** done (2026-12-30), in the test app of the Sillon fork. Android's own `DocumentsProvider`
  shows the NAS as a folder that players can open; dsm-client gives the URLs, the provider reads the bytes, and the
  `sid` stays in the app. A foreground service keeps the app alive while the player reads.
- **4c, dsm-client:** `listFolder(folderId?, offset, limit)`, and the path and size of a song. Tested with `mock-nas` from
  Rust and Kotlin, and used by the test app instead of its raw call. No folder cover: the NAS answered 404 for the
  folder tried. No list of every song either, until an app needs a catalog.
- **4d, the whole collection** in the player: the author used Fermata in the car the same day, and it worked well. In
  the log of that trip:
  - No read failed, and the app stayed alive in the background for the 80 minutes of the log.
  - Wi-Fi was lost while a song was open; the following ones opened on mobile data. No block had to be asked for twice, so
    the recovery after a cut has still not been seen on a phone.
  - On mobile data a song's first bytes come in 0.3 to 1.6 s, against 0.1 to 0.3 s at home. Some later reads also wait
    1 to 1.6 s, while the player fills its buffer.
  - Fermata sometimes opens the same song four to nine times within a few seconds, at home and in the car. Not explained
    (a seek opens the file again, but the log does not tell seeks). Each time the data comes at once, so it only costs traffic.

  That trip was with the version before `listFolder`: the next one uses it. To be observed in normal use, without a test
  session: a song that follows by itself with the screen off, a badly tagged folder, and `listFolder` on the phone.

Decided with it: ADR-0009, proposed, and ADR-0010: the app that holds the provider is a product of this repository.

- **4e, the app moves here:** in progress (2026-12-31). `apps/android`, "DSM Audio", takes over from the test app of the fork:
  same provider, a new screen, addresses masked in the log. It has a new identifier, so the author logs in, picks the
  folders and lets Musicolet scan once more. The signing key exists since 2026-12-31 (`apps/android/README.md`).
  Not run on a phone yet.

- **4f, playlists: left out of the app** (2026-12-31). The author makes them in Musicolet. Audio Station answers with a list of
  songs, not a file, and Musicolet keeps playlists of its own: it copies a file when it imports one, and cannot follow a playlist
  of the NAS. Written, then removed:
  - a folder per playlist, songs numbered in order: what is closest to Audio Station's answer, but a folder for the player, whose songs
    may show twice in its library (commit 9e7ab4b, never tried on a phone);
  - the `.m3u` files of the NAS, as they are, through File Station: DSM refuses the session of Audio Station (160), seen on the
    phone. It would take a second login (`session=FileStation`), not tried (commits 264ce20 to 23f2a35).

  `listPlaylists` and `listPlaylistSongs` stay in the library, without a fixture of `getinfo`: `tools/capture --playlists` makes one.
- **4g, faster scans: written, to try on the phone** (asked by the author, 2026-12-31). The app prepares in the background what
  Musicolet reads. Metadata alone cannot do it: Musicolet asks the storage for none, and reads the files. A start of file made up
  from Audio Station's tags would be wrong for playback, which cannot be told apart for sure.
  - The list of songs (`listAllSongs`) is kept on disk, asked again when older than 15 min (a day on a metered network). Folders
    are listed from it, with the same ids as before. A folder without songs does not show any more.
  - What a scan reads, from 1605 songs in the author's logs: 0.41 MB on average, 0.26 MB for half of them. The start with the tag
    and the cover, then 32 or 100 KB at 20, 40, 60 and 80 % of the sound. Fetched ahead: the start, the tag and 24 KB after it, then
    44 KB at each place (0.34 MB per song, 55 % of the songs need nothing more, 1.2 request more on average), or 108 KB when all
    of it fits in the limit (0.6 MB, 74 %, 0.5 request).
  - For 7642 songs: about 2.6 GB, or 4.6 GB with a limit of 6 GB. The limit is a setting,
    and 2 GB of the phone stay free. What is kept is a cache (author's choice, 2026-12-31): nothing leaves below the
    size chosen in Settings, "Clean up above". Above it the songs played least recently leave first, a tenth of the size at once. A song that
    left comes back once played, or when the user starts the preparation again. Showing a cover or scanning is not playing.
  - The user starts it. Then new songs are prepared by themselves. It gives way to a player that waits for the NAS.
  - Without network or NAS it waits for it, 10 min at most, tries again after 1 s, then up to every minute, and at once when Android
    announces a network. After that Android starts it again, one minute later after each failure. A refused login ends it. On
    2026-12-31 the network came back within 5 s, but the 12 tries allowed were spent in 30 ms.
  - Started from the screen, it is a user-initiated job: Android's sources let those run in Doze and with the battery saver
    ([change](https://gitlab.e.foundation/e/os/android_frameworks_base/-/commit/90bf48b3741814624217f388cb97dd68cd750241)), so the battery exemption is not asked for.
    What Samsung adds is not documented for them: the log now tells the state of the battery at each start, and when Android blocks the network.
  - To see on the phone: the time it takes for all, and whether it goes on for hours with the screen off.
- **4h, covers and three screens: on the author's phone since 2026-12-31** (asked by the author, 2026-12-31). First tried in the test app of the
  fork (v26 to v29), then moved here.
  - Library: `coverUrl` for a song or a folder, `listArtists`, `listArtistAlbums`. No covers of albums or artists: the calls tried
    mostly answered 404 (`spec/sources.md`). To capture: the lists of artists, and the albums of one.
  - App: Musicolet asks the storage for `folder.jpg`, `cover.jpg` and other usual names. Audio Station lists no image, but gives the one
    of a folder with `getfoldercover`: offered as `folder.jpg`. For a folder without an image file, the answer may be the cover of
    one of its songs. To see on the phone: that Musicolet shows it, and that a song with a cover of its own keeps it. If not,
    `FolderCovers` is the only place to change.
  - Home (login, preparation), Explore (what Audio Station answers now, beside what the storage offers and what the player last
    asked for), Settings. It is there to check and to choose, never to listen. Playlists are shown there, not offered to players.
    The names it shows never reach the log. In English only, notifications too, and the log is under "Debug", where more
    tools will come (author's choices, 2026-12-31). Going back in
    Explore shows the list as it was left, with the time of its answer: open it again to ask again.
  - First trial of the app itself on the phone (2026-12-31, by the LAN): Musicolet scanned 538 songs with nothing prepared in 111 s, 0.21 s per
    song, 0.76 MB downloaded each. Only one read waited more than a second, and none failed. So the 7642 songs may take about 26 min and
    5.8 GB of Wi-Fi without any preparation, if the rest is alike. Preparing is for a slower network.
  - It never moved while the author listened (2026-12-31): any read of a player within 15 s paused it, even one served from memory. Now it
    pauses for 3 s when a player has waited for the NAS, and prepares one song at a time while one only plays. Also, 246 of 538
    songs scanned were known as such: in a song under about 1.3 MB the places a scan reads touch each other. Now told by the
    places themselves. Those missed so far are prepared for nothing, once.
  - The author's report on that version (build 122, 2026-12-31): "Tout a réussi". No log and no detail: how long it took, and whether
    the screen was off, are not known.
  - Musicolet keeps only 5.4 MB for the whole collection, and opens a song again to show its cover: its first 50 to 110 KB and its last
    8 KB (logs of v29). The end was not kept, so each cover still asked the NAS: it is now, and added to the songs already prepared.
    7396 songs take 2.6 GB, 350 KB each, of which at most 192 KB are the middle places, only good for a scan.
  - Home tells apart the songs prepared and those a player has already scanned, and says when nothing was started (2026-12-31:
    "2 %" and "0 B" side by side looked like a failure to the author).
  - Seen on the phone with the test app (v29, 2026-12-31): Musicolet shows the images of two folders. It asks for `folder.jpg` once
    per folder, then opens it again and again (64 times in half a minute), from the phone in a few ms. The NAS takes about 0.1 s for an image, twice or
    more the first time in a folder, to find its id. 28 prepared songs were scanned in 1.5 s with no download, 105 that were
    not in 56 s. The preparation did 561 songs in 161 s, then lost the network: it could not find the NAS again by itself, twice,
    until a player did. Corrected, not seen on the phone yet. Still to see: a song with a cover of its own.
- **4i, the LAN preferred: done, seen on the phone** (2026-12-31; ADR-0011: it replaces a point of the accepted
  ADR-0008). An external address won twice on Wi-Fi on 2026-12-31. Seen on the phone at home the same day: the LAN took over 6 ms after an
  external address, and the scan above went through it.
- **4j, the songs played are kept: written, to try on the phone** (asked by the author, 2026-12-31: a cache of the files themselves, filled
  at the app's own speed while a song plays, before any "keep offline"; then one cache for the user, not two).
  - A song is kept once a player still reads on 3 s after it opened it: a cover, a scan, or a song opened ahead of its turn reads a few places
    at once, then nothing. Blocks of 128 KB, one request at a time, from where the player is to the end, then the gaps. It waits
    while a player waits for the NAS. It stops with a song left before its end, and goes on the next time. Mobile data too.
  - What a player asks before it plays comes from the phone: the list, the type, the size, and the cover of the folder once seen.
    Tested with the network cut in the middle, a seek beyond what is there, a song skipped, and a restart without any network.
  - One size for all, 10 GB unless chosen otherwise, 2 GB of the phone left free. When it is full, what leaves first: the places that only
    served a scan already done, the songs played least recently, then starts and ends. The places leave anyway an hour after the scan:
    about half of the 2.6 GB of the preparation, by the figures of 4g. On the phone (2026-12-31), a new normal scan by Musicolet listed
    the whole collection in 5 s and opened 18 songs, none in the middle: the places are not missed. Its full scan reads every song again,
    and then needs the NAS. A new song during such a scan was not seen yet.
  - 5 of these 18 songs still asked the NAS for 256 KB to show their cover. Cause: Android reads ahead of the player by 16, 32, 64, then
    128 KB each time, up to two such steps past the end of the tag, and only 24 KB were kept there. All 5 stopped exactly on one of these steps
    (240, 368 or 880 KB), as 143 songs of the logs of v29 do. Corrected: enough is kept after the tag, and the songs already prepared get what they lack. About
    0.45 GB more for 7400 songs, estimated from 193 songs whose cover was shown: a third of them need more, 180 KB each. To see on the phone.
  - First trial offline by the author (build 134, 2026-12-31): a song kept played whole. Two faults, corrected, to see on the phone.
    One cover of some 40 was still missing: its file has a tag just under the size from which more was kept, or not of the MP3 kind; the log cannot
    tell which. Both are handled now, and what a player has to download for a cover is kept, whatever the reason. And a song that is not
    on the phone held the player for 24 s, again and again.
  - What a player is told then is a setting (author's choice). Tried in Musicolet by the author on build 135, with an end of file and with an
    error alike: the 128 KB kept play for 2 to 3 s, Musicolet opens the next song under the title of the first, and when that one stops too it opens
    nothing more and falls silent. So the song must fail before it plays. Two more choices, to try: the song is refused (the default), or opened with its tags but
    zeros for its sound, which may keep its cover. A play cannot be told from a cover when a song is opened, so refusing takes both.
  - Tried by the author on build 138: refusing works and stays the default. Musicolet stays at 0:00 and does not seem to go on by itself: in the log
    nothing more is asked for 12 s after the refusals. An end of file and an error still give 2 to 3 s of a second song. Without sound: Musicolet
    reads the whole file in about 0.15 s, with no error; what the author saw or heard then is not known. All four choices stay, for other players.
  - A song cut in the middle ends in the same way. If the next one is whole, it plays; if not, it is now refused. Not seen on the phone yet.
  - The next song is never guessed (author, 2026-12-31): the order may be random. Musicolet itself opens it only some 5 s before the end of the
    one that plays.

- **4k, preload and clear in Explore: written, to try on the phone** (asked by the author, 2026-12-31: no list of things kept apart, but each song tells
  whether it is in the cache, and can be preloaded or cleared; then the same for groups, in a good design). Sketched before it was finished.
  - One mark on the bottom right corner of the cover, the same for a song and a group: a cloud (nothing here), a ring (a part), an arrow in a disc
    (all); dots while it waits, a square while it comes. A group is worked out from its songs each time, never stored. A row without a cover gets a
    drawing of what it is, to carry the mark. Chosen by the author out of twelve sketches (2027-01-01), after the first mark was used on the phone: its
    check in a disc, at the end of the row, looked like a selection.
  - The mark is too small for a finger: three dots at the end of the row open the choices, with counts and sizes. Holding a row selects several, with a
    box in the place of the dots. Clearing a group is confirmed.
  - Preloading: on Wi-Fi unless chosen otherwise, four songs at once by parts of 4 MB, one at a time while a player plays, with the screen off too, after a restart too. A player that
    waits goes first. It removes the songs played least recently, never those of the same preload, nor tags and covers: it stops when full.
  - On mobile data, a preload waits for Wi-Fi unless Settings allows more, and Explore says so. A button to preload there anyway was turned down by the author (2027-01-01).
  - Clearing takes the sound and keeps the start and the end, so tags and covers still show.
  - Without the NAS, Explore shows the list kept on the phone, except playlists.
  - Explore keeps the order of Audio Station, which leaves punctuation out. Sorting in the app was turned down by the author: code to support for little (2027-01-01).
  - Checked with `mock-nas` and made-up songs, not on a phone.

- **4l, faster downloads: done, seen on the phone** (asked by the author, 2027-01-01). The preparation runs four requests at once, and a
  player gets as many. Preload took one song at a time by parts of 1 MB, the rest of a song being played one block of 128 KB at a time. Debug measured the speed
  (`SpeedActivity`, last in bb77bd2; removed at the author's request once the choices below were made). On the author's phone by the LAN, 5 GHz Wi-Fi, MB/s for 1, 2, 4, 6 and 8 songs at once:
  - 128 KB: 2.0, 3.9, 4.8, 4.8, 4.7. 1 MB: 10.4, 15.2, 21.1, 21.7, 23.3. 4 MB: 17.1, 22.5, 26.8, 28.5, 28.1. Whole songs: 20.0, 20.8, 25.8, 22.3, 23.0.
  - The first byte comes after 54 to 62 ms with one at a time, whatever the size but for whole songs (80), and after 100 to 120 ms with four. So what counts first is the size of the requests.
  - Nothing is written to disk in this test, and the fast steps lasted 2 to 3 s: real downloads will be slower.
  - On mobile data, by a direct address, for 1, 2 and 4 songs at once: 128 KB: 1.1, 1.8, 3.2. 512 KB: 2.6, 4.0, 4.5. 1 MB: 2.9, 4.4, 6.5. 4 MB: 3.3, 7.5, 7.6, from 2 to 4
    requests only. The first 128 KB are there after 112, 142, 164 and 425 ms, one song at a time.
  - After a change of network only a call finds the NAS again: until then a URL of a song has the old address. The test makes that call first. The app makes it by itself since (`SharedNas`).
  - Chosen by the author (2027-01-01): Preload takes four songs at once by parts of 4 MB. Each 128 KB is written as it comes, so that a cut loses nothing of what
    came; room is kept for the whole of each song under way; a player that waits cuts the downloads within one block. Seen on the phone on Wi-Fi the same
    day: 33 songs, 199 MB, in 6 s; 24 to 33 MB/s in three preloads, writing included, none failed.
  - The rest of a song being played stays in blocks of 128 KB (author's choice, 2027-01-01). Even on mobile data they come many times faster than the song plays;
    1 MB would only complete the song a few seconds sooner, for more code. To open again only if a measure in weak coverage shows 128 KB near the speed of
    playing, and then with 512 KB first.

Players, from their sources (2026-12-30; foobar2000 from its forum; tried with our provider: Fermata, and the start of a
Musicolet scan):

- [Fermata](https://github.com/AndreyPavlenko/Fermata) (GPL-3.0, active) is the first choice. It is made for folders,
  remembers the last song of each, opens any folder of the system picker, and lists a folder only when it is opened. It
  asks the provider itself for title, artist, album and duration, so no file has to be read to show them, and it can
  show file names instead of titles.
- [Symphony](https://github.com/zyrouge/symphony) (AGPL-3.0) opens such folders too, but reads the tags in every file
  of the collection during its scan: slow through the network.
- [foobar2000](https://play.google.com/store/apps/details?id=com.foobar2000.foobar2000) (free, closed source) is the next one to try: its author
  [opened it to folders of other apps](https://hydrogenaudio.org/index.php/topic,128884.0.html), and a user reports
  browsing one without a scan. Whether its folder view shows titles or file names is not known.
- [Resonus](https://github.com/juananzzz/resonus) (GPL-3.0) lists such folders, but keeps only the entries whose
  document id ends with an audio extension: ours do since v18, not tried yet. It also makes each folder an album.
- Musicolet (free, closed source, local files) accepts our folder and finds the songs, but opens each one. 1316 songs took
  22 min, two at a time, 2 s and 0.4 MB asked for each, so about 2 h 10 for the whole collection; the author stopped it.
  With less read ahead (v16), 0.5 to 0.6 s each: 1 h to 1 h 15. It shows the id of the chosen folder as a path. A stopped scan starts
  over. The
  author's verdict (2026-12-30, v21): it works, with the tree of folders, the albums and the artists, from three folders
  chosen apart; the first scan of a large folder is too long.
  From the trace of its calls (v19, 2026-12-30, 85 songs in 47 s):
  - It lists a folder with the id, name, type and modified date, not the size, and looks for a `.nomedia` file. So the date
    is the only sign of a changed file it has, and ours is empty. DSM gives none in the Audio Station answers captured;
    File Station would. Not needed for speed: a second scan, when it started again, listed the 85 songs and read none of
    them again. The other side, not tried: it may not notice a song whose tags were changed.
  - It plays: three songs in turn were read from their start, each held open until the next one (8 to 10 s).
  - It opens songs again to show them, for their cover it seems, and the song being played 7 or 8 times within 2 s. Each
    opening downloaded the same blocks again. Since v21 the test app keeps them in memory, 32 MB and 10 min at most, for
    every player; the gain is not measured yet.
  - It opens every song to read its start (the tags), its end, then about 32 KB at four places further on.
  - It asks `findDocumentPath` for the chosen folder within itself, is refused, and goes on: the answer would only repeat
    the id it has. Not worth adding.
  - One block failed and came back at the second attempt, without the player seeing it: the first recovery seen on a phone.
  - Almost all of a first scan is waiting for the NAS. Measured on 769 songs (v21): 1.06 s per song, two at a time, for
    about 7 blocks fetched one after the other, 85 to 95 ms each. The same 14 songs read again from the memory of the
    test app took 0.4 s instead of 6.3 s. The songs come in the order of our listing (781 times out of 781), and each is
    read at its start, at 20, 40, 60 and 80 %, and, by one of the two scanners of Musicolet, at its end.
  - So since v22 the test app fetches the next four songs ahead once it recognises a scan, four requests at a time, only on
    an unmetered network and while no song plays. Measured on the phone: 275 songs never scanned before in 79 s, 0.29 s per
    song instead of 0.43 to 0.54 s (v21, other folders), 1.04 MB downloaded per song, no failed read.
  - What is left is the NAS or the network answering, about 28 blocks (3.6 MB) per second, and the change of folder: the
    songs of the next folder are not known in advance, and the first one of each takes 0.7 s instead of about 0.2 s. More
    requests at a time might help; not worth it for a scan that is done once.
  - Musicolet also opens a few songs in a row to show their covers. v22 took this for a scan and prepared songs for nothing;
    v23 waits until a song of the row was read at four places or more.
- [Auxio](https://github.com/OxygenCobalt/Auxio) (GPL-3.0) accepts such folders, but has no folder view.
- If no player fits: a small OpenSubsonic server on the phone, in front of dsm-client, for free players such as Tempus.

- **4m, covers from the web: written, to try on the phone** (asked by the author, 2027-01-01, chosen from sketches). How to use it and its limits are in
  `apps/android/README.md`.
  - MusicBrainz and the Cover Art Archive: no key, and images may be kept on the phone. Tried on one album only (2027-01-01): an exact name with "(Remastered)
    [Disc 1]" finds nothing, its words without quotes find the album first. Album and artist are asked apart: put together, the album came out of the
    first five. MusicBrainz often answered 503 from a shared address, so a search is tried four times. No image was downloaded in that trial, `archive.org` being out of reach.
  - A folder is in the list only if neither it nor its first song has a cover. A proposal is ticked only if the album and the artist have the same names.
  - First trial on the phone (0.1.244): the list started again from nothing each time it was left. Now what is found, and what is ticked, is kept, and the
    search no longer depends on the screen.
  - Asked by the author (2027-01-01): a song that a player really plays (it reads on after 3 s), in a folder without a cover, has one looked for. Once for each
    folder; the player is served first, and what is found is added to the list, to accept.
  - Corrected by the author the same day: what is found for a song that plays is used at once, sure or not, with nothing to accept. One removed by the user does not come back,
    one chosen by the user stays. It also goes before the other searches.
  - Again by the author (2027-01-01): one used that way is not approved, so its folder stays in the list until the user says yes there.
  - The author still saw none in Musicolet with 0.1.262. In the log the cover came 12 s after the song began, and Musicolet does not ask again for the song that it shows,
    though the web had given it 24 minutes before. So what is found goes to a player as soon as it asks, in the small size that is here, then in the large one once a song plays.
    The log tells now each time a player opens a cover.
  - Found slow by the author, faster since (2027-01-01): one request for each album instead of up to three, its answers sorted here (same first album as before for 20 known
    albums out of 20, asked of the real MusicBrainz), four folders at once so that the images come while the next are searched, and one second of waiting after a
    refusal, as its `Retry-After` says, instead of 2, 4 then 8. Against a web made up in a test (0.45 s for a search, 1.5 s for an image), 15 folders: 35 s before, 17 s after; with half
    of the requests refused, 126 s and 33 s. The real one refused 4 requests out of 5 to our cloud machine. The log now has each answer and its time.
    If it stays slow: several albums in one request.
  - Saving was slow for the author (0.1.275, 2027-01-02): 101 covers took 8 minutes, 4.5 s each for the large image, one after the other. Saved now at once in the
    small size, the large ones after, without the screen.
  - Seen with Musicolet in the emulator (2027-01-01, `players/README.md`): a cover that comes shows from the next song of the folder on, as the app says from the start that `folder.jpg` is there; no scan needed.
  - To see on the phone: that Musicolet shows a cover chosen after it scanned the folder; a shared image from the browser; how many albums are found.

- **4n, hardening: done, to use on the phone** (asked by the author, 2027-01-02). The app and the library were searched for what breaks when the network
  drops, the phone is full, Android or the battery stops the app, or the NAS answers wrongly. 28 faults were reproduced by a test, 21 of them corrected, each
  with its test (`git log`). Without a correction, as too rare or too risky for the gain:
  - A song whose tags are changed on the NAS during its own preload leaves the list without being downloaded.
  - "From the phone" and "From the browser", for a cover, stop the app if the phone cannot take a file of 50 bytes.
  - A small cover found by itself stays small after one write that failed.
  - "Clear the cache" is not done if the app is closed while a download ends; a logout deletes the cache on the main thread: 2.3 s for 15,000 files on a computer.
  - A `null` in the answer of QuickConnect hides every address. Never seen.
  - Two changes of network during one call of the library: this call fails after 30 s. The songs do not go through it.
  - Read only: a cover just chosen can be lost by a cut of power; a transfer from phone to phone may take the data of the app, without the key that opens the
    secrets (`dataExtractionRules` would forbid it); the secrets of a NAS typed in two forms are kept under two names, and a logout erases one.
  - Measured with 7600 songs in the emulator of the CI (`LargeTest`): the list of the NAS in 4 s, read from the phone in 0.4 s; a page of Explore, 760 albums
    included, in 0.2 to 0.5 s with the screen never frozen more than 0.14 s; 40 MB of Java memory at most, 90 MB in all; 2 to 15 % of a processor while a screen just stays open. Once
    all is prepared, the list and the cache open in 1.7 s, in the background. Nothing slow enough to correct.
  - To see in the log of the phone: "list: N songs from the NAS". "not updated, IOException" would mean that the total of `Song.list` changes from one page to the
    next on a NAS at rest: the list is then refused since this step.

## Horizon (one line each, will change)

- More of Audio Station: search, album covers, playlists, ratings, random, transcode. Each is tried in the test app of
  the Sillon fork, which is a sandbox to develop dsm-client, not an app to finish: replacing all of its
  `SynoClient.kt` is not a goal.
- Listening offline: folders that are kept and followed. Turned down by the author for now (2026-12-31), in favour of 4k.
- Following the changes of the NAS in the app (asked by the author, 2027-01-01). The first and third points are done. Read in the code and tried with its cache classes:
  - Done: when the list of the NAS is empty or lost more than 100 songs, the old list and the files stay, and the user accepts the new one on Home. An
    index being rebuilt would else empty the cache. Not covered: new ids for the same songs, as many as before.
  - A file replaced with the same size, title, artist and album goes unseen: its old and new blocks mix, and Clear keeps the old start and end.
    Later, as it is the slow way (one request for each song): keep the `Last-Modified` of `stream.cgi` with the parts, and drop them when it differs. To capture first: that it changes after a retag.
  - Done: opening the app on Wi-Fi asks for the whole list at once, in the background; else it is asked when 15 min old (24 h on a metered network), as a
    folder is listed, and that first listing still gives the old one. The author wants what detects a change fastest. In the logs of the phone the whole
    list of 7642 songs takes 6.5 to 13 s, and finds every change that Audio Station shows. Asking only how many songs there are would take one short request, but miss a new
    tag, a new name, or as many songs added as removed; and the whole list would still have to follow. Not worth its code.
  - A song deleted on the NAS leaves the phone, preloaded by hand or not, as it does today (author's choice, 2027-01-01).
- "Clean up above" in the app: the preload part is done (2027-01-01), the rest is to clarify with the author.
  - What the author means: "un minimum avant nettoyage des unused", and albums seldom played leave "SI la taille de la cache déborde". It is a threshold
    that starts a cleanup, not a limit of the cache.
  - Done, chosen by the author from sketches: a preload that would pass the threshold, with the songs already waiting, is known before it starts. The user raises
    the threshold, or clears just enough of the songs used least recently (their number, size and last use are told), or gives up. Preloading counts as use.
  - Still a ceiling elsewhere: room is made before the threshold is passed, down to 90% of it, the songs used least recently first. The preparation stops
    there. A song played is always heard, but not kept if no room can be made. With less than 2 GB free on the phone, the threshold is lower. A preload can
    still stop midway if other songs or other files fill the room meanwhile.
  - Open: when the cleanup runs, and how far down; whether the preparation follows the same rule.
- Hardening: stable FFI surface, CHANGELOG, release process, automatic Android init.
- Python bindings if a consumer needs them; File Station only if needed.

## Open questions

Each one is settled by evidence (fixture, live test, spike), then recorded as an ADR if it is a decision.

| Question | How to settle it |
|---|---|
| Media URL contract: `_sid` in URL or cookie, TLS trust in the player, expired URL detection (a `sid` after logout gives 200 + error 105), URLs after an endpoint switch. Constraint: URLs that leave the app (media session, widgets, Android Auto) must not carry the `sid` (Sillon F1) | Playback step in the fork; then an ADR |
| What does a `sid` expired by timeout, or closed from DSM, answer? How long does a `format=sid` session last? At least 8 h 39 without use | The log of the test app, over time |
| After the phone is removed from DSM's trusted devices: does its open session go on, and is an OTP asked once it ends? The library then forgets the login (tested with the mock only). The NAS decides: no "forget this device" option in the library (2026-12-30) | If the need arises: remove the device in DSM, cut its connection there, tap an album, read the log |
| Do API calls work with a v7 `sid` without Noise and without sending the `synotoken`? | Only if v7 is ever needed: v6 works |
| `requestFormat: JSON` encoding of string parameters | Capture or live test when first needed |
| Does a song keep its id after Audio Station indexes the collection again? | Compare two captures; matters as soon as an integration keeps ids |
| Catalog change detection: no field known (compare `total` + ids, albums by `time`?) | When the app needs it |
| Artist vs album artist filters: what `artist=` matches on Album.list and Song.list | When browsing by artist is added |
| Parameter escaping (`,` → `\,`) still applied on DSM 7? | Live test when a parameter with a comma is needed |
| Minimum DSM / Audio Station versions supported (only DSM 7.4.1 captured so far) | More captures if someone has another version |
| Stream URL variants (`ext` vs path suffix) with ExoPlayer / AVPlayer | When covers and players are done in the fork |
| Playlist append with `updatesongs` `offset=-1`, `limit=0` | Live test (when playlists are added) |
| `profil.json` read through File Station by the fork | When the app needs it |

## Automated tests of the app (2027-01-01)

Asked by the author (2026-12-31), to do less by hand on the phone: first an emulator, then fast tests without Android, and real open source
players as a reference for interoperability. How to run them: `apps/android/README.md`.

- **Emulator, in the CI:** DSM Audio as it is, the real library, `mock-nas` with songs that can be played (`mock-nas music`), and a test player
  in another app. It goes through Binder, the kernel's reading ahead and Android's `MediaPlayer`, where the faults seen on the phone were.
  - First finding, not corrected: of a prepared song with no cover inside, or a small one, 128 KB of the start are kept. Android's own reader
    of tags (`MediaMetadataRetriever`) asks for 240 KB, so a player that uses it waits for the NAS, and fails without it. Musicolet asks for 48 KB
    only, and is not concerned. To correct it: `ScanSync.startOf`, about 0.14 MB more for each such song.
  - Second finding, rare: while the phone is busy, the kernel can read further ahead than the parts kept of a song that is prepared. Seen on
    3 songs in about 16 runs of the scenario, always in the first one after the phone started: after a place that a scan reads (read at 249856,
    asked again from 282624, 44 KB kept), and after the tag of a song with a big cover (from 405504, kept up to 409600). The song then
    waits for the NAS once; what follows the start is kept the next time. The scenario allows it for 2 songs.
  - Change of network (`NetworkTest`): from Wi-Fi to mobile data and back, with a NAS at two addresses. In the first run a song that plays went
    on both ways, and a preload stopped and went on as the setting says. Third finding, as the author saw it on the phone: the app does not look
    for the NAS by itself when the network changes. So "connected by LAN" is still told on mobile data, the first song opened there waits 5.1 s,
    and back home the songs still come by the Internet address, until something else is asked of the NAS. Corrected the same day:
    `SharedNas.watchNetwork` calls `checkSession` at each new network, unless the login was refused.
  - Screens (`HomeTest`), asked by the author (2027-01-01) instead of checks by hand: opened without the NAS, a login refused, a NAS that has
    lost its songs, a preload that waits for Wi-Fi, and whole songs copied with Android's Files in airplane mode, under their names and in
    their folders. Fourth finding, corrected the same day (`Runs`): a preload asked for just as the app connects could stop for good.
  - The marks on the covers were looked at once, in pictures of both themes, over eight covers from white to black: all can be read. The
    dotted ring of a song that waits is the faintest. No test is kept for it.
- **Without Android:** `NasDocumentsTest`, under Robolectric.
- **Real players:** Auxio, Symphony, mpv, VLC and Fermata, by hand on GitHub (workflow "Players"). What each one does is in
  `apps/android/players/README.md`. They confirm "Refuse to open it" as the default. None uses Android's own reader of tags: the first finding
  above concerns none of them.
- What still takes the phone: Musicolet itself (closed source), Samsung's battery settings, the car, the speed of the real NAS.

## How the phone tests go

The CI builds DSM Audio at each push, signed with the author's key, and the run's page gives it as an `.apk`, without a zip.
The author uses it, then sends the log saved from its log screen. The log masks addresses and sessions. A build with
`-PtracePlayers=true` also tells the names of folders and files: nothing from such a log goes in a repository.

The fork `anderewrey/sillon` holds the earlier test app ("Sillon TEST", last one v23), with test buttons that DSM Audio does not
have: relay only, end of session, capture of folders. It pins a dsm-client commit in `dsm-client.properties`. The original
project, `Inobody92/sillon`, is never touched.

## Research and experiments (pick when a step needs them)

- mitmproxy (or HAR export) in front of the current fork and the Audio Station web UI:
  exact call traces as a parity checklist.
- virtual-dsm (DSM in Docker/KVM): several DSM versions without hardware, if Audio Station installs.
- N4S4 and hacf-fr issues: when Noise became mandatory and for which session types.
- Production Rust + UniFFI projects (matrix-rust-sdk, Mozilla application-services, Bitwarden SDK):
  AAR/XCFramework packaging, tokio runtime, error mapping, binary size.
