# Real players on DSM Audio

What released open source players do with the folder of DSM Audio, in an emulator: a reference of interoperability, not a test that
passes or fails. Each player gets the same scenario, by its screen, as from a person: choose the folder in Android's picker, scan, covers,
play, next song, end of a song, then airplane mode with each choice of "When a song cannot be read".

- `run.sh <package>`: starts `mock-nas`, logs DSM Audio in, runs `play.py`. Needs what `emulator/test.sh` needs, and the player installed.
- `play.py`: the scenario, and how each player is given a folder. Its `RESULT` lines are the result.
- `phone.py`: the screen, the taps, and what Android says is playing.
- The workflow "Players" runs it on GitHub, about 35 minutes. The APKs are downloaded for the run and never enter the repository.
  A new version of a player may move its buttons: the log has the texts of each screen, and a small picture in base64 (`PICTURE`).

Songs are silent: that a player sounds is read from Android (an audio player that is started, a position that moves), not heard.
Musicolet is not open source: its copy is read from a draft release that only the owner of the repository sees.

## What they did (2027-01-01)

Android 14, DSM Audio of that day, ten songs of 30 s. Auxio (F-Droid build 75), Symphony (115), mpv (48), VLC (13070208), Fermata 2.0.4. Five
passes for the first four, each corrected after the one before (four for mpv); they agree, except where said. Three passes for Fermata, two of
them complete. The last pass had all five.

| | Auxio | Symphony | mpv | VLC | Fermata |
|---|---|---|---|---|---|
| Takes the folder | yes | yes | yes, as a list of files | no: storages and network only | yes |
| Scan of 12 songs | 6.2 MB (48 KB and the end of each) | 4.5 MB (16 KB and more) | none | none | none, titles asked of DSM Audio |
| Covers | yes | yes | yes, while it plays | not seen: it plays behind Files | none: see below |
| Plays | yes | yes | yes | a song opened from Android's Files, sometimes without its title | yes |
| Next song, and by itself at the end | yes | yes | no: one song, then its list | no: one song | yes |
| Plays again once the network is back | yes | yes | yes | yes | yes |

In airplane mode, with the first song whole on the phone and only the start of most others. First what follows the song, then what an absent
song chosen by hand does:

| Choice | Auxio | Symphony | mpv | VLC | Fermata |
|---|---|---|---|---|---|
| Refuse to open it | skips to the next song kept, at once | stops on the absent song; chosen by hand, **its own crash screen** | back to its list | nothing starts | tries for 30 s, then stops; chosen by hand, tries without end |
| Open it without its sound | the same | the same: refused (1) | refused (1) | refused (1) | refused (1) |
| Play its start, then end of file | 3 s of sound, then silence for the length of the song, then the next | either about 5 s on each song, one after the other, or stuck on the song that ended, its clock running, silent (2) | 3 s, then its list | 3 s, then stops | stays between two songs, silent |
| Play its start, then read error | about 5 s on each song, one after the other | the same two outcomes (2) | 3 s, then its list | 3 s, then stops | 3 s, then stops |

1. DSM Audio opens a song without its sound only when it knows that a player has scanned it. mpv, VLC and Fermata never scan. Symphony scanned, and was
   refused all the same: its scan reads too little to be recognised as one.
2. Stuck on the first song in three passes of five with the end of file, in one of five with the read error, where it also stayed on a later
   song at times. The choice does not decide it: the same one gave both outcomes.

What it says for DSM Audio:

- "Refuse to open it" is the best default here too: nobody plays the wrong thing, and Auxio even goes on with the songs that are there.
  None does well with the end of file.
- Fermata asks for covers as thumbnails of the documents (`openDocumentThumbnail`), which the app does not offer. Nobody here looks for `folder.jpg`.
- A song is kept whole once the player reads on after 3 s. Symphony and VLC read far ahead, then pause: in one pass the network went 8 s after the start,
  before they had read again, and the song was cut before its end.
- Symphony's crash is its own: it stops a `MediaPlayer` that never started.
