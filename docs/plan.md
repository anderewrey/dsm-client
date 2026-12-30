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

## Current step: 3b, one NAS, several addresses (approved 2026-12-30, waiting for the tests on the phone)

Question: **can the user give a QuickConnect ID once, and listen at home and outside without noticing the change?**

- **An ID or an address, chosen by the app.** Two ways to build a client. What the user typed is never guessed to be an
  ID: that would send it to Synology (ADR-0005).
- **Finding the NAS.** The direct addresses are tried together: LAN, external, DDNS. The first to answer as a DSM wins.
  The relay is asked for only when none answers, on its own port, never on the web portal's address.
  While the relay is in use, the direct addresses are tried again from time to time, so as not to stay on it.
- **One request less.** The question asked to each address is the list of the APIs the library calls: the same answer
  finds the NAS and replaces the full list, which costs 0.3 s more on mobile data. `discover()` does not change.
- **Remembering.** The list of addresses goes in the `SecretStore`. The next start tries it without asking Synology;
  the directory is asked again only if none answers (the LAN IP or the relay's port changed).
- **Changing network.** A call that cannot connect starts one search, shared by all calls, then is made again.
- **Sessions.** A `sid` obtained at one address may be refused at another (error 150, *reported*): treated as an ended
  session, which is renewed.
- **The player** gets the URL of a song at the current address. The test app asks for it at each opening, so a song cut
  by the change of network resumes at the new address.
- **Safety.** The certificate is checked against the name used, at each connection: a machine with the same LAN IP on
  another network never receives the password or the `sid`.

Added for apps: the second way to build a client, and `route()` which tells the kind of address in use (LAN, direct,
relay), so that an app can lower the quality on the relay. New error: the ID is unknown to Synology.

**State:** criteria 1 and 2 met, 3 but for the whole song. On the phone (2026-12-30), with the ID only:

- One login with an OTP, then none: at home by the LAN, Wi-Fi cut during a song, back on Wi-Fi, relay, LAN again. The
  same session was used all along, without any renewal.
- The music went on from the player's buffer when the Wi-Fi was cut. The first request to the NAS after that took 4.1 s:
  3 s of silence from the LAN address, 0.35 s to find another one, then the song.
- Relay: login, albums, songs, skips of 60 s. Music starts 0.6 to 1.4 s after the tap, against 0.4 to 1.1 s directly.
- The short list of APIs works with several names. The start of the app still takes 1.7 s: the first connection takes
  1.3 s of it, whatever the size of the list. A second connection in the same run takes 0.25 to 0.4 s.

Left, put off by the author (2026-12-30), and blocking nothing: a song of 4 or 5 minutes through the relay, then an ADR.
The relay was used for about a minute in all. Not known: whether it cuts a long connection (the log would show a
`getinfo` in the middle of the song), how long the tunnel stays open, whether the speed drops.

Not included: going back to the LAN when coming home. If the router sends the external address back to the NAS, music
goes on, as fast; if not, the call fails and the search finds the LAN.

The fork's `SecretStore` is keyed by the address typed: with an ID, by the ID. One new login, with an OTP, is expected
when going from the address to the ID.

Done when:
1. Tests with `mock-nas` and a mock directory: a LAN that never answers, a wrong certificate, a list
   out of date, an unknown ID, the network changing during a call, error 150, the relay only as last resort.
2. On the phone, with the ID only: music at home; then outside on mobile data, and home again, without logging in.
3. On the phone, through the relay only (a switch in the test app): login, a whole song, seeking.

Dependencies: none new.

## Current step: 3c, finishing touches (approved 2026-12-30)

- **One field.** `DsmClient(nas, …)` takes an address or a QuickConnect ID; `DsmClient.quickConnect` is gone. An ID is a
  single word or any `quickconnect.to` address, the web portal's included: the ID is taken out of it, because Synology
  decrypts what goes through the portal. Anything else is an address, to which `https://` is added. This replaces
  "chosen by the app" of step 3b: typing an ID is the choice ADR-0005 asks for.
- **`networkChanged()`**, called by the app: the next call and those under way look for the NAS at once, without the 3 s
  of silence. With a single address, a call under way is made again on a new connection.
- **Test app only:** the account, password and OTP fields are declared as such to password managers. For the OTP the
  hint is `2faAppOTPCode`, not Compose's `SmsOtpCode`. Which manager offers the code is not up to the app: KeePassDX
  looks for this hint, Bitwarden for Android knows no OTP field and copies the code instead (sources read 2026-12-30).

Done when, on the phone: a login by the single field; Wi-Fi cut during a song, then a skip, with music back in about 1 s
instead of 4; Bitwarden fills the account and the password.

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
| Media URL contract: `_sid` in URL or cookie, TLS trust in the player, expired URL detection (a `sid` after logout gives 200 + error 105), URLs after an endpoint switch. Constraint: URLs that leave the app (media session, widgets, Android Auto) must not carry the `sid` (Sillon F1) | Playback step in the fork; then an ADR |
| What does a `sid` expired by timeout, or closed from DSM, answer? How long does a `format=sid` session last? At least 8 h 39 without use | The log of the test app, over time |
| After the phone is removed from DSM's trusted devices: does its open session go on, and is an OTP asked once it ends? The library then forgets the login (tested with the mock only). The NAS decides: no "forget this device" option in the library (2026-12-30) | On the phone: remove the device in DSM, cut its connection there, tap an album, read the log |
| Do API calls work with a v7 `sid` without Noise and without sending the `synotoken`? | Only if v7 is ever needed: v6 works |
| `requestFormat: JSON` encoding of string parameters | Capture or live test when first needed |
| Catalog change detection: no field known (compare `total` + ids, albums by `time`?) | When the app needs it |
| Artist vs album artist filters: what `artist=` matches on Album.list and Song.list | When browsing by artist is added |
| Parameter escaping (`,` → `\,`) still applied on DSM 7? | Live test when a parameter with a comma is needed |
| Is an `AudioStation` session refused by other packages? | Only if File Station is needed |
| Minimum DSM / Audio Station versions supported (only DSM 7.4.1 captured so far) | More captures if someone has another version |
| Stream URL variants (`ext` vs path suffix) with ExoPlayer / AVPlayer | When covers and players are done in the fork |
| Playlist append with `updatesongs` `offset=-1`, `limit=0` | Live test (when playlists are added) |
| `profil.json` read through File Station by the fork | When the app needs it |

## Research and experiments (pick when a step needs them)

- mitmproxy (or HAR export) in front of the current fork and the Audio Station web UI:
  exact call traces as a parity checklist.
- virtual-dsm (DSM in Docker/KVM): several DSM versions without hardware, if Audio Station installs.
- N4S4 and hacf-fr issues: when Noise became mandatory and for which session types.
- Production Rust + UniFFI projects (matrix-rust-sdk, Mozilla application-services, Bitwarden SDK):
  AAR/XCFramework packaging, tokio runtime, error mapping, binary size.
