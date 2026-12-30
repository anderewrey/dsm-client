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
  to 2.4 s to list 982 APIs. A song starts 0.45 s after the tap.
- iOS: builds for device and simulator, with `IPHONEOS_DEPLOYMENT_TARGET` set (else aws-lc does not link). The Swift
  bindings pass the smoke test on macOS. UniFFI does not forward the cancellation of a Swift `Task`. Nothing has run
  on an iPhone.
- Keeping the password and the session in the app's `SecretStore`: ADR-0007.

## Current step: 3a, what can reach the NAS (approved 2026-12-30)

Question: **from the author's phone, which addresses given by QuickConnect work, at home and outside, for dsm-client
and for the app's player?**

Step 3 as a whole is "the user gives a QuickConnect ID, and the app reaches the NAS everywhere". Its design depends on
the answer, so only this first part is proposed; the rest is sketched below.

What the captures say: Synology's directory gives a DDNS name, IP addresses, and `smartdns` names for the LAN and for the
external address. *Hypothesis*: a `smartdns` name resolves to the LAN IP itself and the NAS has a certificate for it.
That would be HTTPS on the LAN with a name that can be checked, usable as is by the player: the case refused today.

- `dsm-quickconnect`: asks the directory (`get_server_info`, `request_tunnel`) and lists the candidates that have a name:
  LAN and external `smartdns`, DDNS, relay. Not the bare IPs, which no certificate covers. Tested on the captures.
- In the test screen, a "Probe" button takes the ID and tries every candidate, without any login. For each: the kind;
  what DNS says (nothing, a private address, a public one), since some routers refuse public names that point to a
  private address; whether the certificate is accepted; the time of a first `discover` and of a second one on the same
  connection, to tell the cost of connecting from that of the list of APIs; and the same request made by the platform's
  own HTTP client, because the player is not dsm-client.
- Two addresses of the relay are tried: the port Synology opens for the NAS on a `synr-…` name, which looks like the
  other `smartdns` names and may need no cookie, and the web portal's.
- For the web portal's, the probe only says whether it answers, with and without the cookies and headers it seems to want.
- **The log must show the shape of these names and hide the rest.** Today it would replace them entirely, and let IPs
  and the ID through. It will keep the number of labels, the kind of each and Synology's suffix, and mask the ID, every
  IP and the DDNS name.

Added for apps: nothing yet. The probe is a debug function, not part of the final API.

Done when: two logs, one at home on Wi-Fi and one on mobile data, and the facts in `spec/`.

Dependencies: none new. Privacy: the directory receives the ID, only when the button is pressed.

### Then, to be proposed with the results

- `DsmClient` takes an address or a QuickConnect ID, tries the candidates together, and prefers the LAN, then the direct
  addresses, then the relay if it is usable by a player. The certificate is always checked against the name used, so a
  machine with the same LAN IP on another network never receives the password.
- The address that worked is remembered in the `SecretStore`, and the network changing makes one new search. Error 150
  (session tied to an IP) renews the session; it is not handled today.
- The keys of a `SecretStore` must not depend on the address: the fork's one is prefixed by the URL, so changing address
  would lose the device token and ask for an OTP.
- A faster start, if the probe shows that the list of 982 APIs is what costs: the NAS accepts a short list on `entry.cgi`
  (captured: 2 names asked, 2 returned), unknown on `query.cgi`.

## Horizon (one line each, will change)

- More of Audio Station, as the author's own app needs it: covers, playlists, ratings, search, random,
  transcode. Each is tried in the test screen of the Sillon fork, which is a sandbox to develop dsm-client,
  not an app to finish: replacing all of its `SynoClient.kt` is not a goal.
- Hardening: stable FFI surface, CHANGELOG, release process, automatic Android init.
- Python bindings if a consumer needs them; File Station only if needed.

## Open questions

Each one is settled by evidence (fixture, live test, spike), then recorded as an ADR if it is a decision.

| Question | How to settle it |
|---|---|
| Media URL contract: `_sid` in URL or cookie, TLS trust in the player, relay headers, expired URL detection (a `sid` after logout gives 200 + error 105), URLs after an endpoint switch. Constraint: URLs that leave the app (media session, widgets, Android Auto) must not carry the `sid` (Sillon F1) | Playback step in the fork; then an ADR |
| What does a `sid` expired by timeout, or closed from DSM, answer? How long does a `format=sid` session last? At least 8 h 39 without use | The log of the test app, over time |
| Do API calls work with a v7 `sid` without Noise and without sending the `synotoken`? | Only if v7 is ever needed: v6 works |
| `requestFormat: JSON` encoding of string parameters | Capture or live test when first needed |
| Catalog change detection: no field known (compare `total` + ids, albums by `time`?) | When the app needs it |
| Artist vs album artist filters: what `artist=` matches on Album.list and Song.list | When browsing by artist is added |
| Parameter escaping (`,` → `\,`) still applied on DSM 7? | Live test when a parameter with a comma is needed |
| Is an `AudioStation` session refused by other packages? | Only if File Station is needed |
| Minimum DSM / Audio Station versions supported (only DSM 7.4.1 captured so far) | More captures if someone has another version |
| Error 150 when switching endpoints with the same `sid` | Step 3 |
| A `*.quickconnect.to` address typed as the NAS URL gives a `Decode` error: recognise it and resolve the ID, or refuse it with a clear message? | Step 3 |
| QuickConnect regional variants (`sites` redirect), relay through `request_tunnel` data | Step 3 |
| Relay: cookies and headers for API calls and for streams played by ExoPlayer | Live test in the fork |
| Stream URL variants (`ext` vs path suffix) with ExoPlayer / AVPlayer | When covers and players are done in the fork |
| Playlist append with `updatesongs` `offset=-1`, `limit=0` | Live test (when playlists are added) |
| `profil.json` read through File Station by the fork | When the app needs it |
| LAN access by IP to a NAS with a valid public certificate (DDNS name), refused today: check the certificate against the expected DDNS name? The author's NAS is in this case | Step 3 |

## Research and experiments (pick when a step needs them)

- mitmproxy (or HAR export) in front of the current fork and the Audio Station web UI:
  exact call traces as a parity checklist.
- virtual-dsm (DSM in Docker/KVM): several DSM versions without hardware, if Audio Station installs.
- N4S4 and hacf-fr issues: when Noise became mandatory and for which session types.
- Production Rust + UniFFI projects (matrix-rust-sdk, Mozilla application-services, Bitwarden SDK):
  AAR/XCFramework packaging, tokio runtime, error mapping, binary size.
