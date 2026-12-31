# ADR-0009: One API for every kind of integration

Status: proposed
Date: 2026-12-30

## Context

dsm-client may be used by an app with its own player, or behind an existing one. Several ways were studied, from their
documentation and code. The first two were built and tried on a phone, as throwaway code.

| Integration | How it gets the audio | Who sees the `sid` | How it gets the library |
|---|---|---|---|
| Own app (Sillon spike) | URL given to its player | The app only | Page by page, on screen |
| Android `DocumentsProvider`, played by Fermata | Seekable file descriptor | The provider only | Folder by folder, when shown |
| Poweramp plugin | Seekable file descriptor (or a URL) | The plugin only (Poweramp, with a URL) | Full scan, folder by folder, with a timeout |
| OpenSubsonic bridge | HTTP served by the bridge | The bridge only | Full list on request, albums and folders |
| Echo extension | URL with headers, or a seekable byte stream | Echo, with a URL | Page by page, on screen |
| Music Assistant provider | URL, or a byte generator | The Music Assistant server | Library sync and browsing |
| Folder copy for Musicolet | Whole files written to disk | The copying app only | One folder and all below it |

They disagree on three things: a URL or bytes, who may hold the `sid`, one screen or the whole library. They agree on the
rest: find the NAS, stay logged in, list, and fetch a song from a given byte.

## Decision

1. **The library says where the audio is; the integration fetches it.** It returns a URL and what is needed to use it. The
   integration turns that into a file descriptor, an HTTP answer or a file. ADR-0003 stands.
2. **The `sid` stays in the process that logged in.** A media URL is a secret. An integration that serves another app
   passes on bytes, never the URL.
3. **A media URL is short-lived; a song id is what one keeps.** When a fetch fails, the integration calls
   `checkSession()`, asks for a new URL and goes on from the same byte. Same rule for an ended session and a new address.
4. **Facts as DSM gives them.** Tags and file path are both exposed, side by side. The library does not guess a missing
   title, merge artists or choose between folders and tags.
5. **Folders and tags are two equal ways in.** Neither is built on top of the other.
6. **Everything can be listed to the end, in pages, without state.** Each page gives the total. Keeping a copy, and answering
   a scan in time, is the integration's work (ADR-0002).
7. **No assumption about the host.** No screen, player, service or main thread. Calls may come from any thread and in
   parallel. After its process is killed, an integration starts again with `resume()` alone.
8. **An error says who must act**: the user (log in, OTP), the integration (try again later), or nobody (not allowed,
   not there).
9. **Nothing in the API is named after, or shaped for, one integration.** What only one needs lives in that integration.

## Where the library stands

| Principle | Today | Missing |
|---|---|---|
| 1 | `streamUrl`, `coverUrl` of a song or folder, size of a song | MIME type, covers of albums and artists. `StreamSource` is designed in `architecture.md`, not written |
| 2 | Said in the documentation of `streamUrl` | Nothing in the library |
| 3 | `checkSession`, `streamUrl`, `networkChanged` | The recipe in the README. An ended session answers HTTP 200 with JSON: the integration must check the answer |
| 4 | Tags and path | DSM itself gives some songs the name of their file as title |
| 5 | Folders, albums, artists | |
| 6 | Pages of folders, of albums, and of the songs of an album | All songs at once; what to do when the total changes on the way |
| 7 | Async calls, `resume`, `SecretStore` | Two processes sharing one `SecretStore`: never studied |
| 8 | Typed errors | A song that no longer exists: answer of DSM unknown |

## Alternatives considered

- **The library also reads bytes** (`read(songId, offset, length)`). The provider, the bridge, Echo, Music Assistant and the
  copy would all avoid writing the recovery of principle 3. But audio would cross the FFI, against ADR-0003. To look at
  again if two integrations end up with the same recovery code; it would then need an ADR that supersedes 0003.
- **One facade per integration.** Simpler for each, but the stable surface grows with every player.
- **An OpenSubsonic API as the only surface.** Many players know it, but it adds a local server to those that need none.

## Still open

- `_sid` in the URL or in a cookie (`docs/plan.md`). Principle 2 holds in both cases.
- Do song ids survive a re-index of Audio Station? Principle 3 relies on it for copies kept by integrations.

## Evidence

On a real phone and NAS (2026-12-30), the author's music played in Fermata through a `DocumentsProvider`, at home and in a
car, on Wi-Fi and on mobile data. It listed the folders by a raw call, since moved to the library. No read failed, so
the recovery of principle 3 was only seen in the tests of the test app, which simulate an ended session and a lost
network.

Before acceptance: that recovery on a phone, and a second kind of integration or the first one made to last.

## Consequences

+ A new player means a new small integration, not a change in the library.
+ One integration can replace another without touching dsm-client.
− Each integration writes its own fetching and recovery code.
− Each integration that needs the whole library keeps its own copy.
