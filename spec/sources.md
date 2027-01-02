# DSM Web API — sources and findings

Research notes, 2026-11-25 to 2026-11-30 (two research passes merged here). Lists where knowledge about the DSM Web API comes from, how much
each source can be trusted, and what it changes for dsm-client. Nothing here is copied code: projects
are cited as references only.

Every fact carries a status. When evidence arrives, update the status instead of rewriting the text:

- *documented*: stated in official Synology documentation (which can still be outdated).
- *reported*: seen in community code, captured responses published by a project, or a project's claim
  that it was checked on a NAS; source given.
- *hypothesis*: our inference or plan, not yet observed.
- *verified*: confirmed by a committed fixture or a live test (name it).

*Verified* facts so far come from the first capture, listed in §0, and from one live test
(§3.4, account permissions). Open questions and the verification backlog live in `docs/plan.md`.

## 0. Verified on a real NAS

Fixtures: `fixtures/dsm-7.4.1-90080-Update-2/` (DS220+, DSM 7.4.1-90080 Update 2, Audio Station
7.2.1-6006, 2FA on, public certificate reached by LAN IP), captured 2026-11-30 with `tools/capture`.
Each fact names its fixture. One NAS, one DSM version: other versions may differ.

Discovery and login:
- `SYNO.API.Info` answers on `query.cgi` and on `entry.cgi`, unauthenticated; 987 APIs, Auth 1–7,
  `SYNO.API.Auth.UIConfig` present. (`info_query_all`, `info_query_entry`)
- Login by **POST form** works, with `session=AudioStation&format=sid`. (`auth_v6_login*`)
- OTP required: HTTP 200, error 403, `errors` is an **object** `{token: <JWT>, types: [{type: "otp"}]}`.
  The JWT embeds the account name. (`auth_v6_login`)
- With `otp_code` and `enable_device_token=yes`, v6 returns `sid`, `did`, `is_portal_port`.
  (`auth_v6_login_otp`)
- The device token skips OTP on later logins, in v6 (`did` sent as `device_id`) and in v7.
  (`auth_v6_login_device_token`, `auth_v7_login`)
- **v7 login with `format=sid` succeeds without the Noise handshake**: it returns `account`,
  `device_id`, `synotoken` (not requested), `sid` and an empty `ik_message`. (`auth_v7_login`)
  Not proven: that API calls work with a v7 `sid` without Noise or without the `synotoken`
  (the capture logged out right away).
- Logout answers success and expires the `id` cookie. (`auth_v*_logout*`)
- Live test on the phone, 2026-12-30: a session closed by a raw `logout` answers 105 to `Song.list` and to
  `Info.getinfo`; with a live session `Info.getinfo` works. It can tell a closed session from a refusal.
- **A `sid` used after logout answers HTTP 200, `text/plain`, error 105**, not 106 or 119, for an
  API call and for `stream.cgi`. (`expired_album_list`, `expired_stream`) Not captured: a `sid`
  expired by timeout; it may still answer 106 or 119.
- `cover.cgi` gives that same answer, for `getsongcover`, `getfoldercover` and `getcover`, to an invented `sid` and to one used
  after logout. Seen on the author's NAS, 2026-12-31, no fixture.

Audio Station:
- JSON responses come with `Content-Type: text/plain`. (`as_song_list_random`, `expired_*`)
- `Info.getinfo` returns `transcode_capability: ["wav","mp3"]`, privileges, and also the `sid` and
  the NAS serial number. (`as_info`)
- `Album.list`, `Song.list` (with `additional=song_tag,song_audio,song_rating`), `Playlist.list`:
  `{offset, total, albums|songs|playlists}`. Song ids `music_<n>`; playlist ids
  `playlist_shared_normal/<n>`, `playlist_personal_normal/__SYNO_AUDIO_SHARED_SONGS__`.
  (`as_album_list`, `as_song_list`, `as_playlist_list`)
- `sort_by=random` works but `total` then equals `limit`, not the library size.
  (`as_song_list_random`)
- `Pin.list` on `entry.cgi` answers `application/json`. (`as_pin_list`) Its parameters were integers,
  whose JSON encoding equals the plain one: JSON encoding of strings is not proven.
