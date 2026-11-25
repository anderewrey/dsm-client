# DSM Web API — sources and findings

Research notes, 2026-11-30. Lists where knowledge about the DSM Web API comes from, how much each
source can be trusted, and what it changes for dsm-client. Nothing here is copied code: projects are
cited as references only. Every behaviour marked **to verify** must be confirmed by a fixture capture
or an opt-in live test before the library relies on it.

## 1. Official Synology documentation

Index: [Synology Dev Center](https://www.synology.com/en-global/support/developer).

| Document | Covers | Use for dsm-client |
|---|---|---|
| [DSM Login Web API Guide](https://global.download.synology.com/download/Document/Software/DeveloperGuide/Os/DSM/All/enu/DSM_Login_Web_API_Guide_enu.pdf) (last updated Apr 19, 2023, examples on DSM 7.0) | Request format, `SYNO.API.Info`, `SYNO.API.Auth`, common and auth error codes | **Primary reference for `dsm-core`** |
| [File Station API Guide](https://cndl.synology.cn/download/Document/Software/DeveloperGuide/Package/FileStation/All/enu/Synology_File_Station_API_Guide.pdf) | `SYNO.FileStation.*` (list, upload, download…) | Only if File Station is ever needed |
| [Download Station Web API](https://cndl.synology.cn/download/Document/Software/DeveloperGuide/Package/DownloadStation/All/enu/Synology_Download_Station_Web_API.pdf) | `SYNO.DownloadStation.*` | Out of scope; confirms the common request model |
| Audio Station Guide (Dev Center) | **Lyrics plug-in modules only** | No Web API documentation for Audio Station exists |
| [Developer Guide: Application Authentication](https://help.synology.com/developer-guide/integrate_dsm/web_authentication.html) | Cookie sessions for packages running on the NAS | Not applicable (we are a remote client) |

The Synology PDFs are copyrighted (personal copy only): link to them, never commit them.

### 1.1 What the official login guide states

- Requests: `GET|POST /webapi/<path>?api=<API>&version=<n>&method=<m>[&params]`.
  Response: `{"success": bool, "data": {…}}` or `{"success": false, "error": {"code": n, "errors": [...]}}`.
- `SYNO.API.Info` (`query.cgi` or `entry.cgi`, version 1, method `query`, `query=all` or a comma list)
  returns, per API: `path`, `minVersion`, `maxVersion` and optionally `requestFormat`.
  **`requestFormat: "JSON"` means every other parameter value must be JSON-encoded.**
- `SYNO.API.Auth`: versions 3–7, **6 recommended**. Login parameters: `account`, `passwd`,
  `session` (optional app session name), `format` (`cookie` default, or `sid` → pass `_sid=<sid>` on
  every request), `otp_code`, `enable_syno_token` (v6+), `enable_device_token` (v6+),
  `device_name` (v6+), `device_id` (v6+).
- Login response: `sid`, `did` (device id, v6+), `is_portal_port`, `synotoken` (CSRF token; when
  present it must be sent as `SynoToken=<token>` on later requests).
- Logout: `method=logout`, with `_sid` when cookies are not used.
- The guide's examples put the password in a GET query string; dsm-client must use POST form bodies.

### 1.2 Official error codes

Common (all APIs): 100 unknown · 101 missing api/method/version · 102 API does not exist ·
103 method does not exist · 104 version not supported · 105 no permission · **106 session timeout** ·
**107 session interrupted by duplicate login** · 108 upload failed · 109–111, 117, 118 network unstable /
system busy · 114 missing parameter · 115 upload not allowed · 116 demo site · **119 invalid session** ·
120–149 reserved · **150 request source IP does not match the login IP**.

Auth (`SYNO.API.Auth`): 400 bad account or password · 401 disabled account · 402 permission denied ·
**403 OTP required** · **404 OTP rejected** · **406 OTP enforced (2FA must be set up)** · 407 blocked IP ·
408 expired password cannot change · 409 expired password · 410 password must be changed.
Community libraries also report 405 (app portal incorrect) and 411 (account locked).

## 2. Open-source projects

All MIT-licensed. Used as references for behaviour, never copied.

| Project | Language | State | Most useful for |
|---|---|---|---|
| [N4S4/synology-api](https://github.com/N4S4/synology-api) | Python | Active (Nov 2026) | Auth edge cases: OTP, device token, `SYNO.API.Encryption`, DSM 7 Noise handshake, **QuickConnect relay** |
| [hacf-fr/synologydsm-api](https://github.com/hacf-fr/synologydsm-api) | Python | Maintained (Home Assistant) | Robust session handling, `did` vs `device_id`, error code tables, 119 retry |
| [mikespub/synology](https://github.com/mikespub/synology) | PHP | Active (Nov 2026) | **API inventory dumped from real NAS** (`docs/*.json`: path, versions, methods per version, `requestFormat`), all packages including Audio Station |
| [geloczi/synologydotnet-audiostation](https://github.com/geloczi/synologydotnet-audiostation) + [-core](https://github.com/geloczi/synologydotnet-core) | C# | Archived (2026), last change 2021–2023 | **Audio Station parameters** reverse-engineered from the web UI: sort keys, `additional`, transcoding, playlists, tag editor, reindex |
| [caleb9/syno_api](https://github.com/caleb9/syno_api) | Rust | Maintained (Oct 2025) | DTOs and error enums (Auth, Photos). Not a client |
| [syno-download-station](https://lib.rs/crates/syno-download-station), [nology-api](https://lib.rs/crates/nology-api) | Rust | Young / stale | Narrow (Download Station, Photos) |
| [PimCoumans QuickConnect gist](https://gist.github.com/PimCoumans/1f605b96e6598837c842e08408fb0028) | Swift | Snippet | Minimal `get_server_info` usage |
| [jimrobs/syno](https://github.com/jimrobs/syno), [h3hol/syno](https://github.com/h3hol/syno) | JS | Old | Older Audio Station method list |

Findings: **no Rust crate offers a full DSM client**, and **no open-source mobile (Kotlin/Swift)
Audio Station client** was found other than Sillon. Closed-source alternatives exist
(Synofi, Cartridge, Synology's own DS audio).

## 3. Findings that affect the design

### 3.1 Authentication (`dsm-core`)

1. **Device token field differs by Auth version**: `did` (v6) and `device_id` (v7). Read both.
   One library notes the token is returned only once per `device_name`. **To verify.**
2. **SynoToken**: requested with `enable_syno_token=yes`. With `format=sid` and `_sid`, the
   Audio Station calls work without it (Sillon's experience). Plan: do not request it; add it only if a
   fixture shows it is needed.
3. **DSM 7 Noise handshake** (Auth v7): N4S4 calls `SYNO.API.Auth.UIConfig` to get an `_SSID`
   cookie (server static key), sends an `ik_message` (`Noise_IK_25519_ChaChaPoly_BLAKE2b`) with
   login, then signs each request with an `X-SYNO-HASH` header. Seen with `session=webui` and
   `format=cookie`. Sillon logs in with Auth v7, `format=sid`, `session=AudioStation` without it.
   **To verify** on DSM 7.2+: is it optional for API clients? Plan: log in with version 6 by default
   (officially recommended), keep v7/Noise out unless proved necessary.
4. **`SYNO.API.Encryption`** (RSA + AES of login params) only matters over plain HTTP. dsm-client is
   HTTPS-only: out of scope.
5. **Error 150** (IP mismatch with login IP): a phone moving from Wi-Fi (LAN endpoint) to mobile
   data (DDNS / relay) may invalidate the `sid` if the NAS enforces IP binding. Treat 150 like a session
   error (re-login once). **To verify** whether it is an opt-in DSM setting.
6. Session errors that trigger one transparent re-login: 106, 107, 119 (and probably 150).
   On re-login, 403/404/406 surface as `OtpRequired`, never loop.
7. **`requestFormat: "JSON"`** APIs (on `entry.cgi`) need JSON-encoded parameter values.
   The request builder must read this flag from discovery.

### 3.2 QuickConnect (`dsm-quickconnect`)

Undocumented. Two flows are visible in the community code (all **to verify** with captures):

1. `POST https://global.quickconnect.to/Serv.php`, JSON array of requests
   `{version: 1, command: "get_server_info", serverID: <id>, id: <service>, stop_when_error,
   stop_when_success, is_gofile: false, path: ""}` where the service id is `dsm_portal_https`,
   `dsm_portal` or `mainapp_https`. Response items carry `errno` (0 = OK), `server` (LAN interfaces,
   external IP, DDNS, FQDN), `service` (port, ext_port, `pingpong`, `pingpong_desc`), `smartdns`
   (host, external, lan) and `env.control_host`. The directory may answer with a `sites` list
   (regional servers) instead.
2. Relay: `POST https://<control_host>/Serv.php` with `command: "request_tunnel"` →
   `env.relay_region` and `server.pingpong_path`. Relay base URL:
   `https://<id>.<relay_region>.quickconnect.to`. Requests through the relay need `Origin`/`Referer`
   set to that URL and a first GET on `pingpong_path` to prime relay cookies.

Plan: build candidates (smartdns LAN/host/external, DDNS/FQDN, external IP, then relay last), probe
them in parallel with an unauthenticated `SYNO.API.Info` query, return them ordered. The relay is
slow (bandwidth-limited): report which kind of endpoint was chosen so apps can warn or lower quality.

### 3.3 Audio Station (`dsm-audiostation`)

API inventory from a real NAS (mikespub dump), all on `AudioStation/<name>.cgi` unless noted:

| API | Versions | Methods (max version) |
|---|---|---|
| `Info` | 1–6 | getinfo |
| `Album` | 1–3 | list |
| `Artist` | 1–4 | list |
| `Composer` | 1–2 | list |
| `Genre` | 1–3 | list, list_default_genre (v3) |
| `Folder` | 1–3 | list, getinfo |
| `Song` | 1–3 | list, search, getinfo, setrating (v2+), setsharing, getsharing |
| `Search` | 1 | list |
| `Playlist` | 1–3 | list, getinfo, create, delete, rename, copytolibrary, updatesongs, createsmart, updatesmart, editsharing, saveplaying, savesearch, removemissing |
| `Stream` | 1–2 | stream, transcode |
| `Cover` | 1–3 | getsongcover, getfoldercover, getcover |
| `Lyrics` / `LyricsSearch` | 1–2 | getlyrics, setlyrics / searchlyrics |
| `Radio` | 1–2 | list, add, search, updateradios |
| `Download` | 1 | download |
| `Proxy` | 1–2 | getstreamid, stream, getsonginfo, deletesonginfo |
| `RemotePlayer` / `RemotePlayerStatus` | 1–3 / 1–2 | list, getinfo, getstatus, getplaylist, updateplaylist, control, setmultiple… |
| `WebPlayer` | 1 | getplaylist, updateplaylist |
| `MediaServer` | 1 | list |
| `Pin`, `Tag`, `Browse.Playlist`, `VoiceAssistant.*` | 1 | on `entry.cgi`, **`requestFormat: JSON`** |

Parameters seen in community clients (**to verify** by capture):

- Paging: `offset`, `limit` (`-1` = all), `library` (`personal`, `shared`, `all`), response `total`.
- `additional`: `song_tag`, `song_audio`, `song_rating`, `avg_rating`; playlists:
  `songs`, `songs_total`, `songs_song_tag`, `songs_song_audio`.
- Sort: `sort_by` (`title`, `album`, `album_artist`, `year`, `track`, `song_rating`, **`random`**;
  albums: `name`, `album_artist`, `year`, `time`), `sort_direction`.
  A server-side `random` sort would make random sampling a cheap primitive.
- Filters: `album`, `album_artist`, `artist`, `genre`, `composer`, `filter`/`keyword`, `title`.
- Covers: `getcover` with `album_name` + `album_artist_name`, `getsongcover` with `id`.
- Stream: `method=stream` (original) or `transcode` with `format=mp3|wav`, `bitrate` (bit/s),
  optional `position` (seconds, seek on the server). One client appends a fake path suffix
  (`stream.cgi/0.mp3`) so that players detect the format from the URL; another passes `ext=.mp3`.
  `Info.getinfo` lists the transcode formats the NAS supports.
- Playlist append without knowing the size: `updatesongs` with `offset=-1`, `limit=0`. One extra
  round-trip saved compared to reading `songs_total` first.
- Library reindex and tag editing exist (`action=do_reindex` / `load_reindex`, tag editor
  `load` / `apply`). Out of scope for now.

## 4. Verification backlog (for `tools/capture` and live tests)

1. Auth v6 vs v7 with `format=sid`: response fields (`did`, `device_id`), Noise required or not.
2. OTP flows: 403 → OTP → device token reuse; behaviour of re-login after `sid` expiry with a device token.
3. Error 150 when switching endpoints (LAN → DDNS → relay) with the same `sid`.
4. QuickConnect `get_server_info` and `request_tunnel` responses (anonymized: IDs, IPs, hosts).
5. Relay: cookies and headers needed for API calls and for stream URLs played by a native player.
6. `Song.list` with `sort_by=random`; playlist append with `offset=-1`.
7. `Stream` URL variants (`ext` vs path suffix) with ExoPlayer and AVPlayer.
8. `requestFormat: JSON` encoding on an `entry.cgi` Audio Station API (e.g. `Pin.list`).
