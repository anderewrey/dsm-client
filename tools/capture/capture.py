#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 anderewrey
# SPDX-License-Identifier: LGPL-3.0-or-later

"""Capture DSM Web API responses from a real NAS and write anonymized fixtures.

Standalone (Python 3.9+ standard library only), independent of the dsm-client crates.
Run it on your own machine; never hand NAS credentials to anyone else.

    python3 tools/capture/capture.py --url https://nas.local:5001 --user alice

Raw responses go to captures/<timestamp>/ (git-ignored, delete them after review).
Anonymized fixtures go to fixtures/dsm-<version>/. Review them before committing.
See tools/capture/README.md.
"""

import argparse
import datetime
import getpass
import hashlib
import http.client
import ipaddress
import json
import os
import posixpath
import re
import ssl
import sys
import time
import urllib.parse
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
TIMEOUT = 20
MAX_BODY = 64 * 1024  # binary bodies (audio, images): only the first bytes are kept
MAX_TEXT_BODY = 16 * 1024 * 1024  # JSON / text bodies (SYNO.API.Info query=all is large)
DEVICE_NAME_DEFAULT = "dsm-client-capture"
# Auth errors that must stop the run immediately: retrying could get the IP auto-blocked.
FATAL_AUTH = {
    400: "bad account or password",
    401: "account disabled",
    402: "permission denied",
    406: "2FA is enforced but not set up for this account",
    407: "this IP is blocked by the NAS",
    408: "password expired",
    409: "password expired",
    410: "password must be changed",
    411: "account locked",
}


class FatalAuth(Exception):
    """A login error that must stop every further login attempt (no retry)."""


def log(msg):
    print(msg, file=sys.stderr)


def load_env():
    """Read KEY=VALUE lines from .env in the current directory or the repository root."""
    for path in (Path.cwd() / ".env", REPO_ROOT / ".env"):
        if path.is_file():
            for line in path.read_text().splitlines():
                line = line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                key, value = line.split("=", 1)
                os.environ.setdefault(key.strip(), value.strip().strip('"').strip("'"))
            return


def fingerprint(der):
    digest = hashlib.sha256(der).hexdigest().upper()
    return ":".join(digest[i:i + 2] for i in range(0, len(digest), 2))


def norm_fp(fp):
    return fp.replace(":", "").replace(" ", "").upper()


# --------------------------------------------------------------------------- HTTP


class Http:
    """Minimal HTTPS client: system trust, or a pinned leaf certificate fingerprint."""

    def __init__(self, host, port, pinned_fp=None):
        self.host = host
        self.port = port
        self.pinned_fp = pinned_fp

    def _connect(self):
        if self.pinned_fp:
            ctx = ssl.create_default_context()
            ctx.check_hostname = False
            ctx.verify_mode = ssl.CERT_NONE
        else:
            ctx = ssl.create_default_context()
        conn = http.client.HTTPSConnection(self.host, self.port, timeout=TIMEOUT, context=ctx)
        conn.connect()
        if self.pinned_fp:
            got = fingerprint(conn.sock.getpeercert(binary_form=True))
            if norm_fp(got) != norm_fp(self.pinned_fp):
                conn.close()
                raise SystemExit(f"Certificate fingerprint changed: got {got}. Aborting.")
        return conn

    def request(self, method, path, params=None, body_params=None, headers=None, json_body=None):
        query = urllib.parse.urlencode(params or {})
        target = path + ("?" + query if query else "")
        hdrs = {"User-Agent": "dsm-client-capture/0", "Accept": "*/*"}
        hdrs.update(headers or {})
        body = None
        if body_params is not None:
            body = urllib.parse.urlencode(body_params)
            hdrs["Content-Type"] = "application/x-www-form-urlencoded"
        elif json_body is not None:
            body = json.dumps(json_body)
            hdrs["Content-Type"] = "application/json"
        conn = self._connect()
        try:
            conn.request(method, target, body=body, headers=hdrs)
            resp = conn.getresponse()
            ctype = (resp.getheader("Content-Type") or "").lower()
            textual = "json" in ctype or ctype.startswith("text/")
            data = resp.read((MAX_TEXT_BODY if textual else MAX_BODY) + 1)
            return resp.status, resp.getheaders(), data
        finally:
            conn.close()


CERT_KINDS = {
    "trusted": "publicly trusted",
    "name_mismatch": "publicly trusted chain, name does not match the address used (e.g. LAN IP)",
    "untrusted": "self-signed or private CA",
}


def probe_certificate(host, port):
    """Return (kind, SHA-256 fingerprint of the leaf certificate); kind is a CERT_KINDS key."""
    def connect(check_hostname, verify):
        ctx = ssl.create_default_context()
        ctx.check_hostname = check_hostname
        ctx.verify_mode = ssl.CERT_REQUIRED if verify else ssl.CERT_NONE
        with ssl.create_connection((host, port), timeout=TIMEOUT) as sock:
            with ctx.wrap_socket(sock, server_hostname=host) as tls:
                return fingerprint(tls.getpeercert(binary_form=True))

    for kind, check_hostname, verify in (("trusted", True, True),
                                         ("name_mismatch", False, True)):
        try:
            return kind, connect(check_hostname, verify)
        except ssl.SSLCertVerificationError:
            pass
    return "untrusted", connect(False, False)


