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
Musicolet is not open source and is not here.
