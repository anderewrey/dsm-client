# Real players on DSM Audio

What released open source players do with the folder of DSM Audio, in an emulator: a reference of interoperability, not a test that
passes or fails. Each player gets the same scenario, by its screen, as from a person: choose the folder in Android's picker, scan, covers,
play, next song, end of a song, then airplane mode with each choice of "When a song cannot be read".

- `run.sh <package>`: starts `mock-nas`, logs DSM Audio in, runs `play.py`. Needs what `emulator/test.sh` needs, and the player installed.
- `play.py`: the scenario, and how each player is given a folder. Its `RESULT` lines are the result.
- `phone.py`: the screen, the taps, and what Android says is playing.
- The workflow "Players" runs it on GitHub, one phone for each player. A push plays `minimal` (the songs show, one plays): about 4 minutes.
  Started by hand, it offers the other parts: `cuts` and `long` (the network goes early in a song) 5 to 9 minutes, one choice of the
  airplane mode 8 to 10, everything 30 to 40. Most of it is the reading of the screens, 2 s each.
- The APKs are downloaded for the run and never enter the repository.
  That of Musicolet stays out of the artifacts and caches too: others can take those.
  A new version of a player may move its buttons: the log has the texts of each screen, and a small picture in base64 (`PICTURE`).

Songs are silent: that a player sounds is read from Android (an audio player that is started, a position that moves), not heard.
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

Seconds of sound the player could get, from what the app gave it. Each song has only its start on the phone, as after a scan; "all" is the
whole song. Songs have 320 kb/s. Those of 30 s have no cover;
that of the 3 min ones counts for 4 s too many in their partial figures. In each cell: with the network as fast as the
emulator has it / with that of the author's phone on mobile data, 0.12 s for each part of 128 KB, which `mock-nas` imitates. One pass each,
two for Musicolet; `play.py` now only plays the second.

| Network gone after | Auxio | Symphony | mpv | VLC | Fermata | Musicolet |
|---|---|---|---|---|---|---|
| 1 s, song of 30 s | all / all | 10 / 10 s | all / all | 8 / 10 s | all / all | 7 / 7 s |
| 4 s | all / all | 19 s / all | all / all | 10 / 10 s | all / all | 9 / 10 s |
| 5 s | all / all | 19 s / all | all / all | all / all | all / all | 9 s or all / 23 s |
| 8 s | all / all | all / all | all / all | all / all | all / all | all / all |
| 5 s, song of 3 min | 85 / 85 s | 27 to 39 / 29 s | all / all | all / 141 s | all / all | 29 / 29 s |
| 12 s, song of 3 min | not tried / 85 s | not tried / 170 s | not tried / all | not tried / all | not tried / all | not tried / 180 s, or all |

mpv and Fermata read the whole file at once. The others read some way ahead, then pause; DSM Audio downloads the rest only when they read again
after 3 s. Until then the song is cut when the network goes. Auxio reads 85 s at once, then
nothing more for at least 12 s. What changes between passes is when the player happens to read again, more than the speed.

What it says for DSM Audio:

- "Refuse to open it" is the best default here too: nobody plays the wrong thing, and Auxio even goes on with the songs that are there.
  None does well with the end of file.
- Fermata asks for covers as thumbnails of the documents (`openDocumentThumbnail`), which the app does not offer. Only Musicolet looks for `folder.jpg`.
- A song is kept whole once the player reads on after 3 s. Symphony and VLC read far ahead, then pause: in one pass the network went 8 s after the start,
  before they had read again, and the song was cut before its end. Musicolet does the same, and Auxio with a long song.
- Symphony's crash is its own: it stops a `MediaPlayer` that never started.