def decode_body(headers, data):
    ctype = dict((k.lower(), v) for k, v in headers).get("content-type", "").lower()
    textual = "json" in ctype or ctype.startswith("text/")
    limit = MAX_TEXT_BODY if textual else MAX_BODY
    truncated = len(data) > limit
    data = data[:limit]
    if not truncated:
        try:
            return json.loads(data.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            pass
    if ctype.startswith("text/") and not truncated:
        return {"_text": data.decode("utf-8", "replace")}
    return {"_binary_bytes_read": len(data), "_truncated": truncated, "_magic": data[:12].hex(),
            "_content_type": ctype}


# --------------------------------------------------------------------------- Capture session


class Capture:
    def __init__(self, http, raw_dir):
        self.http = http
        self.raw_dir = raw_dir
        self.records = {}  # label -> record
        self.apis = {}

    def call(self, label, method, path, params=None, body_params=None, headers=None, json_body=None):
        try:
            status, resp_headers, data = self.http.request(
                method, path, params, body_params, headers, json_body)
        except (OSError, http.client.HTTPException) as exc:
            log(f"  {label}: network error {exc!r}")
            self._save(label, method, path, params, body_params, None, [], {"_error": repr(exc)})
            return None, None
        body = decode_body(resp_headers, data)
        self._save(label, method, path, params, body_params, status, resp_headers, body)
        summary = f"HTTP {status}"
        if isinstance(body, dict) and "success" in body:
            summary += " success" if body["success"] else f" error {body.get('error', {}).get('code')}"
        log(f"  {label}: {summary}")
        return status, body

    def _save(self, label, method, path, params, body_params, status, headers, body):
        def scrub(p):
            if p is None:
                return None
            return {k: ("<redacted>" if k in ("passwd", "otp_code") else v) for k, v in p.items()}

        record = {
            "request": {"method": method, "path": path, "query": scrub(params),
                        "form": scrub(body_params)},
            "response": {"status": status, "headers": [[k, v] for k, v in headers], "body": body},
        }
        self.records[label] = record
        self.raw_dir.mkdir(parents=True, exist_ok=True)
        (self.raw_dir / f"{label}.json").write_text(json.dumps(record, indent=2, ensure_ascii=False))

    # -- API helpers

    def version(self, api, wanted):
        info = self.apis.get(api)
        if not info:
            return None
        return max(info["minVersion"], min(wanted, info["maxVersion"]))

    def path(self, api):
        return "/webapi/" + self.apis[api]["path"]

    def api_call(self, label, api, wanted, method, sid, **params):
        query = self._query(api, wanted, method, sid, params)
        if query is None:
            log(f"  {label}: {api} not present on this NAS, skipped")
            return None
        return self.call(label, "GET", self.path(api), params=query)[1]

    def _query(self, api, wanted, method, sid, params):
        v = self.version(api, wanted)
        if v is None:
            return None
        if self.apis[api].get("requestFormat") == "JSON":
            params = {k: json.dumps(val) for k, val in params.items()}
        query = {"api": api, "version": v, "method": method, **params}
        if sid:
            query["_sid"] = sid
        return query

    def fetch(self, api, wanted, method, sid, **params):
        """A call that is only used to find what to capture: nothing is written, not even raw.

        Returns (data, seconds, bytes); data is None if the call failed.
        """
        query = self._query(api, wanted, method, sid, params)
        if query is None:
            return None, 0.0, 0
        start = time.monotonic()
        try:
            _, headers, raw = self.http.request("GET", self.path(api), query)
        except (OSError, http.client.HTTPException) as exc:
            log(f"  {api} {method}: network error {exc!r}")
            return None, time.monotonic() - start, 0
        seconds = time.monotonic() - start
        body = decode_body(headers, raw)
        if not (isinstance(body, dict) and body.get("success")):
            error = body.get("error") if isinstance(body, dict) else None
            code = error.get("code") if isinstance(error, dict) else None
            log(f"  {api} {method}: failed (error {code})")
            return None, seconds, len(raw)
        return body.get("data") or {}, seconds, len(raw)


def login(cap, version, label, user, password, state, interactive=True):
    """Log in with SYNO.API.Auth. Returns the sid or None. Never retries a failed password."""
    form = {"api": "SYNO.API.Auth", "version": version, "method": "login", "account": user,
            "passwd": password, "session": "AudioStation", "format": "sid"}
    if state.get("device_token"):
        form["device_name"] = state["device_name"]
        form["device_id"] = state["device_token"]
    _, body = cap.call(label, "POST", cap.path("SYNO.API.Auth"), body_params=form)
    if body is None:
        return None
    code = None if body.get("success") else body.get("error", {}).get("code")
    if code in (403, 404) and interactive:
        state["otp"] = True
        log(f"  OTP {'required' if code == 403 else 'rejected'} (error {code}).")
        otp = input("  Enter the current OTP code (empty to skip): ").strip()
        if not otp:
            return None
        form.update({"otp_code": otp, "enable_device_token": "yes",
                     "device_name": state["device_name"]})
        form.pop("device_id", None)
        _, body = cap.call(label + "_otp", "POST", cap.path("SYNO.API.Auth"), body_params=form)
        if body is None:
            return None
        code = None if body.get("success") else body.get("error", {}).get("code")
    if code in FATAL_AUTH:
        raise FatalAuth(f"{label}: error {code} ({FATAL_AUTH[code]})")
    if code is not None:
        log(f"  Login v{version} failed with error {code}.")
        return None
    data = body.get("data", {})
    for field in ("did", "device_id"):
        if data.get(field):
            state["device_token"] = data[field]
            state.setdefault("device_token_fields", {})[f"v{version}"] = field
    return data.get("sid")


def logout(cap, version, label, sid):
    cap.call(label, "GET", cap.path("SYNO.API.Auth"),
             params={"api": "SYNO.API.Auth", "version": version, "method": "logout",
                     "session": "AudioStation", "_sid": sid})


def first_song_id(body):
    try:
        return body["data"]["songs"][0]["id"]
    except (KeyError, IndexError, TypeError):
        return None


def capture_audiostation(cap, sid):
    cap.api_call("as_info", "SYNO.AudioStation.Info", 6, "getinfo", sid)
    cap.api_call("as_album_list", "SYNO.AudioStation.Album", 3, "list", sid,
                 offset=0, limit=3, library="all", additional="avg_rating",
                 sort_by="name", sort_direction="ASC")
    songs = cap.api_call("as_song_list", "SYNO.AudioStation.Song", 3, "list", sid,
                         offset=0, limit=3, library="all",
                         additional="song_tag,song_audio,song_rating")
    cap.api_call("as_song_list_random", "SYNO.AudioStation.Song", 3, "list", sid,
                 offset=0, limit=3, library="all", sort_by="random")
    cap.api_call("as_playlist_list", "SYNO.AudioStation.Playlist", 3, "list", sid,
                 offset=0, limit=3, library="all")
    cap.api_call("as_pin_list", "SYNO.AudioStation.Pin", 1, "list", sid, offset=0, limit=3)
    song = first_song_id(songs)
    if not song or "SYNO.AudioStation.Stream" not in cap.apis:
        log("  No song or no Stream API: stream captures skipped.")
        return None
    stream_v = cap.version("SYNO.AudioStation.Stream", 2)
    stream_path = cap.path("SYNO.AudioStation.Stream")
    base = {"api": "SYNO.AudioStation.Stream", "version": stream_v, "id": song, "_sid": sid}
    rng = {"Range": "bytes=0-65535"}
    cap.call("as_stream", "GET", stream_path, params={**base, "method": "stream"}, headers=rng)
    cap.call("as_stream_path_suffix", "GET", stream_path + "/0.mp3",
             params={**base, "method": "stream"}, headers=rng)
    cap.call("as_stream_transcode_mp3", "GET", stream_path,
             params={**base, "method": "transcode", "format": "mp3"}, headers=rng)
    cap.api_call("as_cover_song", "SYNO.AudioStation.Cover", 3, "getsongcover", sid, id=song)
    return song


FOLDER = "SYNO.AudioStation.Folder"
FOLDER_PARAMS = {"library": "all", "additional": "song_tag,song_audio,song_rating",
                 "sort_by": "title", "sort_direction": "ASC"}
WALK_PAGE = 1000
PLAYLIST = "SYNO.AudioStation.Playlist"
PLAYLIST_PARAMS = {"additional": "songs,songs_total,songs_song_tag,songs_song_audio"}
MAX_WALK_PAGES = 100
MAX_DEPTH = 20


def list_all_songs(cap, sid):
    """Every song with its path, in pages. Returns (songs, what the listing cost and proved)."""
    songs, total, seconds, size, complete = [], None, [], 0, False
    for _ in range(MAX_WALK_PAGES):
        data, took, length = cap.fetch("SYNO.AudioStation.Song", 3, "list", sid,
                                       offset=len(songs), limit=WALK_PAGE, library="all",
                                       additional="song_tag,song_audio")
        seconds.append(round(took, 2))
        size += length
        if data is None:
            break
        page = data.get("songs") or []
        total = data.get("total")
        songs += page
        if not page or len(songs) >= (total or 0):
            complete = True
            break
    paths = [s.get("path") for s in songs if s.get("path")]
    return songs, {
        "total": total, "received": len(songs), "complete": complete,
        "distinct_ids": len({s.get("id") for s in songs}), "with_path": len(paths),
        "folders_with_songs": len({posixpath.dirname(p) for p in paths}),
        "page_size": WALK_PAGE, "seconds_per_page": seconds, "bytes": size,
    }


def choose_folders(songs):
    """Paths worth capturing, smallest first: {label: [candidates]}."""
    by_dir = {}
    for song in songs:
        if song.get("path"):
            by_dir.setdefault(posixpath.dirname(song["path"]), []).append(song)
    parents = set()
    for path in by_dir:
        while posixpath.dirname(path) not in ("", path):
            path = posixpath.dirname(path)
            parents.add(path)

    def albums(path):
        return {((s.get("additional") or {}).get("song_tag") or {}).get("album")
                for s in by_dir[path]}

    order = sorted(by_dir, key=lambda p: (len(by_dir[p]), p))
    leaves = [p for p in order if p not in parents]
    return by_dir, {
        "plain": [p for p in leaves if len(by_dir[p]) >= 4 and len(albums(p)) == 1] or leaves,
        "various": [p for p in leaves if len(albums(p)) >= 2],
        "mixed": [p for p in order if p in parents],
    }


def list_folder(cap, sid, folder_id):
    """Every item of a folder (None: the root), or None if a call failed."""
    items = []
    params = {**FOLDER_PARAMS, **({"id": folder_id} if folder_id else {})}
    for _ in range(MAX_WALK_PAGES):
        data = cap.fetch(FOLDER, 3, "list", sid, offset=len(items), limit=WALK_PAGE, **params)[0]
        if data is None:
            return None
        page = data.get("items") or []
        items += page
        if not page or len(items) >= (data.get("total") or 0):
            break
    return items


def is_folder(item):
    return item.get("type") == "folder" or str(item.get("id", "")).startswith("dir_")


def find_folder(cap, sid, target):
    """Id of the folder at this path, walking down from the root. None if it is not found."""
    folder_id = None
    for _ in range(MAX_DEPTH):
        nearest = None
        for item in list_folder(cap, sid, folder_id) or []:
            path = (item.get("path") or "").rstrip("/")
            if is_folder(item) and path and (target == path or target.startswith(path + "/")):
                nearest = (item.get("id"), path)
                break
        if not nearest or nearest[0] in (None, folder_id):
            return None
        folder_id = nearest[0]
        if nearest[1] == target:
            return folder_id
    return None


def capture_folder(cap, sid, label, folder_id):
    """First items of a folder and, when it holds both, where the folders end and songs start."""
    params = {**FOLDER_PARAMS, **({"id": folder_id} if folder_id else {})}
    body = cap.api_call(label, FOLDER, 3, "list", sid, offset=0, limit=3, **params)
    data = (body.get("data") or {}) if isinstance(body, dict) else {}
    folders, total = data.get("folder_total"), data.get("total")
    if isinstance(folders, int) and isinstance(total, int) and 0 < folders < total:
        cap.api_call(label + "_boundary", FOLDER, 3, "list", sid,
                     offset=folders - 1, limit=3, **params)
    return total


def capture_folders(cap, sid):
    """Browsing by folder. Returns a summary without any name."""
    capture_folder(cap, sid, "as_folder_root", None)
    log("  Listing every song with its path (nothing is written)")
    songs, listing = list_all_songs(cap, sid)
    log(f"  {listing['received']} of {listing['total']} songs, "
        f"{listing['folders_with_songs']} folders, {sum(listing['seconds_per_page']):.1f} s")
    by_dir, choices = choose_folders(songs)
    summary = {"song_listing": listing, "folders": {}}
    paged = None
    for label, candidates in choices.items():
        folder_id = path = None
        for path in candidates[:3]:
            folder_id = find_folder(cap, sid, path)
            if folder_id:
                break
        if not folder_id:
            log(f"  as_folder_{label}: no such folder found, skipped")
            summary["folders"][label] = {"candidates": len(candidates), "captured": False}
            continue
        total = capture_folder(cap, sid, f"as_folder_{label}", folder_id)
        items = list_folder(cap, sid, folder_id) or []
        summary["folders"][label] = {
            "candidates": len(candidates), "captured": True,
            "songs_match_song_listing": {i.get("id") for i in items if not is_folder(i)}
            == {s.get("id") for s in by_dir[path]},
        }
        if paged is None:
            paged = (folder_id, total)
    if paged:
        folder_id, total = paged
        params = {**FOLDER_PARAMS, "id": folder_id}
        cap.api_call("as_folder_page_2", FOLDER, 3, "list", sid, offset=3, limit=3, **params)
        cap.api_call("as_folder_past_end", FOLDER, 3, "list", sid,
                     offset=total if isinstance(total, int) else 100000, limit=3, **params)
        cap.api_call("as_folder_getinfo", FOLDER, 3, "getinfo", sid, id=folder_id)
        cap.api_call("as_cover_folder", "SYNO.AudioStation.Cover", 3, "getfoldercover", sid,
                     id=folder_id)
    cap.api_call("as_folder_unknown_id", FOLDER, 3, "list", sid, offset=0, limit=3,
                 **FOLDER_PARAMS, id="dir_999999999")
    return summary


def playlist_songs(data):
    """(songs, total) of a Playlist getinfo answer, whatever is missing from it."""
    playlists = (data or {}).get("playlists") or [{}]
    additional = playlists[0].get("additional") or {}
    return additional.get("songs") or [], additional.get("songs_total")


def capture_playlists(cap, sid):
    """Playlists of each kind, and the odd ones. Returns a summary without any name."""
    data = cap.fetch(PLAYLIST, 3, "list", sid, offset=0, limit=WALK_PAGE, library="all")[0] or {}
    # Kind: playlist_personal_normal, playlist_shared_smart...
    summary = {"total": data.get("total"), "playlists": []}
    chosen, paged = {}, None
    for playlist in data.get("playlists") or []:
        kind, _, name = str(playlist.get("id")).partition("/")
        params = {**PLAYLIST_PARAMS, "id": playlist.get("id"), "library": playlist.get("library")}
        songs, total = playlist_songs(
            cap.fetch(PLAYLIST, 3, "getinfo", sid, songs_offset=0, songs_limit=-1, **params)[0])
        ids = [s.get("id") for s in songs]
        odd = next((i for i, s in enumerate(songs) if not s.get("path") or not s.get("additional")
                    or not str(s.get("id", "")).startswith("music_")), None)
        summary["playlists"].append({
            "kind": kind, "by_audio_station": name.startswith("__SYNO_"), "songs_total": total,
            "received": len(songs), "distinct": len(set(ids)), "with_an_odd_song": odd is not None})
        if name.startswith("__SYNO_"):
            continue
        # A playlist of at least 4 songs shows how its pages follow each other.
        if songs and (kind not in chosen or (len(chosen[kind][1]) < 4 <= len(songs))):
            chosen[kind] = (params, songs)
        if odd is not None and "odd" not in chosen:
            chosen["odd"] = (params, songs[odd:])
            cap.api_call("as_playlist_songs_odd", PLAYLIST, 3, "getinfo", sid,
                         songs_offset=odd, songs_limit=1, **params)
    for kind, (params, songs) in chosen.items():
        if kind == "odd":
            continue
        label = "as_playlist_songs_" + kind.removeprefix("playlist_")
        cap.api_call(label, PLAYLIST, 3, "getinfo", sid, songs_offset=0, songs_limit=3, **params)
        if paged is None and len(songs) >= 4:
            paged = params
            cap.api_call("as_playlist_songs_page_2", PLAYLIST, 3, "getinfo", sid,
                         songs_offset=3, songs_limit=3, **params)
            cap.api_call("as_playlist_songs_past_end", PLAYLIST, 3, "getinfo", sid,
                         songs_offset=len(songs), songs_limit=3, **params)
    cap.api_call("as_playlist_songs_unknown_id", PLAYLIST, 3, "getinfo", sid, songs_offset=0,
                 songs_limit=3, **PLAYLIST_PARAMS, id="playlist_shared_normal/999999",
                 library="shared")
    return {"playlists": summary}


def capture_after_logout(cap, old_sid, song):
    """What does DSM answer to an API call and a stream with a dead sid?"""
    cap.api_call("expired_album_list", "SYNO.AudioStation.Album", 3, "list", old_sid,
                 offset=0, limit=1, library="all")
    if song and "SYNO.AudioStation.Stream" in cap.apis:
        cap.call("expired_stream", "GET", cap.path("SYNO.AudioStation.Stream"),
                 params={"api": "SYNO.AudioStation.Stream",
                         "version": cap.version("SYNO.AudioStation.Stream", 2),
                         "method": "stream", "id": song, "_sid": old_sid},
                 headers={"Range": "bytes=0-65535"})


def capture_quickconnect(raw_dir, qc_id):
    """Directory lookup and relay tunnel request on Synology's public QuickConnect servers."""
    cap = Capture(Http("global.quickconnect.to", 443), raw_dir)

    def server_info(target):
        cap.http = Http(target, 443)
        return cap.call(f"qc_get_server_info_{len([k for k in cap.records if 'server_info' in k])}",
                        "POST", "/Serv.php", json_body=[
                            {"version": 1, "command": "get_server_info", "stop_when_error": False,
                             "stop_when_success": False, "id": service, "serverID": qc_id,
                             "is_gofile": False, "path": ""}
                            for service in ("dsm_portal_https", "dsm_portal")])[1]

    body = server_info("global.quickconnect.to")
    items = body if isinstance(body, list) else [body] if isinstance(body, dict) else []
    sites = [s for item in items if isinstance(item, dict) for s in item.get("sites", [])]
    if sites and not any(isinstance(i, dict) and i.get("errno") == 0 for i in items):
        body = server_info(sites[0])
        items = body if isinstance(body, list) else [body] if isinstance(body, dict) else []
    control = next((i.get("env", {}).get("control_host") for i in items
                    if isinstance(i, dict) and i.get("env", {}).get("control_host")), None)
    if control:
        cap.http = Http(control, 443)
        cap.call("qc_request_tunnel", "POST", "/Serv.php", json_body={
            "version": 1, "command": "request_tunnel", "stop_when_error": False,
            "stop_when_success": True, "id": "dsm_portal_https", "serverID": qc_id,
            "is_gofile": False, "path": ""})
    errno = next((i.get("errno") for i in items if isinstance(i, dict) and "errno" in i), None)
    return cap.records, {"tried": True, "directory_errno": errno,
                         "control_host_found": bool(control)}


# --------------------------------------------------------------------------- Anonymization

IPV4_RE = re.compile(r"(?<![\d.])(?:\d{1,3}\.){3}\d{1,3}(?![\d.])")
# Dashed IPv4, also at the end of a label (syn4-<id>-a-b-c-d.example): not inside a longer run.
IPV4_DASH_RE = re.compile(r"(?<!\d)(?<!\d-)\d{1,3}-\d{1,3}-\d{1,3}-\d{1,3}(?!\d)(?!-\d)")
JWT_RE = re.compile(r"eyJ[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]*")
IPV6_RE = re.compile(r"(?<![0-9A-Fa-f:])[0-9A-Fa-f]{0,4}(?::[0-9A-Fa-f]{0,4}){2,7}(?![0-9A-Fa-f:])")
MAC_RE = re.compile(r"(?<![0-9A-Fa-f:-])[0-9A-Fa-f]{2}(?:[:-][0-9A-Fa-f]{2}){5}(?![0-9A-Fa-f:-])")
DDNS_RE = re.compile(r"\b[A-Za-z0-9.-]+\.(?:synology\.me|myds\.me|diskstation\.me|i234\.me|"
                     r"myddns\.me|myftp\.biz|synology-ds\.de|dscloud\.(?:biz|me|mobi)|"
                     r"dsmynas\.(?:com|net|org)|familyds\.(?:com|net|org)|"
                     r"direct\.quickconnect\.(?:to|cn))\b", re.IGNORECASE)
# Placeholder values DSM uses for empty fields: never secrets, must not be learned as such.
# Account names that are also common DSM words (shares, id prefixes, key names): replacing them
# on every word boundary corrupts protocol tokens (music_123, has_music_share). They are replaced
# only as whole values and in /homes/<name> paths.
COMMON_WORDS = {"music", "video", "photo", "photos", "admin", "guest", "media", "audio", "web",
                "home", "homes", "public", "user", "users", "root", "test", "share", "data",
                "nas", "library", "download", "docker", "backup", "surveillance"}
NOT_SECRETS = {"null", "none", "n/a", "na", "unknown", "true", "false", "-", "0"}
KEEP_IPS = {"0.0.0.0", "127.0.0.1", "255.255.255.0", "255.255.255.255", "::", "::1"}

# Keys whose values are always secrets or identifying, wherever they appear.
SECRET_KEYS = {
    "sid": "sid", "_sid": "sid", "did": "token", "device_id": "token", "synotoken": "token",
    "SynoToken": "token", "serial": "serial", "serial_number": "serial", "sn": "serial",
    "serverID": "qcid", "server_id": "qcid", "ddns": "host", "fqdn": "host", "hostname": "host",
    "host": "host", "server_name": "host", "external_ip": "ip", "ip": "ip", "mac": "mac",
    "account": "user", "username": "user", "user": "user", "owner": "user", "token": "token",
}
# Keys whose whole subtree is identifying (QuickConnect smartdns names encode IPs and IDs).
SECRET_SUBTREES = {"smartdns": "host"}
LIBRARY_KEYS = {"title", "album", "artist", "album_artist", "composer", "genre", "name", "path",
                "comment", "display_artist", "lyrics", "filename"}
# Path segments that belong to DSM, not to the collection: kept in anonymized paths.
DSM_SEGMENTS = {"music", "homes"}
EXTENSION_RE = re.compile(r"\.[A-Za-z0-9]{2,5}$")


# Not one that is only a number, or made by Audio Station.
PLAYLIST_ID_RE = re.compile(r"(playlist_[a-z_]+/)(?!\d+$|__SYNO_).", re.DOTALL)


class Anonymizer:
    def __init__(self, redact_library=False):
        self.map = {}
        self.counts = {}
        self.redact_library = redact_library
        self.words = {}  # secrets replaced on word boundaries (usernames)
        self.exact_users = {}  # lowercased common-word account names -> placeholder
        self.kinds = {}  # secret -> kind, for the leak check
        self.library = {}  # exact library value -> placeholder
        self.dirs = {}  # folder name -> placeholder
        self.files = {}  # path of a file, without its extension -> placeholder
        self.placeholders = set()

    def _placeholder(self, kind, value):
        placeholder = self._make_placeholder(kind, value)
        self.placeholders.add(placeholder)
        return placeholder

    def _make_placeholder(self, kind, value):
        n = self.counts[kind] = self.counts.get(kind, 0) + 1
        if kind == "ip":
            try:
                ip = ipaddress.ip_address(value)
                return f"2001:db8::{n:x}" if ip.version == 6 else f"192.0.2.{n}"
            except ValueError:
                kind = "host"
        return {
            "sid": f"REDACTED-SID-{n}", "token": f"REDACTED-TOKEN-{n}",
            "serial": f"REDACTED-SERIAL-{n}", "qcid": f"example-qc-{n}",
            "host": f"nas{n}.example.com", "mac": f"02:00:00:00:00:{n:02x}",
            "user": f"user{n}", "ipdash": f"192-0-2-{n}",
        }.get(kind, f"REDACTED-{kind.upper()}-{n}")

    def add(self, value, kind):
        if (not isinstance(value, str) or not value or value in KEEP_IPS
                or value.startswith("<") or value in self.placeholders
                or value.strip().lower() in NOT_SECRETS):
            return
        if kind == "host":
            try:
                ipaddress.ip_address(value)
                kind = "ip"
            except ValueError:
                pass
        if kind == "user":
            if value.lower() in COMMON_WORDS:
                if value.lower() not in self.exact_users:
                    self.exact_users[value.lower()] = self._placeholder("user", value)
            elif len(value) >= 2 and value not in self.words:
                self.words[value] = self._placeholder("user", value)
            return
        if value not in self.map:
            self.map[value] = self._placeholder(kind, value)
            self.kinds[value] = kind

    def collect(self, obj):
        """First pass: learn secrets from well-known keys."""
        if isinstance(obj, dict):
            for k, v in obj.items():
                kind = SECRET_KEYS.get(k)
                if kind:
                    for item in (v if isinstance(v, list) else [v]):
                        self.add(item, kind)
                if k in SECRET_SUBTREES:
                    for item in _strings(v):
                        self.add(item, SECRET_SUBTREES[k])
                self.collect(v)
        elif isinstance(obj, list):
            for v in obj:
                self.collect(v)

    def _sub_regex(self, regex, text, kind, validate=None):
        def repl(m):
            value = m.group(0)
            if (value in KEEP_IPS or value in self.placeholders
                    or (validate and not validate(value))):
                return value
            self.add(value, kind)
            return self.map.get(value, value)
        return regex.sub(repl, text)

    def text(self, s):
        s = self._sub_regex(JWT_RE, s, "jwt")  # first: may embed the account name in base64
        if s.lower() in self.exact_users:
            return self.exact_users[s.lower()]
        for name, placeholder in self.exact_users.items():
            s = re.sub(r"(/homes/)" + re.escape(name) + r"(?=/|$)",
                       lambda m, p=placeholder: m.group(1) + p, s, flags=re.IGNORECASE)
        for secret in sorted(self.map, key=len, reverse=True):
            if secret.lower() in s.lower():
                s = re.sub(re.escape(secret), lambda _m, p=self.map[secret]: p, s,
                           flags=re.IGNORECASE)
        for word, placeholder in self.words.items():
            s = re.sub(r"(?<![A-Za-z0-9])" + re.escape(word) + r"(?![A-Za-z0-9])",
                       placeholder, s, flags=re.IGNORECASE)
        s = self._sub_regex(DDNS_RE, s, "host")
        s = self._sub_regex(MAC_RE, s, "mac")
        s = self._sub_regex(IPV4_RE, s, "ip", _is_ip)
        s = self._sub_regex(IPV6_RE, s, "ip", _is_ipv6)
        s = self._sub_regex(IPV4_DASH_RE, s, "ipdash", lambda v: _is_ip(v.replace("-", ".")))
        return s

    def _dir(self, name, after_homes=False):
        if name.lower() in DSM_SEGMENTS and not after_homes:
            return name
        if after_homes:
            user = self.text(name)
            if user != name:
                return user
        if name not in self.dirs:
            self.dirs[name] = self._placeholder("lib_dir", name)
        return self.dirs[name]

    def library_path(self, path, is_dir):
        """Replace each segment: which folder holds what, and file extensions, stay visible."""
        head, name = path.rstrip("/").rsplit("/", 1) if "/" in path.rstrip("/") else (None, path)
        segments = [] if head is None else head.split("/")
        out = [self._dir(s, i > 0 and segments[i - 1].lower() == "homes") if s else s
               for i, s in enumerate(segments)]
        if is_dir:
            out.append(self._dir(name, bool(segments) and segments[-1].lower() == "homes")
                       if name else name)
        else:
            ext = EXTENSION_RE.search(name)
            ext = ext.group(0) if ext else ""
            stem = path[:len(path) - len(ext)] if ext else path
            if stem not in self.files:
                self.files[stem] = self._placeholder("lib_file", stem)
            out.append(self.files[stem] + ext)
        return "/".join(out) + ("/" if path.endswith("/") and name else "")

    def _library_item(self, item):
        """Path and title of a song or folder, keeping a title that is only the file's name."""
        path, title = item["path"], item.get("title")
        is_dir = is_folder(item)
        new = {"path": self.library_path(path, is_dir)}
        if isinstance(title, str) and title:
            name, new_name = (posixpath.basename(p.rstrip("/")) for p in (path, new["path"]))
            if title == name:
                new["title"] = new_name
            elif not is_dir and title == EXTENSION_RE.sub("", name):
                new["title"] = EXTENSION_RE.sub("", new_name)
        return new

    def apply(self, obj, key=None, library=False):
        if isinstance(obj, dict):
            if (library and self.redact_library and isinstance(obj.get("path"), str)
                    and obj["path"]):
                done = self._library_item(obj)
                rest = self.apply({k: v for k, v in obj.items() if k not in done}, key, library)
                return {k: done[k] if k in done else rest[self.text(k)] for k in obj}
            # Keys too: some responses are indexed by account name or address.
            return {(self.text(k) if isinstance(k, str) else k): self.apply(v, k, library)
                    for k, v in obj.items()}
        if isinstance(obj, list):
            return [self.apply(v, key, library) for v in obj]
        if isinstance(obj, str):
            if library and self.redact_library and key in LIBRARY_KEYS and obj:
                if obj not in self.library:
                    self.library[obj] = self._placeholder("lib_" + key, obj)
                return self.library[obj]
            # Some playlists have their name for an id.
            named = PLAYLIST_ID_RE.match(obj) if self.redact_library else None
            if named:
                if obj not in self.library:
                    self.library[obj] = self._placeholder("lib_playlist", obj)
                return named.group(1) + self.library[obj]
            return self.text(obj)
        return obj

    def headers(self, headers):
        out = []
        for k, v in headers:
            if k.lower() == "set-cookie":
                name = v.split("=", 1)[0]
                v = f"{name}=REDACTED; " + "; ".join(p.strip() for p in v.split(";")[1:]
                                                     if not p.strip().lower().startswith("domain"))
            out.append([k, self.text(v)])
        return out

    def record(self, label, rec):
        rec = json.loads(json.dumps(rec))
        library = label.startswith("as_")
        rec["request"] = self.apply(rec["request"])
        rec["response"]["headers"] = self.headers(rec["response"]["headers"])
        rec["response"]["body"] = self.apply(rec["response"]["body"], library=library)
        return rec


def _is_ip(v):
    try:
        ipaddress.ip_address(v)
        return True
    except ValueError:
        return False


def _is_ipv6(v):
    try:
        return ipaddress.ip_address(v).version == 6
    except ValueError:
        return False


def _strings(obj):
    if isinstance(obj, str):
        yield obj
    elif isinstance(obj, dict):
        for v in obj.values():
            yield from _strings(v)
    elif isinstance(obj, list):
        for v in obj:
            yield from _strings(v)


def _matches(value, kind, text):
    if kind == "jwt":
        return JWT_RE.search(text) is not None
    if kind == "user_common":
        return text.lower() == value.lower() or re.search(
            r"/homes/" + re.escape(value) + r"(/|$)", text, re.IGNORECASE) is not None
    if kind == "user":
        return re.search(r"(?<![A-Za-z0-9])" + re.escape(value) + r"(?![A-Za-z0-9])",
                         text, re.IGNORECASE) is not None
    if kind == "password":
        return value in text
    return value.lower() in text.lower()


def _looks_identifying(text):
    return any(r.search(text) for r in (IPV4_RE, IPV4_DASH_RE, MAC_RE, DDNS_RE)) or (
        ":" in text and _is_ipv6(text))


def find_leaks(documents, secrets):
    """Locate surviving secrets: [(kind, document, json path)]. Never returns the values."""
    secrets = [(v, k) for v, k in secrets if k == "jwt" or (v and len(v) >= 2)]
    found = []

    def walk(obj, doc, path):
        if isinstance(obj, dict):
            for key, val in obj.items():
                key = str(key)
                leaked = [kind for value, kind in secrets if _matches(value, kind, key)]
                for kind in leaked:
                    found.append((kind, doc, path + ".<a key>"))
                # Never print a key that is, or looks like, a secret.
                shown = "<a key>" if leaked or _looks_identifying(key) else key
                walk(val, doc, f"{path}.{shown}" if path else shown)
        elif isinstance(obj, list):
            for i, val in enumerate(obj):
                walk(val, doc, f"{path}[{i}]")
        elif isinstance(obj, str):
            for value, kind in secrets:
                if _matches(value, kind, obj):
                    found.append((kind, doc, path))

    for doc, obj in documents.items():
        walk(obj, doc, "")
    return found


def profile_from_raw(raw_dir, records):
    """Rebuild the NAS profile from raw records (captures made before _profile.json existed)."""
    def body(label):
        rec = records.get(label) or {}
        b = rec.get("response", {}).get("body")
        return b if isinstance(b, dict) else {}

    apis = body("info_query_all").get("data") or {}
    auth = apis.get("SYNO.API.Auth", {})
    dsm = body("dsm_info").get("data") or {}
    asinfo = body("as_info").get("data") or {}
    main_v = next((label.split("_")[1] for label in sorted(records)
                   if label.endswith("_login_device_token")), None)
    return {
        "captured_on": raw_dir.name[:8],
        "reconstructed_from_raw": True,
        "certificate": "unknown (not recorded in raw captures; use --certificate)",
        "auth_versions": [auth.get("minVersion"), auth.get("maxVersion")],
        "noise_ui_config_api_present": "SYNO.API.Auth.UIConfig" in apis,
        "audiostation_apis": sorted(a for a in apis if a.startswith("SYNO.AudioStation")),
        "otp_enabled": any(label.endswith("_login_otp") for label in records),
        "device_token_field_by_auth_version": {
            label.split("_")[1]: f for label in sorted(records)
            if label.startswith("auth_v") and "_login" in label
            for f in ("did", "device_id") if (body(label).get("data") or {}).get(f)},
        "device_token_skips_otp": bool(body(f"auth_{main_v}_login_device_token").get("success"))
        if main_v else None,
        "dsm_version": dsm.get("version_string"),
        "model": dsm.get("model"),
        "audiostation_info_keys": sorted(asinfo.keys()),
        "quickconnect": {"tried": any(label.startswith("qc_") for label in records)},
    }


# What each partial capture adds to the fixtures.
PARTS = {"folders": ("as_folder_", "as_cover_folder"), "playlists": ("as_playlist_songs_",)}


def write_fixtures(records, profile, secrets, args, raw_dir, host):
    """Anonymize, check for leaks, write fixtures/dsm-<version>/. Exits on any leak."""
    anon = Anonymizer(redact_library=not args.keep_library)
    anon.add(host, "host")
    if args.quickconnect_id:
        anon.add(args.quickconnect_id, "qcid")
    for value, kind in secrets:
        if kind == "user":
            anon.add(value, "user")
            if value.lower() in COMMON_WORDS:
                log(f"Note: the account name is a common DSM word. It is replaced only as a whole "
                    f"value and in /homes/ paths; check free text (playlist names…) yourself.")
    secrets = [(v, "user_common" if k == "user" and v.lower() in COMMON_WORDS else k)
               for v, k in secrets] + [("", "jwt")]
    for rec in records.values():
        anon.collect(rec)
    part = profile.get("mode")
    if part:  # the login records only served to learn the secrets
        records = {label: rec for label, rec in records.items() if label.startswith(PARTS[part])}
    fixtures = {label: anon.record(label, rec) for label, rec in records.items()}
    profile = anon.apply(profile)
    secrets = secrets + [(v, k) for v, k in anon.kinds.items() if len(v) >= 4]
    leaks = find_leaks({**fixtures, "profile": profile}, secrets)
    if leaks:
        log("Anonymization incomplete. Remaining secrets (kind, fixture, JSON path; no values):")
        for kind, doc, path in leaks[:50]:
            log(f"  {kind:10} {doc:32} {path}")
        if len(leaks) > 50:
            log(f"  … {len(leaks) - 50} more")
        raise SystemExit(f"No fixture written. Raw data is in {raw_dir}. Re-run the anonymization "
                         f"offline after a fix with: --from-raw {raw_dir}")

    if not profile.get("dsm_version"):
        profile["dsm_version"] = args.dsm_version or input(
            "DSM version (Control Panel > Info Center), empty for 'unknown': ").strip() or None
    version = re.sub(r"^DSM\s*", "", profile.get("dsm_version") or "unknown")
    version = re.sub(r"[^A-Za-z0-9.-]+", "-", version).strip("-")
    out_dir = REPO_ROOT / "fixtures" / f"dsm-{version}"
    profile_name = f"{part}_profile.json" if part else "profile.json"
    # A partial capture adds its files to those of a full one.
    exists = (any((out_dir / name).exists()
                  for name in [profile_name, *(f"{label}.json" for label in fixtures)])
              if part else out_dir.exists())
    if exists and not args.force:
        raise SystemExit(f"{out_dir} {f'already has a {part} capture' if part else 'exists'}"
                         f"; use --force to overwrite, with --from-raw {raw_dir} to avoid a new "
                         f"login.")
    out_dir.mkdir(parents=True, exist_ok=True)
    for label, rec in fixtures.items():
        (out_dir / f"{label}.json").write_text(json.dumps(rec, indent=2, ensure_ascii=False) + "\n")
    (out_dir / profile_name).write_text(json.dumps(profile, indent=2, ensure_ascii=False) + "\n")

    log(f"\nFixtures: {out_dir}\nRaw (git-ignored, delete after review): {raw_dir}")
    log("Review every fixture before committing it (git diff, grep for anything personal).")
    print(json.dumps(profile, indent=2, ensure_ascii=False))


# --------------------------------------------------------------------------- Main


def from_raw(args, host):
    raw_dir = Path(args.from_raw).resolve()
    records = {p.stem: json.loads(p.read_text()) for p in sorted(raw_dir.glob("*.json"))
               if not p.name.startswith("_")}
    if not records:
        raise SystemExit(f"No raw records in {raw_dir}")
    profile_path = raw_dir / "_profile.json"
    profile = (json.loads(profile_path.read_text()) if profile_path.is_file()
               else profile_from_raw(raw_dir, records))
    if args.certificate:
        profile["certificate"] = CERT_KINDS[args.certificate]
    secrets = [(host, "host")]
    if args.user:
        secrets.append((args.user, "user"))
    if os.environ.get("DSM_PASSWORD"):
        secrets.append((os.environ["DSM_PASSWORD"], "password"))
    if args.quickconnect_id:
        secrets.append((args.quickconnect_id, "qcid"))
    log(f"Re-anonymizing {len(records)} raw records from {raw_dir} (no network)")
    write_fixtures(records, profile, secrets, args, raw_dir, host)


def main():
    load_env()
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawTextHelpFormatter)
    ap.add_argument("--url", default=os.environ.get("DSM_URL"),
                    help="DSM base URL, e.g. https://nas.local:5001 (env DSM_URL)")
    ap.add_argument("--user", default=os.environ.get("DSM_USER"), help="DSM account (env DSM_USER)")
    ap.add_argument("--fingerprint", default=os.environ.get("DSM_TLS_FINGERPRINT") or None,
                    help="SHA-256 fingerprint to pin for a self-signed certificate")
    ap.add_argument("--auth-versions", default="6,7",
                    help="SYNO.API.Auth versions to try, first one is used for the calls (6,7)")
    ap.add_argument("--quickconnect-id", default=os.environ.get("DSM_QUICKCONNECT_ID") or None,
                    help="also capture QuickConnect directory responses for this ID")
    ap.add_argument("--keep-library", action="store_true",
                    help="keep real titles, artists, albums, paths and playlist names in Audio "
                         "Station responses (redacted by default: tests only need the structure)")
    ap.add_argument("--discovery-only", action="store_true", help="no login, only SYNO.API.Info")
    ap.add_argument("--folders", action="store_true",
                    help="only browsing by folder: one login, a few folders and one folder cover. "
                         "Adds as_folder_* and as_cover_folder to the existing fixtures")
    ap.add_argument("--playlists", action="store_true",
                    help="only playlists: one login, a few songs of a playlist of each kind. "
                         "Adds as_playlist_songs_* to the existing fixtures")
    ap.add_argument("--force", action="store_true", help="overwrite an existing fixtures directory")
    ap.add_argument("--dsm-version", default=None,
                    help="DSM version to name the fixtures directory, if SYNO.DSM.Info is refused "
                         "(non-admin account), e.g. '7.2.2-72806 Update 3'")
    ap.add_argument("--from-raw", metavar="DIR", default=None,
                    help="do not contact the NAS: re-anonymize an earlier raw capture directory "
                         "(captures/<timestamp>). Secrets to check come from .env")
    ap.add_argument("--certificate", choices=sorted(CERT_KINDS), default=None,
                    help="with --from-raw: certificate kind, for captures that did not record it")
    args = ap.parse_args()

    part = "folders" if args.folders else "playlists" if args.playlists else None
    if args.folders + args.playlists + args.discovery_only > 1:
        ap.error("--folders, --playlists and --discovery-only do not go together")
    if not args.url:
        ap.error("--url (or DSM_URL in .env) is required")
    url = urllib.parse.urlsplit(args.url)
    if url.scheme != "https" or not url.hostname:
        ap.error("--url must be https://host[:port]")
    host = url.hostname
    if args.from_raw:
        return from_raw(args, host)
    # DSM's HTTPS port is 5001 by default; QuickConnect portal addresses are served on 443.
    port = url.port or (443 if host.endswith((".quickconnect.to", ".quickconnect.cn")) else 5001)
    log(f"Connecting on port {port}" + ("" if url.port else " (default; put :port in the URL "
                                            "to change it)"))

    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    raw_dir = REPO_ROOT / "captures" / stamp
    profile = {"captured_on": stamp[:8]}
    if part:
        profile["mode"] = part

    # TLS
    try:
        cert_kind, fp = probe_certificate(host, port)
    except (OSError, ssl.SSLError) as exc:
        raise SystemExit(f"Cannot reach the NAS over HTTPS on port {port}: "
                         f"{type(exc).__name__}: {exc}. Check DSM_URL (scheme, host, port).")
    profile["certificate"] = CERT_KINDS[cert_kind]
    pinned = None
    if cert_kind != "trusted":
        log(f"Certificate: {CERT_KINDS[cert_kind]}.\nSHA-256: {fp}")
        if args.fingerprint and norm_fp(args.fingerprint) == norm_fp(fp):
            log("It matches the pinned fingerprint.")
        elif args.fingerprint:
            raise SystemExit("It does NOT match --fingerprint / DSM_TLS_FINGERPRINT. Aborting.")
        elif input("Trust this certificate for this run? [y/N] ").strip().lower() != "y":
            raise SystemExit("Aborted.")
        pinned = fp
    cap = Capture(Http(host, port, pinned), raw_dir)
    secrets = [(host, "host")]

    # Discovery
    log("Discovery")
    _, info = cap.call("info_query_all", "GET", "/webapi/query.cgi",
                       params={"api": "SYNO.API.Info", "version": 1, "method": "query",
                               "query": "all"})
    cap.call("info_query_entry", "GET", "/webapi/entry.cgi",
             params={"api": "SYNO.API.Info", "version": 1, "method": "query",
                     "query": "SYNO.API.Auth,SYNO.AudioStation.Info"})
    if not (isinstance(info, dict) and info.get("success")):
        raise SystemExit("SYNO.API.Info failed; is this a DSM HTTPS port?")
    cap.apis = info["data"]
    auth = cap.apis.get("SYNO.API.Auth", {})
    profile["auth_versions"] = [auth.get("minVersion"), auth.get("maxVersion")]
    profile["noise_ui_config_api_present"] = "SYNO.API.Auth.UIConfig" in cap.apis
    profile["audiostation_apis"] = sorted(a for a in cap.apis if a.startswith("SYNO.AudioStation"))

    state = {"device_name": os.environ.get("DSM_DEVICE_NAME") or DEVICE_NAME_DEFAULT, "otp": False}
    if not args.discovery_only:
        user = args.user or input("DSM account: ").strip()
        password = os.environ.get("DSM_PASSWORD") or getpass.getpass("DSM password: ")
        secrets += [(user, "user"), (password, "password")]
        versions = [int(v) for v in args.auth_versions.split(",") if v.strip()]
        versions = [v for v in versions
                    if auth.get("minVersion", 1) <= v <= auth.get("maxVersion", 0)]
        if not versions:
            raise SystemExit(f"None of the requested Auth versions is supported: {auth}")

        main_v = versions[0]
        if part:
            versions = versions[:1]
        dsm = None
        try:
            log(f"Login v{main_v}")
            sid = login(cap, main_v, f"auth_v{main_v}_login", user, password, state)
            if sid:
                log("DSM and Audio Station")
                dsm = cap.api_call("dsm_info", "SYNO.DSM.Info", 2, "getinfo", sid)
                if part:
                    capture_part = {"folders": capture_folders, "playlists": capture_playlists}
                    try:
                        profile.update(capture_part[part](cap, sid))
                    finally:
                        logout(cap, main_v, f"auth_v{main_v}_logout", sid)
                else:
                    song = capture_audiostation(cap, sid)
                    log("Logout and dead-session behaviour")
                    logout(cap, main_v, f"auth_v{main_v}_logout", sid)
                    capture_after_logout(cap, sid, song)
            else:
                log("No session: Audio Station captures skipped.")

            for v in versions[1:]:
                log(f"Login v{v}")
                other = login(cap, v, f"auth_v{v}_login", user, password, state)
                profile[f"auth_v{v}_login_ok"] = bool(other)
                if other:
                    logout(cap, v, f"auth_v{v}_logout", other)
            if state.get("device_token") and not part:
                log(f"Login v{main_v} again with the device token (OTP should not be asked)")
                again = login(cap, main_v, f"auth_v{main_v}_login_device_token", user, password,
                              state, interactive=False)
                profile["device_token_skips_otp"] = bool(again)
                if again:
                    logout(cap, main_v, f"auth_v{main_v}_logout_device_token", again)
        except FatalAuth as exc:
            log(f"Login stopped, no retry: {exc}. Writing what was captured so far.")
            profile["login_stopped"] = str(exc)

        profile["otp_enabled"] = state["otp"]
        profile["device_token_field_by_auth_version"] = state.get("device_token_fields", {})
        data = (dsm or {}).get("data", {}) if isinstance(dsm, dict) else {}
        profile["dsm_version"] = data.get("version_string") or args.dsm_version
        profile["model"] = data.get("model")
        asinfo = cap.records.get("as_info", {}).get("response", {}).get("body", {})
        profile["audiostation_info_keys"] = sorted((asinfo.get("data") or {}).keys()) \
            if isinstance(asinfo, dict) else []

    records = dict(cap.records)
    if args.quickconnect_id:
        log("QuickConnect")
        secrets.append((args.quickconnect_id, "qcid"))
        qc_records, profile["quickconnect"] = capture_quickconnect(raw_dir, args.quickconnect_id)
        records.update(qc_records)
    else:
        profile["quickconnect"] = {"tried": False}

    (raw_dir / "_profile.json").write_text(json.dumps(profile, indent=2, ensure_ascii=False))
    write_fixtures(records, profile, secrets, args, raw_dir, host)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        sys.exit(130)