- Stream with `Range: bytes=0-65535`: 206, `audio/mpeg`, `Accept-Ranges: bytes`, `Content-Range`
  with the file size, with or without the `/0.mp3` path suffix. (`as_stream`, `as_stream_path_suffix`)
- Transcode to mp3: 206 **without** the `/0.mp3` suffix, no `Accept-Ranges`, `Content-Range` on an
  estimated size. (`as_stream_transcode_mp3`)
- `Cover.getsongcover`: 200 `image/jpeg`. (`as_cover_song`)
- `Folder.list` with `id=dir_<n>`, or without `id` for the root: `{folder_total, id, items, offset, total}`, folders
  first, then songs, `total` counting both. An item is a folder (`dir_<n>`, `type` `folder`, `title`, `path`) or a song
  (`music_<n>`, `type` `file`, with the `additional` of `Song.list`). Past the end: an empty list. The root is a folder
  with an id of its own, which holds what is in `/music`. (`as_folder_root`, `as_folder_plain`, `as_folder_various`,
  `as_folder_mixed*`, `as_folder_page_2`, `as_folder_past_end`)
- An unknown folder id: HTTP 200, error 401. (`as_folder_unknown_id`)
- `sort_by=title` seems to leave punctuation out: folders whose name begins with `()` come among the letters, in Audio Station's own
  screens too (seen by the author, 2027-01-01). Not in a fixture: their names are replaced.
- Some songs have as `title` the name of their file without its extension; probably those without a title tag.
  (`as_folder_various`)
- `Song.list` without a filter gives every song with its path: 7642 songs in pages of 1000, 0.8 s and 0.5 MB each, all
  ids distinct. Songs listed by folder and by path agree in the three folders compared. (`folders_profile`)
- `Cover.getfoldercover` answers HTTP 404 with an HTML page for a folder without a cover (`as_cover_folder`), and
  `getsongcover` does the same for a song.

Seen on the author's NAS, 2026-12-31, calls made by hand, no fixture:
- Audio Station uses the image files of a folder, chosen by name: `cover.jpg` and `Folder.jpg` are, `<album>--Front.jpg` is
  not, and is once renamed to `cover.jpg`, at once. The other names it knows were not looked for.
- `getfoldercover` with `id=dir_<n>` alone gives that image. `library`, `view` and `output_default` changed nothing for
  the one folder tried. For three folders with an image file, their first and last songs have the same cover, byte for byte.
- 230 folders with songs, the folder's cover beside its first song's: 167 have neither, 26 the same, 36 two different ones,
  1 the folder's only. Never a song's without a folder's.
- *Hypothesis*, from about twelve folders: `getsongcover` prefers the image inside the song's file, then the folder's;
  `getfoldercover` the folder's file, then the image inside one of its songs. So a folder without an image file may answer
  with the cover of a single song.
- Of 139 images, none wider than 480 px, and one of 77 KB came as 51 KB: probably made smaller by DSM. Up to 169 KB for a
  folder, 828 KB for a song. `Last-Modified` is sometimes the time of the call: no proof of a change.
- `getcover` by album answered 404 for about 45 albums, some with songs that have a cover: the call may have been wrong. By
  artist it answers for few. `output_default=true` gives a PNG of 7101 bytes, probably a stand-in.
- `Artist.list` v4 gives names only, no id, and one of them is empty.
- `Playlist.getinfo` with `additional=songs,songs_total,songs_song_tag` gives songs with their id and path.
- `Search.list` with `keyword` gives songs, albums and artists, each with a total.
- **`Info.getinfo` answers with the `sid` and the serial number of the NAS**: never log it, never commit it as it is.

QuickConnect:
- `get_server_info` with two services answers a list: `dsm_portal_https` errno 0,
  `dsm_portal` errno 4 / suberrno 3 ("service not found"). `smartdns` names encode IPs and an
  identifier. (`qc_get_server_info_0`)
