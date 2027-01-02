# Real players on DSM Audio

What released open source players do with the folder of DSM Audio, in an emulator: a reference of interoperability, not a test that
passes or fails, but for one: the real Musicolet must show a cover found on the web for a folder without one, in its list and while the song plays, before
anybody approves it. The workflow "Covers in Musicolet" checks it at each change of the code of the covers, by the colors on the screen. Each player gets the same scenario, by its screen, as from a person: choose the folder in Android's picker, scan, covers,
play, next song, end of a song, then airplane mode with each choice of "When a song cannot be read".

- `run.sh <package>`: starts `mock-nas`, logs DSM Audio in, runs `play.py`. Needs what `emulator/test.sh` needs, and the player installed.
- `play.py`: the scenario, and how each player is given a folder. Its `RESULT` lines are the result.
- `phone.py`: the screen, the taps, and what Android says is playing.
- The workflow "Players" runs it on GitHub, one phone for each player. A push plays `minimal` (the songs show, one plays): about 4 minutes.
  Started by hand, it offers the other parts: `cover` (one is found for a folder without one, 6 minutes), `cuts` and `long` (the network goes early in a song) 5 to 9 minutes, one choice of the
  airplane mode 8 to 10, everything 30 to 40. Most of it is the reading of the screens, 2 s each.
- The APKs are downloaded for the run and never enter the repository.
  That of Musicolet stays out of the artifacts and caches too: others can take those.
  A new version of a player may move its buttons: the log has the texts of each screen, and a small picture in base64 (`PICTURE`).

The sound is really heard. Each song of `mock-nas` is made of tones: one tells the song, another the second. The test player listens to the
output of the phone with Android's Visualizer, whichever app plays (`Ear.kt`), and `phone.heard` puts it in words. Its first half second has a
hole of 0.1 s with every player: that of the listening, not of the player.
Musicolet is not open source: its copy is read from a draft release that only the owner of the repository sees.

## What they did (2027-01-01)

Android 14, DSM Audio of that day, ten songs of 30 s. Auxio (F-Droid build 75), Symphony (115), mpv (48), VLC (13070208), Fermata 2.0.4. Five
passes for the first four, each corrected after the one before (four for mpv); they agree, except where said. Three passes for Fermata, two of
them complete. The last pass had all five.

| | Auxio | Symphony | mpv | VLC | Fermata | Musicolet |
|---|---|---|---|---|---|---|
| Takes the folder | yes | yes | yes, as a list of files | no: storages and network only | yes | yes |
| Scan of 12 songs | 6.2 MB (48 KB and the end of each) | 4.5 MB (16 KB and more) | none | none | none, titles asked of DSM Audio | 6.6 MB (16 to 400 KB and the end of each) |
| Covers | yes | yes | yes, while it plays | not seen: it plays behind Files | none: see below | yes |
| Plays | yes | yes | yes | a song opened from Android's Files, sometimes without its title | yes | yes |
| Next song, and by itself at the end | yes | yes | no: one song, then its list | no: one song | yes | yes |
| Plays again once the network is back | yes | yes | yes | yes | yes | yes |

In airplane mode, with the first song whole on the phone and only the start of most others. First what follows the song, then what an absent
song chosen by hand does:

| Choice | Auxio | Symphony | mpv | VLC | Fermata | Musicolet |
|---|---|---|---|---|---|---|
| Refuse to open it | skips to the next song kept, at once | stops on the absent song; chosen by hand, **its own crash screen** | back to its list | nothing starts | tries for 30 s, then stops; chosen by hand, tries without end | stops after the song, and does not go on; chosen by hand, nothing starts |
| Open it without its sound | the same | the same: refused (1) | refused (1) | refused (1) | refused (1) | the same: refused (3) |
| Play its start, then end of file | 3 s of sound, then silence for the length of the song, then the next | either about 5 s on each song, one after the other, or stuck on the song that ended, its clock running, silent (2) | 3 s, then its list | 3 s, then stops | stays between two songs, silent | a few seconds of the next song, then silence; a minute later, the same with the one after |
| Play its start, then read error | about 5 s on each song, one after the other | the same two outcomes (2) | 3 s, then its list | 3 s, then stops | 3 s, then stops | the same as with the end of file |

1. DSM Audio opens a song without its sound only when it knows that a player has scanned it. mpv, VLC and Fermata never scan. Symphony scanned, and was
   refused all the same: its scan reads too little to be recognised as one.
2. Stuck on the first song in three passes of five with the end of file, in one of five with the read error, where it also stayed on a later
   song at times. The choice does not decide it: the same one gave both outcomes.
3. Not explained: Musicolet had scanned the songs.

Musicolet is 6.9 (build 445), with one pass or two of each part. On the author's phone, with 6.15, the choices gave the same: "Refuse" stays put, the
last two play the start of two songs, then nothing. Its tab of folders stays empty here when it shows them as a tree; the flat list ("Linear") has them.

## When the network goes early in a song

How far the song is heard, in seconds from its beginning. Each song has only its start on the phone, as after a scan; "all" is the whole song.
The network is as slow as the mobile data of the author's phone: 0.12 s for each part of 128 KB, which `mock-nas` imitates. One pass, in
brackets what was downloaded when that is more.

