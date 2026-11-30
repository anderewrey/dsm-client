# Plan

Working document, rewritten freely. Only the current and next slices are detailed. Durable decisions
live in `docs/adr/`, facts about DSM in `spec/` (with their status), scope and rules in `CLAUDE.md`.

Each slice answers one question, is time-boxed, and is approved once (dependencies included).
Open questions do not block: they wait here until a slice produces the evidence to settle them.

## Current slice: 0, capture

Question: **what does the author's DSM really answer?**

- `tools/capture/capture.py`: standalone, Python stdlib only, independent of the library.
  Run by the author on their own machine; Claude never gets NAS credentials.
- Captures discovery, login (Auth v6 and v7, OTP, device token), a few Audio Station calls,
  a stream request before and after logout, and optionally QuickConnect resolution.
- Writes raw responses to `captures/` (git-ignored) and anonymized fixtures to `fixtures/`,
  plus a NAS profile. The author reviews the fixtures before committing them.

Status: script ready (`tools/capture/README.md`), smoke-tested against a mock DSM. Waiting for the
author's run on the real NAS.

First real capture, 2026-11-30 (DS220+, DSM 7.4.1-90080 Update 2, Audio Station 7.2.1-6006).
Observed, to be marked *verified* in `spec/` once its fixtures are committed:

- Info answers on both `query.cgi` and `entry.cgi`; 987 APIs. POST form login works.
- 403 for OTP has `errors` as an object (`token` JWT + `types`). v6 returns `did`; v7 returns
  `device_id`, `synotoken`, `account` and an empty `ik_message`: **v7 with `format=sid` works without
  Noise**. The device token skips OTP on later logins (v6 and v7).
- **A dead `sid` answers HTTP 200, `text/plain`, error 105 (not 106/119)**, for API calls and for
  `stream.cgi`. So 105 cannot always mean "no permission": the re-login policy must handle it.
- Stream and transcode answer 206 with `Content-Range`; transcode has no `Accept-Ranges` and an
  estimated size, and worked without the `/0.mp3` path suffix. Cover: 200 `image/jpeg`.
- `sort_by=random` returns `total` equal to `limit`, not the library size.
- QuickConnect: `get_server_info` answers per service (`dsm_portal_https` errno 0, `dsm_portal`
  errno 4 "service not found"); `request_tunnel` errno 0. `smartdns` names encode IPs and IDs.

Done when: anonymized fixtures and the NAS profile are committed, and the facts they settle are
marked *verified* in `spec/sources.md`.

## Next slice: 1, dsm-core + UniFFI spike (to be detailed after slice 0)

Question: **does a Rust core driven from Kotlin hold up?**

- Cargo workspace, CI (fmt, clippy, tests, cargo-deny).
- `dsm-core`: HTTPS with pinned fingerprint, discovery, login, `sid` renewal, `DsmError`,
  tested on the slice 0 fixtures.
- Spike: one call exposed through `dsm-ffi` and called from the Sillon fork. Measures async to
  `suspend` and cancellation, callbacks called from async code, cargo-ndk and ABIs, APK size,
  16 KB page size. Outcome: accept or reject ADR-0001.
- `examples/dsm-cli` as the fast live-test loop.

## Horizon (one line each, will change)

- QuickConnect resolution (`dsm-quickconnect`), on captured fixtures.
- Vertical slice: albums, songs, stream and cover URLs, music playing in the fork.
- Parity with what the fork uses (playlists, ratings, search, random, transcode); `SynoClient.kt` removed.
- Hardening: stable FFI surface, CHANGELOG, release process, AAR delivery to the fork.
- Swift / Python bindings if a consumer needs them; File Station only if needed.

## Open questions

Each one is settled by evidence (fixture, live test, spike), then recorded as an ADR if it is a decision.

| Question | How to settle it |
|---|---|
| Auth v6 vs v7 with `format=sid`: fields (`did` / `device_id`), is Noise required? | Slice 0 capture |
| OTP flow: 403, OTP, device token reuse on the next login | Slice 0 capture |
| Stream with an expired `sid`: HTTP 200 + JSON? | Slice 0 capture |
| Media URL contract: `_sid` in URL or cookie, TLS trust in the player, relay headers, expired URL detection (a dead `sid` gives 200 + error 105), URLs after an endpoint switch. Constraint: URLs that leave the app (media session, widgets, Android Auto) must not carry the `sid` (Sillon F1) | Vertical slice in the fork; then an ADR |
| Re-login policy for 105: dead session or missing permission? | Slice 1, with the capture fixtures |
| Catalog change detection: no field known (compare `total` + ids, albums by `time`?) | Parity slice |
| Artist vs album artist filters: what `artist=` matches on Album.list and Song.list | Capture in the parity slice |
| Parameter escaping (`,` → `\,`) still applied on DSM 7? Password with special characters | Live test in slice 1 |
| Is an `AudioStation` session refused by other packages? | Only if File Station is needed |
| Session resume across app restarts via `SecretStore` (former ADR-0006 idea) | Vertical slice |
| Minimum DSM / Audio Station versions supported | Slice 0 profile |
| Plain HTTP on LAN (port 5000): allowed or not | Decide in slice 1 |
| Error 150 when switching endpoints with the same `sid` | Live test (LAN, then mobile data) |
| QuickConnect `get_server_info` / `request_tunnel` shapes, regional variants | Slice 0 capture (optional part) |
| Relay: cookies and headers for API calls and for streams played by ExoPlayer | Live test in the fork |
| `Song.list` `sort_by=random`; playlist append with `offset=-1` | Capture or live test (parity slice) |
| Stream URL variants (`ext` vs path suffix) with ExoPlayer / AVPlayer | Vertical slice |
| `requestFormat: JSON` encoding (e.g. `Pin.list`) | Capture when first needed |
| `profil.json` read through File Station by the fork | Parity slice |
| `webpki-roots` vs `rustls-platform-verifier` (user CAs on Android) | Slice 1 |
| LAN access by IP to a NAS with a valid public certificate (DDNS name): verify the chain against the expected DDNS name instead of pinning a fingerprint? The author's NAS is in this case | Slice 1 (dsm-core TLS) |

## Research and experiments (pick when a slice needs them)

- mitmproxy (or HAR export) in front of the current fork and the Audio Station web UI:
  exact call traces as a parity checklist.
- virtual-dsm (DSM in Docker/KVM): several DSM versions without hardware, if Audio Station installs.
- N4S4 and hacf-fr issues: when Noise became mandatory and for which session types.
- Production Rust + UniFFI projects (matrix-rust-sdk, Mozilla application-services, Bitwarden SDK):
  AAR/XCFramework packaging, tokio runtime, error mapping, binary size.