- `request_tunnel` on `env.control_host` answers errno 0 with relay information. (`qc_request_tunnel`)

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
The File Station guide is older in style (`query.cgi`, `auth.cgi`, Auth v1–3, "OTP not supported
yet") but documents request encoding: every parameter escapes `,` as `\,` and `\` as `\\`, except
`passwd`. The 2023 login guide dropped that paragraph; whether DSM 7 still applies it is unknown.
The older guide also states a default `sid` lifetime of 7 days.

### 1.1 What the official login guide states

Status of this section: *documented*.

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
  POST for Auth is not documented. Clients split: CSI, g-amp, go-synology use GET; py-synologydsm-api,
  Sillon, Primuse, N4S4 use POST (*reported*).
- `SYNO.API.Info` path: the 2023 guide says `entry.cgi`, the older one `query.cgi`. Every client doing
  live discovery uses `query.cgi`, unauthenticated, and it works on DSM 7 (*reported*).

### 1.2 Official error codes

Status: *documented*, except 405 and 411 (*reported*).

Common (all APIs): 100 unknown · 101 missing api/method/version · 102 API does not exist ·
103 method does not exist · 104 version not supported · 105 no permission · **106 session timeout** ·
**107 session interrupted by duplicate login** · 108 upload failed · 109–111, 117, 118 network unstable /
system busy · 114 missing parameter · 115 upload not allowed · 116 demo site · **119 invalid session** ·
120–149 reserved · **150 request source IP does not match the login IP**.

Auth (`SYNO.API.Auth`): 400 bad account or password · 401 disabled account · 402 permission denied ·
**403 OTP required** · **404 OTP rejected** · **406 OTP enforced (2FA must be set up)** · 407 blocked IP ·
408 expired password cannot change · 409 expired password · 410 password must be changed.
Community libraries also report 405 (app portal incorrect), 411 (account locked), 160 (insufficient
application privilege) and 112/113 (compound-request errors, go-synology). py-synologydsm-api reads
407 as "max tries", contradicting the official "blocked IP".

- A login may also get the common codes of an unknown error or a busy system, 100, 109 to 111, 117 and 118 (*hypothesis*): they say nothing
  of the password, so it is kept. Every other code is a refusal.
- **Codes are per API namespace**: 400–418 mean other things for File Station. Errors must carry the
  API name with the code; per-package tables apply only to their package (*reported*).
- The envelope's `errors` is optional and may be an array or an **object**: DSM 7 answers a login
  needing OTP with `{"error":{"code":403,"errors":{"token":"…","types":[{"type":"otp"}]}}}`
  (*reported*: go-synology, StreamMusic captures). go-synology then sends that token as `passwd` with
  the OTP; everyone else resends the real password. Decoders must tolerate array, object or absent.
- Some APIs answer JSON with `Content-Type: text/plain` (*reported*).

## 2. Open-source projects

Used as references for behaviour, never copied. AGPL or unlicensed projects are read only: no code,
not even adapted. "Revisions read" pins the commits the notes refer to (shallow clones).

### Clients and libraries

| Project | Lang | Licence | Most useful for |
|---|---|---|---|
| [mib1185/py-synologydsm-api](https://github.com/mib1185/py-synologydsm-api) | Python | MIT | Cleanest discovery, login, OTP and device token; **anonymized fixtures per DSM 5/6/7** (`tests/api_data/`); log redaction of sensitive params. Used by Home Assistant |
| [home-assistant/core `synology_dsm`](https://github.com/home-assistant/core/tree/dev/homeassistant/components/synology_dsm) | Python | Apache-2.0 | OTP UI flow, device token persistence, **single-flight re-login** (shared future) |
| [hacf-fr/synologydsm-api](https://github.com/hacf-fr/synologydsm-api) | Python | MIT | Older line of the above: session handling, `did` vs `device_id`, error tables |
| [N4S4/synology-api](https://github.com/N4S4/synology-api) | Python | MIT | Widest API coverage; Noise / `SYNO.API.Encryption` login; **QuickConnect relay**. Weak evidence for Audio Station |
| [fillinthe/g-amp](https://github.com/fillinthe/g-amp) (`crates/gamp-core/src/sources/synology.rs`) | Rust | MIT | Compact Rust Audio Station client on reqwest: `query.cgi` discovery, version clamping, re-login once on 106/107/119, stream URLs |
| [artemy/syno-download-station](https://github.com/artemy/syno-download-station) | Rust | MIT | reqwest + `wiremock` tests with small JSON fixtures, including 119 and 400 |
| [SynologyOpenSource/synology-csi](https://github.com/SynologyOpenSource/synology-csi) | Go | Apache-2.0 | Synology's own client. TLS model: insecure / custom CA / server-name override, with self-signed test certificates |
| [synology-community/go-synology](https://github.com/synology-community/go-synology) | Go | none | Documents the 403 OTP body with `errors` as an object |
| [supermarsx/synology-drive-sync](https://github.com/supermarsx/synology-drive-sync) | Rust | MIT | Best single-flight re-login design (records the `sid` each request used). Looks largely machine-generated: claims unverified |
| [steventong/SynologySwiftKit](https://github.com/steventong/SynologySwiftKit) | Swift | MIT | Near-complete Audio Station wrapper (Stream, Cover, Album…, RemotePlayer, TagEditor) |
| [gnehs/PokaPlayer](https://github.com/gnehs/PokaPlayer) (`dataModule/dsm.js`) | JS | MIT | DSM 7 login with DSM 6 fallback; transcode and cover calls |
| [labyte/AvMusic](https://github.com/labyte/AvMusic) (`ApiDocuments/`) | C# | MIT | ~25 **captured DSM 7.2 responses** (1000 songs, 245 albums). Response shapes |
| [geloczi/synologydotnet-audiostation](https://github.com/geloczi/synologydotnet-audiostation) + [-core](https://github.com/geloczi/synologydotnet-core) | C# | MIT, archived | Audio Station parameters from the web UI: sort keys, `additional`, transcoding, playlists, tag editor, reindex |
| [mikespub/synology](https://github.com/mikespub/synology) | PHP | MIT | **API inventory dumped from a real NAS** (`docs/*.json`: path, versions, methods, `requestFormat`) |
| [zzarbi/synology](https://github.com/zzarbi/synology) (`src/Synology/AudioStation/api.json`) | PHP | MIT-style | DSM 5/6-era method list per Audio Station API |
| [ClawBow/n8n-nodes-synology-suite](https://github.com/ClawBow/n8n-nodes-synology-suite) | TS | none | Live DSM 7 Info dump (27 Audio Station APIs), read-only method matrix |
| [gitbobobo/StreamMusic](https://github.com/gitbobobo/StreamMusic) (`docs/notes/services/audiostation.md`) | docs | none | Best prose write-up (Chinese): DSM 7 Info dump, quirks. Read only |
| [chenqi92/primuse](https://github.com/chenqi92/primuse) | Swift (iOS) | **AGPL-3.0** | Active iOS player: renewal codes, pagination-drift checks, virtual tracks, cover sniffing. Read only |
| [infojunkie/happy-trails](https://github.com/infojunkie/happy-trails) (`docs/native-playback.md`) | TS | **AGPL-3.0** | Stream auth and HTTP Range behaviour tested on a NAS. Read only |
| [Inobody92/sillon](https://github.com/Inobody92/sillon) | Kotlin | MIT | Android client: `session=AudioStation`, OTP + device token, SHA-256 leaf pinning with first-use prompt, `FakeDsm.kt` mock. Behaviour only: dsm-client copies nothing from it |
| [caleb9/syno_api](https://github.com/caleb9/syno_api) | Rust | MIT | DTOs and error enums only, no HTTP |
| [PimCoumans QuickConnect gist](https://gist.github.com/PimCoumans/1f605b96e6598837c842e08408fb0028) | Swift | snippet | Minimal `get_server_info` usage |

Lower relevance: [kwent/syno](https://github.com/kwent/syno) (TS, static per-DSM API tables, no
expiry replay), [alexiscn/SynologyKit](https://github.com/alexiscn/SynologyKit) (Swift, stale,
disables TLS checks), [simka25-tech/SonoraPlayer](https://github.com/simka25-tech/SonoraPlayer)
(Kotlin Audio Station client, not read), [gauthierj/dsm-webapi-client](https://github.com/gauthierj/dsm-webapi-client)
(Java, dead), [jimrobs/syno](https://github.com/jimrobs/syno) and [h3hol/syno](https://github.com/h3hol/syno)
(JS, old method lists), [syno-download-station](https://lib.rs/crates/syno-download-station) and
[nology-api](https://lib.rs/crates/nology-api) crates (narrow).
**Do not use** SendyYao/DSPlayer: it appears derived from Synology's official app.

Findings: no Rust crate offers a full DSM client; the only open-source mobile Audio Station clients
found are Sillon (Android) and Primuse (iOS, AGPL). No project ships recorded traffic from a real NAS
except captured JSON (AvMusic, py-synologydsm-api fixtures).

### Testing approaches seen

- py-synologydsm-api: hand-written anonymized dict fixtures per DSM major, including OTP errors and
  v7 login with `device_id` + `synotoken`.
- artemy: small JSON files served by `wiremock`.
- Sillon: a `FakeDsm` mock server with configurable password, OTP and "expire the session N times".
- synology-csi: a TLS test server with generated self-signed certificates.

### Gaps in this research

- GitHub issue search hit a rate limit once: issue coverage is partial.
- Synology's Terms & Conditions were not read.
- "Secure SignIn" / passkey / approve-sign-in claims come from search snippets only.
- Home Assistant files were read from `dev`, not pinned.

### Revisions read (2026-11-25)

py-synologydsm-api `9aca699eec` · sillon `e7b800abdb` · g-amp `bcd3801b59` · synology-csi
`02af05d973` · syno-download-station `b4db478128` · synology-drive-sync `94ba985265` · go-synology
`6f382de645` · N4S4 `6818f261d5` · kwent/syno `075af638af` · syno_api `35b3c754d7` · SynologyKit
`ef736fe5de` · primuse `1cbf0900c7` · happy-trails `7dedae6e89` · AvMusic `9dd7530123` ·
SynologySwiftKit `5cc641b722` · PokaPlayer `b1a4434454` · zzarbi/synology `d80c287ae4` · StreamMusic
`c815ca481d` · ClawBow `b86eddf671`.

## 3. Findings that affect the design

### 3.1 Authentication (`dsm-core`)

Status: *reported* (N4S4, hacf-fr, Sillon's behaviour) unless marked *hypothesis*.

1. **Device token field differs by Auth version**: `did` (v6) and `device_id` (v7). Read both.
   One library notes the token is returned only once per `device_name` (*reported*, unconfirmed).
2. **SynoToken**: requested with `enable_syno_token=yes`. With `format=sid` and `_sid`, the
   Audio Station calls work without it (Sillon's experience). Plan: do not request it; add it only if a
   fixture shows it is needed.
3. **DSM 7 Noise handshake** (Auth v7): N4S4 calls `SYNO.API.Auth.UIConfig` to get an `_SSID`
   cookie (server static key), sends an `ik_message` (`Noise_IK_25519_ChaChaPoly_BLAKE2b`) with
   login, then signs each request with an `X-SYNO-HASH` header. Seen with `session=webui` and
   `format=cookie`. Sillon logs in with Auth v7, `format=sid`, `session=AudioStation` without it.
   Open question on DSM 7.2+: is it optional for API clients? Plan: log in with version 6 by default
   (officially recommended), keep v7/Noise out unless proved necessary.
4. **`SYNO.API.Encryption`** (RSA + AES of login params) only matters over plain HTTP. Out of scope:
   dsm-client is HTTPS-only.
5. **Error 150** (IP mismatch with login IP): a phone moving from Wi-Fi (LAN endpoint) to mobile
   data (DDNS / relay) may invalidate the `sid` if the NAS enforces IP binding. Treat 150 like a session
   error (re-login once). Open question: is it an opt-in DSM setting?
6. Session errors that trigger one transparent re-login: 106, 107, 119 (and probably 150).
   On re-login, 403/404/406 surface as `OtpRequired`, never loop. Who treats what as expiry
   (*reported*): 106 and 119 almost everyone; 107 g-amp, Sillon, Primuse; 150 Primuse only;
   **105** (no permission) CSI always, Primuse once, Home Assistant never.
   No renewal API exists: renewal is a new login, with the device token to skip OTP.
   Login itself must never enter the re-login path (py-synologydsm-api).
7. **`requestFormat: "JSON"`** APIs (on `entry.cgi`) need JSON-encoded parameter values.
   The request builder must read this flag from discovery.
8. **Single-flight re-login** (*reported*): Home Assistant shares one login future; supermarsx records
   the `sid` each request used and re-logs in only if the current `sid` is still that one, otherwise
   it just replays with the new one.
9. **OTP**: a TOTP code is single-use, never retry a login with the same code (N4S4 #188). The device
   token may be issued only once per `device_name`, and DSM 6 returns `did` only on the first login
   (*reported*, unconfirmed): persist it as soon as it appears. Approve-sign-in push and passkeys are
   handled by no client; surface them as an unsupported auth method if ever detected.
10. **Session scope**: Sillon reports that an `AudioStation` session was refused by File Station
    upload (*reported*). Design for one session per package.
11. **Session transport**: `_sid` works for Audio Station including stream and cover URLs; the `id`
    cookie also works (CSI uses only that). `SynoToken` (param or `X-SYNO-TOKEN` header) matters only
    with "Improve protection against CSRF" enabled and `enable_syno_token=yes`; happy-trails reports
    WebPlayer `updateplaylist` needs the header (*reported*). One unverified claim says some DSMs
    reject `_sid` and require cookie + header.
12. **`_sid` in a URL is a bearer credential.** Redact it in logs, together with `passwd`,
    `otp_code`, `device_id` and `SynoToken` (py-synologydsm-api does). Sillon v1.7.0 leaked its
    `_sid` to every app on the phone through cover URLs published to the media session: URLs that
    leave the app must not carry the session (see the media URL contract in `docs/plan.md`).

### 3.2 TLS

Official documentation is silent. Approaches seen (*reported*):

| Approach | Who | Note |
|---|---|---|
| Disable verification | N4S4 (default), Home Assistant (default), kwent, SynologyKit, artemy | Not acceptable as a default |
| Custom CA added to roots, server-name override | synology-csi | Covers a LAN IP with a certificate issued for another name |
| SHA-256 pin of the leaf, first-use prompt, no hostname/expiry check | Sillon | Same idea as our `TrustPrompt` + fingerprint |
| Distinct TLS error type | py-synologydsm-api (open issues) | Maps to `DsmError::Tls { fingerprint }` |

No surveyed Rust project pins certificates; with rustls this is a custom `ServerCertVerifier`.

### 3.3 QuickConnect (`dsm-quickconnect`)

Undocumented. Two flows are visible in the community code. Status: *reported* (N4S4, PimCoumans gist).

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

*Verified* (live test on the phone, 2026-12-30): `https://<id>.quickconnect.to` is not a DSM endpoint.
`/webapi/query.cgi` there answers HTTP 2xx with a body that is not JSON (content not captured), so
an ID must be resolved first; it cannot be used as a base URL.

*Verified* (probes on the phone, 2026-12-30, one NAS, home Wi-Fi and mobile data). Every address below answers
`SYNO.API.Info` over HTTPS with a certificate accepted as is, by dsm-client and by Android's own HTTP client, without
any cookie or header. Times are those of dsm-client, one address at a time: new connection and list of all APIs.

| Address | Name | Certificate | Wi-Fi | Mobile data |
|---|---|---|---|---|
| LAN | `<LAN IP with dashes>.<id>.direct.quickconnect.to`, which resolves to the LAN IP | the NAS's, `*.<id>.direct.quickconnect.to` | 0.2 s | no answer, 10 s timeout |
| External | `syn4-<26 chars>-<IP with dashes>.<id>.direct.quickconnect.to` | the same | 0.2 s | 0.8 s |
| DDNS | the user's `synology.me` name | another one of the NAS, for that name | 0.2 to 0.3 s | 0.9 s |
| Relay, own port | `synr-<region>.<id>.direct.quickconnect.to:<relay_port>` | the same as the LAN, **same key** | 1.1 s | 1.3 s |
| Relay, web portal | `<id>.<region>.quickconnect.to:443` | **Synology's**, `*.<region>.quickconnect.to` | 0.8 s | 1.2 s |

- **On the relay's own port, encryption ends at the NAS**: the key is the one seen on the LAN. **On the web portal's
  address it ends at Synology**, which can read what goes through, passwords and `sid` included.
- The LAN has HTTPS with a name that can be checked, usable by any player.
- The public DNS answers the LAN IP even from mobile data: a private address in DNS does not mean that the phone is at
  home.
- From home, the external and DDNS addresses work too, as fast as the LAN (the author's router sends them back to the
  NAS; others may not).
- The port of the relay changes: 16448 in the capture, 19724 here.
- This contradicts the *reported* need for cookies, `Origin` and `Referer`. Through the relay's own port (log of the
  test app, same day, home Wi-Fi): login without OTP, `Album.list`, `Song.list`, and MP3s played by ExoPlayer, seeking
  included. Not tested: a song from start to end, and a file heavier than an MP3.
- **A `sid` opened on the LAN still works from mobile data, and through the relay**: no error 150 in either case, on this
  NAS. The *reported* tie to the client's IP may depend on a setting of DSM.
- An unknown ID answers `errno` 4, `suberrno` 1, "Alias not found" (asked with a made-up ID, 2026-12-30). A known one
  without the service asked for answers `suberrno` 3.
- `query.cgi` accepts a short list, also of several names separated by commas: `query=SYNO.API.Auth` answers 92 bytes instead of 112 kB. With Android's client,
  that saves about 0.03 s at home, 0.3 to 0.4 s on mobile data, 0.1 to 0.5 s through the relay.
- `smartdns.host` is empty and there is no IPv6 name here, unlike the capture, however the question is asked. Not
  explained, and not needed.
- An app sent to the background lost its network at once (`Software caused connection abort`, then no DNS).
- After a restart of the NAS or an update of a package, `query.cgi` may answer before the APIs of the packages are listed (*hypothesis*): a list
  that lacks an API is asked for again.

### 3.4 Audio Station (`dsm-audiostation`)

API inventory from a real NAS (mikespub dump, *reported*), all on `AudioStation/<name>.cgi` unless noted:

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

Parameters seen in community clients (*reported*: geloczi, jimrobs, Sillon's behaviour):

- Paging: `offset`, `limit` (`-1` = all), `library` (`personal`, `shared`, `all`), response `total`.
- `additional`: `song_tag`, `song_audio`, `song_rating`, `avg_rating`; playlists:
  `songs`, `songs_total`, `songs_song_tag`, `songs_song_audio`.
- `Folder.list`: see §0. `Cover.getfoldercover` takes `id=dir_<n>` (*reported*).
- Sort: `sort_by` (`title`, `album`, `album_artist`, `year`, `track`, `song_rating`, **`random`**;
  albums: `name`, `album_artist`, `year`, `time`), `sort_direction`.
  A server-side `random` sort would make random sampling a cheap primitive.
- Spaces in parameters: send `%20`, not `+` (*reported*: py-synologydsm-api had to switch; Sillon sends
  `%20`). Live tests on 2026-12-30: `Song.list` filtered by `album` and `album_artist` found no song
  with `+` and `sort_by=track`, and works with `%20` and no sort. Not isolated: which of the two mattered.
- *Verified* (live test on the phone, 2026-12-30): `Song.list` with `album` + `album_artist` returns
  the songs of an album, and `Stream` with `method=stream` and `_sid` in the URL plays in ExoPlayer.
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

Versions used in practice (*reported*): Song 3, Album 3, Folder 2–3, Playlist 3, Search 1, Stream 2,
Cover 3, Info 6. DSM 6 vs 7: Auth moved from `auth.cgi` (v3) to `entry.cgi` (v6/v7); Info max version
is 4 on DSM 6 and 6 on DSM 7; the `entry.cgi` JSON-format APIs (Pin, Tag, Browse.Playlist) are DSM 7.

#### Access

- **A dedicated account with only the Audio Station application permission** (DSM, File Station and
  every other application denied) and read-only access to the music folder is enough for browsing,
  playback, likes, playlists and offline downloads. *Verified*: live test through Sillon on the
  author's NAS, 2026-11-26. Not yet checked with dsm-client.
- Errors as clients present them (*reported*): 402 (Primuse) or 105 (g-amp) when the account lacks
  Audio Station permission; 102, or no `SYNO.AudioStation.*` in Info, when the package is missing.

#### Listing and pagination

- Response shape: `{ offset, total, songs|albums|artists|genres|playlists|items }`; playlist `getinfo`
  nests `songs_offset` / `songs_total` (*reported*: AvMusic captures).
- `Playlist.getinfo`: `id`, `library`, `songs_offset`, `songs_limit` (`-1` = all) and
  `additional=songs,songs_total,songs_song_tag,songs_song_audio` give `playlists[0].additional.{songs, songs_total}`, in the
  order of the playlist. `songs_total` only comes if `songs` is asked for too, and a song may come twice (*reported*: Sillon).
- A shared playlist of `Playlist.list` has a `path`, a personal one does not (*verified*, `as_playlist_list`). Files put in the
  music folder become shared playlists (*reported*: [viking-studios](https://blog.viking-studios.net/en/audio-station-import-playlists/)).
- `Folder.list` items are only of type `folder` or `file` (a song) in the fixtures: that it leaves out the playlist files is a
  *hypothesis*, the captured folders may have none.
- Other files, through `SYNO.FileStation.List` `list` and `SYNO.FileStation.Download` `download`, v2 on `entry.cgi`, parameters in
  JSON: `folder_path="/music/X"`, `pattern="*.m3u,*.pls"`, `path=["/music/X/a.m3u"]`, `mode="open"` (HTTP 404 if it fails)
  (*documented*). Both are listed by Info, and DSM answers 160 to a session of `AudioStation` (*verified*, DSM 7.4.1, from
  the phone; 160: insufficient application privilege, *reported*). The guide logs in with `session=FileStation`: not tried.
- Page sizes seen: 1000 (AvMusic) up to 20000 songs / 5000 albums (g-amp). `limit=-1` only seen for
  `Pin.list` (*reported*).
- Primuse rejects a page when `offset` or `total` drift during enumeration: a model for our resumable
  enumeration primitive (ADR-0002).
- **No change-detection field** is known; Info `version` is the package version. Options: compare
  `total` and id sets, or albums sorted by `time` (*hypothesis*).
- Some nodes return JSON as a string, numbers may arrive as strings (*reported*: StreamMusic).
  Decoders must be tolerant.

#### Artist and album artist

Sources: AvMusic captures (DSM 7.2), StreamMusic, client code (*reported* unless noted).

- Song `song_tag` carries `artist` and `album_artist` as separate raw tag strings (`"X (Feat. Y)"`,
  `"X&Y"` kept as is). Songs have no `display_artist`.
- `Album.list` entries: `name`, `album_artist`, `artist`, `display_artist`, `year`, **no id**. In every
  capture `artist` is `""` and `display_artist == album_artist`; with an empty `album_artist` all
  three are `""`: no fallback to the track artist.
- Album identity used by every client: (`name`, `album_artist`). Names alone are not unique.
- A tag of a song may be `null` (*hypothesis*, in no fixture): read as a missing one.
- `Artist.list` returns `name` only and appears to list album artists (*hypothesis*).
- No setting switches between artist and album artist; no compilation flag.
- Design rule: keep both fields separate in the models. Grouping and artist browsing go by album
  artist, track rows show the track artist; any fallback happens at display time, in the app.

#### Ids

`music_<n>` songs; `music_v_<n>` virtual tracks (CUE / single-file albums) that **cannot be streamed
raw, only transcoded**; `dir_<n>` folders; playlists are name-based
(`playlist_personal_normal/<name>`) (*reported*: captures, Primuse).

#### Streaming and covers

- Original stream: `/webapi/AudioStation/stream.cgi/0.<ext>?api=SYNO.AudioStation.Stream&version=2&method=stream&id=<id>&_sid=<sid>`;
  the `/0.<ext>` suffix is optional for `stream` (*reported*).
- Transcode: `method=transcode&format=mp3|wav`; clients say the path **must** end with `/0.<fmt>`
  (*reported*). SwiftKit adds `bitrate=128000|192000|320000` for mp3. Formats come from Info
  `transcode_capability`; AAC unknown.
- Range: 206 with `Content-Range`, `Accept-Ranges: bytes`, HEAD works, 416 out of range; content types
  `audio/x-flac`, `audio/mpeg`, `audio/wav` (*reported*: happy-trails, tested on a NAS).
  Range on transcoded streams and a seek parameter: unknown.
- `SYNO.AudioStation.Download` `method=download&id=` exists as a fallback.
- Cover v3: `getsongcover&id=music_<n>&library=…&view=large`; `getcover` with `album_name` +
  `album_artist_name` (or `artist_name`, `genre_name`, `composer_name`); `getfoldercover&id=dir_<n>`.
  `output_default=false` returns an error instead of Synology's placeholder image (*reported*,
  NAS-checked by a project).
- Cover errors come back as JSON with HTTP 200; Primuse sniffs image magic bytes. Image loaders in
  apps must cope, or the URL builder must document it.
