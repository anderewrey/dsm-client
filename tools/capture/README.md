# tools/capture

Captures real DSM Web API responses and writes anonymized fixtures. Step 0 of `docs/plan.md`:
the fixtures are the evidence that settles the open questions about DSM's behaviour.

Standalone script, Python 3.9+ standard library only. Independent of the Rust crates.
Run it on your own machine: NAS credentials never leave it.

## Run

```sh
cp .env.example .env        # optional: DSM_URL, DSM_USER, DSM_PASSWORD, DSM_TLS_FINGERPRINT…
python3 tools/capture/capture.py --url https://nas.local:5001 --user alice
```

- The password is read from `DSM_PASSWORD` or prompted (never passed on the command line).
- Self-signed certificate: the SHA-256 fingerprint is shown and you confirm it, or set
  `DSM_TLS_FINGERPRINT` / `--fingerprint`. Every connection is then pinned to it.
- 2FA: the OTP code is prompted once. The script requests a device token and logs in again with it
  to check that the OTP is skipped.
- A failed password is **never retried** (DSM auto-blocks IPs after repeated failures). On a blocking
  login error the script stops logging in but still writes what it captured; `profile.json` says why.
- `--dsm-version "7.2.2-72806 Update 3"`: names the fixtures directory when `SYNO.DSM.Info` is
  refused (non-admin account). Without it the script asks.
- `--quickconnect-id <id>`: also queries Synology's public QuickConnect servers for that ID.
  Only use it if you use QuickConnect.
- `--keep-library`: keeps real titles, artists, albums, paths and playlist names in Audio Station
  responses. By default they are replaced: tests need the structure, not your collection.
- `--folders`: only browsing by folder. One login (one OTP), nothing about QuickConnect unless its ID is
  given. It adds its files to the fixtures of an earlier full capture and leaves the others alone.
- `--playlists`: same, for the songs of a playlist of each kind.
- `--discovery-only`: no login, only `SYNO.API.Info`.

The account needs Audio Station access. Use a test account if you can.

## What it captures

| Fixture | Question it answers |
|---|---|
| `info_query_all`, `info_query_entry` | API inventory and versions; `query.cgi` vs `entry.cgi` |
| `auth_v6_login[_otp]`, `auth_v7_login` | Login fields per version (`did` / `device_id`), OTP flow |
| `auth_v6_login_device_token` | Does the device token skip the OTP? |
| `dsm_info` | DSM version and model (for the profile) |
| `as_info`, `as_album_list`, `as_song_list`, `as_playlist_list` | Response shapes |
| `as_song_list_random` | Is `sort_by=random` honoured? |
| `as_pin_list` | `requestFormat: JSON` parameter encoding |
| `as_stream`, `as_stream_path_suffix`, `as_stream_transcode_mp3`, `as_cover_song` | Stream and cover headers (only the first bytes are read; no audio is stored) |
| `as_folder_root`, `as_folder_plain`, `as_folder_various`, `as_folder_mixed` (`--folders`) | First items of the root, of an album's folder, of one with songs from several albums, and of one with songs and subfolders |
| `as_folder_*_boundary`, `as_folder_page_2`, `as_folder_past_end` | Order of folders and songs, paging |
| `as_folder_getinfo`, `as_folder_unknown_id`, `as_cover_folder` | Folder details, error for an unknown id, folder cover |
| `folders_profile.json` | What listing every song with its path costs (time, size), and whether it agrees with the folders. Counts only |
| `as_playlist_songs_*` (`--playlists`) | Songs of a personal, shared or smart playlist: fields, order, paging, an unknown id, and `_odd`: a song without a path or tags |
| `playlists_profile.json` | Kind and number of songs of each playlist, and whether one holds a song twice. Counts only |
| `expired_album_list`, `expired_stream` | What a dead `sid` returns, for API calls and for streams |
| `qc_get_server_info_*`, `qc_request_tunnel` | QuickConnect directory and relay responses |
| `profile.json` | NAS profile: versions, certificate kind, 2FA, Noise API presence, QuickConnect |

Each fixture holds the request (path, parameters) and the response (status, headers, body).

## Output and review

- `captures/<timestamp>/`: raw responses (password and OTP removed, everything else as received).
  Git-ignored. **Delete after review.**
- `fixtures/dsm-<version>/`: anonymized fixtures. `sid`, device tokens, SynoToken, serial numbers,
  cookies, the account name, the NAS hostname, IP and MAC addresses, DDNS names and the QuickConnect ID
  are replaced by placeholders (`REDACTED-SID-1`, `192.0.2.1`, `nas1.example.com`, `user1`…).
  The account name is replaced everywhere it appears as a word, including in song metadata,
  unless it is a common DSM word (`music`, `admin`, `video`…): it would then corrupt protocol tokens
  (`music_123` ids, `has_music_share`), so it is only replaced as a whole value and in
  `/homes/<name>` paths. JWTs and QuickConnect `smartdns` names are replaced as a whole.
- Library content (titles, artists, albums, paths, playlist names) is replaced by placeholders
  unless `--keep-library` is given. Paths are replaced folder by folder
  (`/music/REDACTED-LIB_DIR-1/REDACTED-LIB_FILE-2.mp3`), so what is inside what stays visible, and so does
  a title that is only the file's name. Placeholder numbers mean nothing from one capture to another. Ids (`music_<n>`, `dir_<n>`,
  playlist ids) are kept, except those of playlists that are their name.
- Before writing, the script checks that no known secret remains. If one does, it writes nothing
  and lists where each one is (kind, fixture, JSON path; never the value).
- `--from-raw captures/<timestamp>`: re-runs the anonymization on an earlier raw capture without
  contacting the NAS (no new login, no OTP). Use it after a fix to the anonymizer.

The check only knows the secrets it saw. **Read the fixtures before committing them**
(`git diff`, and `grep -ri` for your name, your domain, your street…), then commit them.