| Network gone after | Auxio | Symphony | mpv | VLC | Fermata | Musicolet |
|---|---|---|---|---|---|---|
| 1 s, song of 30 s | all | 5 (10) | all | 6 (10) | all | 3 (6) |
| 4 s | all | all | all | 6 (10) | all | 6 (10) |
| 5 s | all | all | all | 26 (29) | all | 19 (23) |
| 8 s | all | all | all | all | all | all |
| 5 s, song of 3 min | 120 | 18 (24) | all | 67 (70) | all | 21 (24) |
| 12 s, song of 3 min | 120 | all | all | all | not played (1) | 162 (165) |

1. It opened the song and stayed paused, twice. In an earlier pass it played, and had it all.

mpv and Fermata read the whole file at once. The others read some way ahead, then pause; DSM Audio downloads the rest only when they read again
after 3 s. Until then the song is cut when the network goes. Passes differ by when the player happens to read again, more than by the speed:
Auxio had 85 s of the long songs in others, Symphony 19 s of a short one at 4 s, VLC all of it at 5 s.

What only listening shows:

- **The last 3 s that arrived are not heard** with Musicolet, VLC and Symphony. The sound of the first two stops where one read of 128 KB ends,
  one read before the last that the app answered. Android's storage explains it: the kernel reads ahead of the player, and as this kind of file
  does not announce `FUSE_ASYNC_READ` (`libappfuse/FuseBuffer.cc`), the player waits for that read too (`fuse_send_readpages` in the kernel),
  although its own bytes are there. Read in their sources, not proved by a trace. Auxio has so much ahead that the wait ends before it matters.
- **The player says that it plays while nothing is heard**: Musicolet, VLC, Symphony and Auxio, for as long as it was watched. On the screen of
  Musicolet the clock stands still, with the button of a song that plays. At the end of a song kept whole, it does the same at 0:00 of that song.
- With only refused songs left, Auxio tries one after the other without end, one or two each second, silent.
- From a song to the next, with the network: no gap with Auxio and Musicolet, 0.3 s with Fermata, 0.6 s with Symphony.
- VLC has a hole of 0.1 s about 2 s after the start of a song, in all three passes.
- Symphony crashes now and then by itself (`ForegroundServiceDidNotStartInTimeException`): in three of six runs.

## When the network comes back, or only slows

A song of 3 min, the trouble 5 s after its start, then a good network again. One pass. mpv, VLC, Fermata and Auxio never fell silent, in any of
them: they had read enough ahead. Silences of the two others:

| Trouble | Musicolet | Symphony |
|---|---|---|
| Airplane mode, 10 s | none | none |
| 25 s | 10 s, then goes on by itself 1 s after the network, nothing lost | 15 s, the same 3 s after |
| 60 s | 28 s, then 4 s of sound, then nothing more, though the network came back; pause then play does not help | the same: 27 s, a few seconds, nothing more |
| The NAS does not answer, 10 s | 1 s, then goes on, nothing lost | 5 s, the same |
| 25 s | 27 s, 18 s of them with a good network, then goes on, nothing lost (before 2027-01-01 19:00: the song was lost) | the same |
| 60 KB/s for 60 s (the song needs 40) | none | none |
| 36 KB/s for 60 s | 1 to 2 s every 13 s or so, nothing lost | 1 to 3 s, the same |

- After about 27 s without a network, DSM Audio tells the player that the song ends there ("answers END OF FILE" in its log), whatever the
  choice in Settings but the read error. The player ends the song, or stays on it; the network that comes back later changes nothing.
- It used to do so after 45 s when the NAS did not answer, even if it answered again meanwhile: it waited up to 30 s to know whether its session
  was still good, and did not ask for the song once more. Musicolet then played the next song while its screen showed the first. Now the
  question takes 8 s at most, and a song is only given up after a try begun at the end of the wait.
- Musicolet: with the network, the next song starts. Without, it is refused, and Musicolet stays silent.

Pressed 21 s after the network went, while the player waits for DSM Audio: pause, then play, are obeyed at once by all six. Next is too by Auxio,
Symphony and Fermata; mpv and VLC had one song only. **Musicolet only obeys to next once its read has ended**, 23 s later: a longer wait in DSM
Audio would block it for as long. No player was reported as frozen by Android; whether the screen of Musicolet answers meanwhile was not tried.

What it says for DSM Audio:

- "Refuse to open it" is the best default here too: nobody plays the wrong thing, and Auxio even goes on with the songs that are there.
  None does well with the end of file.
- Fermata asks for covers as thumbnails of the documents (`openDocumentThumbnail`), which the app does not offer. Only Musicolet looks for `folder.jpg`, and only once told to:
  Settings, Song library and tags, "Use folder.jpg, cover.jpg etc files", which is "Never" in a new installation (6.9).
- A cover that comes while a song of its folder plays (part `cover`, 2027-01-01): Musicolet asks once if `folder.jpg` is there, and believes the answer until it
  is closed for good. So DSM Audio says that it is, and refuses to open it as long as there is none: the next song of the folder then shows the cover. The song that
  was playing keeps the image of Musicolet until Musicolet is closed for good, even when it is played again. No scan is needed.
  A folder scanned by Musicolet with an older DSM Audio, which said that there was no `folder.jpg`, shows its cover all the same once DSM Audio is updated, with Musicolet
  closed or not (6.9, 2027-01-02). With "Never", none shows. One found on the web, neither approved nor played, shows in its list at its next start, before any song plays.
- A song is kept whole once the player reads on after 3 s. Symphony and VLC read far ahead, then pause: in one pass the network went 8 s after the start,
  before they had read again, and the song was cut before its end. Musicolet does the same, and Auxio with a long song.
- Symphony's crash is its own: it stops a `MediaPlayer` that never started.
