# SPDX-FileCopyrightText: 2026 anderewrey
# SPDX-License-Identifier: LGPL-3.0-or-later
"""Plays one scenario with a real player on DSM Audio, as a person would, and tells what happened.

python3 play.py <package> <url of mock-nas>: run.sh does the rest. Players differ, and the lines RESULT say how: that is not a pass or a
failure. Only what the lines CHECK say is: with one that fails, this script fails.
"""
import hashlib
import json
import os
import re
import ssl
import struct
import subprocess
import sys
import time
import urllib.request
import zlib

import phone as p

APP = "io.github.anderewrey.dsmclient"
PKG, NAS = sys.argv[1], sys.argv[2]
# Everything in turn, or only a part, so that several phones can share the work: "minimal" (does it show the songs, and play
# one?), "basics" (and the next), "cuts" and "long" (the network goes early in a song),
# "cover" (one is found for a folder without one: Musicolet must show it),
# "returns" and "slow" (and comes back, or only slows), "waits" (pause
# and next while it is gone), 0 to 3 (one of the choices).
PART = os.environ.get("PART", "everything")
CHOICES = ["Refuse to open it", "Open it without its sound", "Play its start, then end of file", "Play its start, then read error"]


def result(what, value):
    print(f"RESULT {PKG} | {what} | {value}", flush=True)


FAILED = []


def check(what, holds):
    print(f"CHECK {PKG} | {what} | {'yes' if holds else 'FAILED'}", flush=True)
    if not holds:
        FAILED.append(what)


def nas(order):
    # Only the phone has to check the certificate of the mock.
    return urllib.request.urlopen(f"{NAS}/control/{order}", context=ssl._create_unverified_context(), timeout=10).read()


def asked():
    """What the app took from the NAS since the last time: requests, songs, MB."""
    parts = json.loads(nas("streams"))
    return f"{len(parts)} requests, {len({s[0] for s in parts})} songs, {sum(s[2] - s[1] + 1 for s in parts) / 1e6:.1f} MB"


def launch(package):
    for _ in range(3):
        p.sh(f"monkey -p {package} -c android.intent.category.LAUNCHER 1")
        time.sleep(5)
        # Or a question of Android about it.
        if re.search(rf"topResumedActivity=.*({re.escape(package)}|permissioncontroller)/", p.sh("dumpsys activity activities")):
            return
    print(f"  {package} does not come to the front")


# -- How each player is given the folder. It ends on its list of songs.

def pick():
    """In Android's file picker: DSM Audio, its folder Songs. Or all of it for the covers: folder.jpg of Songs is then within what is given."""
    p.wait("show roots|use this folder", 10)
    if not p.find("^Songs$"):
        p.tap("show roots")
        p.tap("^DSM Audio$")
    if PART != "cover":
        p.tap("^Songs$")
        p.wait("^Song 01", 15)
    p.describe("the folder in the picker")
    p.tap("use this folder")
    p.tap("^allow$")


def auxio():
    launch(PKG)
    p.tap("music sources")
    p.tap("add folder")
    pick()
    p.tap("^save$")


def symphony():
    launch(PKG)
    p.back()
    p.tap("add media folders through settings")
    p.tap("^media folders$")
    p.tap("^add folder$")
    pick()
    p.tap("^done$")
    p.back()


def mpv():
    launch(PKG)
    p.tap("open document tree")
    pick()


def fermata():
    launch(PKG)
    # Android Auto, then an update.
    p.tap("^ok$")
    if p.wait("^Update$", 4):
        p.tap("^cancel$")
    p.tap("#floating_button")
    p.tap("^content$")
    pick()
    p.wait("^Songs", 10)
    p.describe("the folder added")
    p.tap("^Songs")


def musicolet():
    for _ in range(3):
        launch(PKG)
        p.tap("#b_next")
        # Without this, it looks at the phone's own list of music too.
        p.tap("#iv_clear", 20)
        p.tap("#b_addFolder", 20)
        p.tap("internal storage", 20)
        # Android's picker, slow to be read the first time.
        p.wait("show roots", 60)
        pick()
        p.describe("musicolet folder added")
        if p.find("DSM Audio"):
            break
        p.sh(f"pm clear {PKG}")
    p.tap("#b_next")
    p.tap("#b_next")
    p.tap("^no thanks$", 20)
    musicolet_list()


def musicolet_list():
    """Its tab of folders shows a tree that stays empty here, although its library has the songs: a flat list shows them."""
    p.tap("^folders$", 20)
    p.tap("#iv_tabSettings2")
    p.tap("folder tab's structure")
    p.tap("^linear")
    p.back()
    p.tap("^Songs$")


def files():
    """For a player that takes no folder: one song, from Android's own file manager."""
    p.sh(f"am start -W -a android.intent.action.VIEW -t vnd.android.document/root -d content://{APP}.nas/root/nas")
    p.tap("^Songs$")


PLAYERS = {"org.oxycblt.auxio": auxio, "io.github.zyrouge.symphony": symphony, "is.xyz.mpv": mpv,
           "me.aap.fermata.auto.dear.google.why": fermata, "org.videolan.vlc": files, "in.krosbits.musicolet": musicolet}
BY_FILES = PLAYERS[PKG] is files


def song(n):
    node = None
    if n < 5:
        p.sh("input swipe 540 900 540 1900 200")
        time.sleep(1)
    for _ in range(3):
        node = p.find(f"^Song {n:02d}")
        if node and node.middle[1] < 1950:
            break
        # Below, it may be under the bar of the song that plays.
        p.sh("input swipe 540 1700 540 900 300")
        time.sleep(1)
    print(f"  song {n}: {node}")
    if node:
        p.touch(node, 0.5)
        if BY_FILES and p.wait("^open with|^just once$", 2):
            name = {"org.videolan.vlc": "^VLC", "is.xyz.mpv": "^mpv"}.get(PKG, ".")
            if p.find(name):
                p.tap(name, 2)
            if p.find("^just once$"):
                p.tap("^just once$", 2)
    return bool(node)


def to_list():
    """Back to where the songs are."""
    for _ in range(4):
        nodes = p.screen()
        if p.find("^Song 0[1-4]", nodes) and not p.find("^(just once|pause)$", nodes) and not p.find("#sb_seekBar", nodes):
            return
        if p.find("^Songs$"):
            p.tap("^Songs$", 1)
            continue
        if PLAYERS[PKG] is musicolet and p.find("^folders$"):
            p.tap("^folders$", 1)
            continue
        p.back()


def watch(seconds, until=lambda now: False):
    """What the player says while it plays: one entry per change of state or of song, or jump back."""
    told, last, start = [], None, time.time()
    while time.time() - start < seconds:
        now = p.playing(PKG) or ("no session", 0, None)
        title = (now[2] or "").split(",")[0]
        if last is None or (now[0], title) != last:
            told.append(f"{time.time() - start:.0f}s {now[0]} {title!r} at {(now[1] or 0) / 1000:.1f}s")
            last = (now[0], title)
        if until((now[0], now[1], title)):
            break
        time.sleep(0.4)
    return told, last


def command(key):
    p.sh(f"cmd media_session dispatch {key}")


def network(on, pause=True):
    nas("set?failure=" + ("none" if on else "down"))
    p.sh(f"cmd connectivity airplane-mode {'disable' if on else 'enable'}")
    # DSM Audio believes it after 10 s.
    if pause:
        time.sleep(8 if on else 13)


def settings(choice):
    """In DSM Audio: an empty cache, and the choice of 'When a song cannot be read'."""
    p.sh(f"am start -n {APP}/{APP}.app.MainActivity")
    time.sleep(2)
    p.tap("#tab_settings")
    p.tap("#cache_clear")
    clear = [n for n in p.screen() if n.id == "button1"]
    if clear:
        p.touch(clear[0])
    p.tap("#unread")
    p.tap("^" + re.escape(choice))
    print("  now", p.find("#unread"))
    # As after a scan: the start of each song is on the phone, its sound is not.
    p.tap("#tab_home")
    p.tap("#sync_action")
    end = time.time() + 60
    while p.find("#sync_action") and time.time() < end:
        time.sleep(1)
    print("  prepared:", [str(n) for n in p.screen() if n.id.startswith("sync_")])


def app_log(since):
    lines = p.sh(f"cat /data/data/{APP}/files/logs/*.txt").splitlines()
    return lines[since:], len(lines)


def told_by_app(lines):
    return sorted({m[0] for l in lines for m in [re.search(r"REFUSED|WITHOUT SOUND|answers END OF FILE|answers an ERROR", l)] if m})


def start_player():
    """The player on its list of songs."""
    if BY_FILES:
        files()
    else:
        launch(PKG)
        if PKG == "is.xyz.mpv":
            mpv()
    to_list()


# As the mobile data of the author's phone, measured 2027-01-01 (docs/plan.md, 4l): one part of 128 KB takes 0.12 s, 1.1 MB/s.
MOBILE, FAST = "delay_ms=80&kb_s=3500", "delay_ms=0&kb_s=0"


def begin(n, after):
    """Song n plays for some seconds on a network as slow as mobile data. Gives where the log of DSM Audio was before."""
    p.sh(f"am force-stop {PKG}")
    settings(CHOICES[0])
    start_player()
    nas(f"set?{MOBILE}")
    asked()
    _, mark = app_log(0)
    if not song(n) and n > 10:
        # In a folder of its own, for a player that shows folders.
        p.sh("input swipe 540 900 540 1900 200; sleep 0.5; input swipe 540 900 540 1900 200")
        for _ in range(3):
            if p.find("Long$"):
                break
            p.back()
        p.tap("Long$")
        song(n)
    watch(20, lambda now: now[0] == "PLAYING" and now[1] > after * 1000)
    return mark


def cut(n, after):
    """The network goes in the first seconds of song n: how much of it does the player get?"""
    mark = begin(n, after)
    since = p.listen(300)
    before, at = p.playing(PKG), p.sh("date +%T.%N")[:12]
    network(False, pause=False)
    # How far the player went: DSM Audio kept the song whole, or has nothing more to give.
    verdict = re.compile(rf"music_{n} is whole|music_{n}(?: read)?: block (\d+)(?:, attempt| not kept)|music_{n}, no network at (\d+) of")
    # Until the sound has ended for good. A long song that is whole is not heard to its end.
    def over(now):
        return p.quiet(since) > 8 or (n > 10 and time.time() - start > 30 and any(f"music_{n} is whole" in l for l in app_log(mark)[0]))

    start = time.time()
    told = watch(200 if n > 10 else 60, over)[0]
    result(f"heard, network cut {after} s after the start of song {n}", f"{p.heard(since)}; says {'; '.join(told)}; then {p.playing(PKG)}")
    p.describe(f"cut after {after} s, song {n}", nodes=False)
    # It closes the song: the app then tells how much was read.
    p.sh(f"am force-stop {PKG}")
    time.sleep(3)
    lines = [l for l in app_log(mark)[0] if re.search(rf"music_{n}\b(?! waited)|network:", l)]
    whole = any(f"music_{n} is whole" in l for l in lines)
    read = [int(m[1]) for l in lines for m in [re.search(rf"close music_{n}, (\d+) bytes read", l)] if m]
    # Several parts are asked for at once: the first one that is missing counts.
    missing = [int(m[1]) * 131072 if m[1] else int(m[2]) for l in lines for m in [verdict.search(l)] if m and (m[1] or m[2])]
    got = ("whole song kept" if whole else f"{max(read + [min(missing)]) / 40000:.0f} s of sound there" if missing
           else f"{max(read) / 40000:.0f} s of sound read" if read else "not known")
    def when(what):
        """Seconds of the day of the last line that says it."""
        times = [l[:12].split(":") for l in lines if what in l]
        return int(times[-1][0]) * 3600 + int(times[-1][1]) * 60 + float(times[-1][2]) if times else None

    lost, kept = when("network: lost"), when(f"music_{n} is whole")
    if kept and lost:
        got += f", {lost - kept:.1f} s before the network went"
    result(f"network cut {after} s after the start of song {n}", f"{got}; cut at {at}, was {before}, had {asked()}; " + "; ".join(told) + f"; then {p.playing(PKG)}")
    print("\n".join("APP " + l[:220] for l in lines[-25:]))
    nas(f"set?{FAST}")
    network(True)


def cuts():
    # Songs of 30 s without a cover, all of the same size.
    for n, after in ((1, 1), (5, 4), (8, 5), (10, 8)):
        cut(n, after)


def trouble(n, what, start, end, seconds, after=45):
    """The network has a trouble for some seconds, 5 s after the start of a long song: does the sound come back by itself? If not,
    does it after pause then play, as a person would try?"""
    mark = begin(n, 5)
    since = p.listen(300)
    before, at = p.playing(PKG), p.sh("date +%T")[:8]
    began = time.time()
    start()
    told = watch(seconds - (time.time() - began))[0]
    end()
    ended = p.clock() - since
    told += ["NETWORK FINE"] + watch(after)[0]
    result(f"heard, {what}", f"network fine again at {ended:.0f}s; {p.heard(since)}; listened from {at}, was {before}; says {'; '.join(told)}; then {p.playing(PKG)}")
    p.describe(what, nodes=False)
    if p.quiet(since) > 5:
        command("pause")
        time.sleep(1)
        again = p.listen(60)
        command("play")
        told = watch(15)[0]
        result(f"heard, {what}, after pause then play", f"{p.heard(again)}; says {'; '.join(told)}")
    p.sh(f"am force-stop {PKG}")
    time.sleep(2)
    lines = [l for l in app_log(mark)[0] if re.search(rf"music_{n}\b(?! waited)|network:", l)]
    print("\n".join("APP " + l[:200] for l in lines[-60:]))
    nas(f"set?failure=none&{FAST}")
    time.sleep(3)


# The two long songs in turn: a player opens its last one again when it starts, and would have it on the phone already.
def returns():
    for n, seconds in ((11, 25), (12, 10), (11, 60)):
        trouble(n, f"no network for {seconds} s", lambda: network(False, pause=False), lambda: network(True, pause=False), seconds)


def slow():
    """Without Android knowing: the NAS does not answer, or the parts come slowly, four at once. The song needs 40 KB each second."""
    for n, seconds in ((11, 25), (12, 10)):
        trouble(n, f"no answer for {seconds} s", lambda: nas("set?failure=silent"), lambda: nas("set?failure=none"), seconds)
    for n, speed in ((11, 15), (12, 9)):
        trouble(n, f"{4 * speed} KB/s for 60 s", lambda: nas(f"set?kb_s={speed}"), lambda: nas(f"set?{MOBILE}"), 60, 30)


def press(key, done):
    """How long the player takes to do it, by its media session."""
    start = time.time()
    command(key)
    while time.time() - start < 40:
        now = p.playing(PKG) or ("no session", 0, None)
        if done(now):
            return f"{key} done after {time.time() - start:.1f}s: {now}"
        time.sleep(0.3)
    return f"{key} NOT DONE in 40 s: {now}"


def waits():
    """While DSM Audio makes the player wait for a network that is gone: does the player still obey, and does it freeze?"""
    for n, what in ((12, "pause"), (11, "next")):
        mark = begin(n, 5)
        since = p.listen(200)
        network(False, pause=False)
        # Those that fall silent have been for 5 s; DSM Audio waits until 45 s.
        time.sleep(max(0, 21 - (p.clock() - since)))
        title = (p.playing(PKG) or (0, 0, ""))[2]
        told = [f"pressed at {p.clock() - since:.0f}s"]
        if what == "pause":
            told.append(press("pause", lambda now: now[0] not in ("PLAYING", "BUFFERING")))
            told.append(press("play", lambda now: now[0] in ("PLAYING", "BUFFERING")))
        else:
            told.append(press("next", lambda now: now[2] != title or now[0] != "PLAYING"))
        start = time.time()
        shown = p.find("^Song")
        told.append(f"screen read in {time.time() - start:.1f}s: {shown}")
        command("pause")
        time.sleep(8)
        frozen = p.sh("logcat -d | grep -E 'ANR in|Input dispatching timed out' | cut -c1-200")
        result(f"waiting, {what}", f"{'; '.join(told)}; heard {p.heard(since)}; frozen: {frozen or 'no'}")
        p.describe(f"waiting, {what}", nodes=False)
        p.sh(f"am force-stop {PKG}")
        time.sleep(2)
        lines = [l for l in app_log(mark)[0] if re.search(rf"music_{n}\b(?! waited)|network:|REFUSED", l)]
        print("\n".join("APP " + l[:200] for l in lines[-40:]))
        nas(f"set?{FAST}")
        network(True)


def offline(choice):
    """Airplane mode while a song plays, then a song that is not on the phone, then the network again."""
    p.sh(f"am force-stop {PKG}")
    settings(choice)
    if choice == CHOICES[1] and PLAYERS[PKG] in (auxio, symphony, musicolet):
        # Only for a song that the player has scanned: a new installation scans again. The others never scan.
        p.sh(f"pm clear {PKG}; for right in POST_NOTIFICATIONS READ_MEDIA_AUDIO; do pm grant {PKG} android.permission.$right; done")
        PLAYERS[PKG]()
        time.sleep(10)
        p.sh(f"am force-stop {PKG}")
    asked()
    start_player()
    _, mark = app_log(0)
    song(1)
    if PLAYERS[PKG] in (symphony, files, musicolet):
        # They read far ahead, then pause: DSM Audio keeps the song whole only when they read again. Then from its beginning.
        end = time.time() + 28
        while time.time() < end and not any("music_1 is whole" in l for l in app_log(mark)[0]):
            time.sleep(1)
        command("pause")
        to_list()
        song(1)
    watch(10, lambda now: now[0] == "PLAYING" and now[1] > 1500)
    time.sleep(3)
    before = p.playing(PKG)
    kept = asked()
    since = p.listen(150)
    network(False)
    told, last = watch(75)
    result(f"offline, {choice}", f"was {before}, had {kept}; " + "; ".join(told) + f"; then {p.playing(PKG)}")
    result(f"offline, heard, {choice}", p.heard(since))
    p.describe(f"offline {CHOICES.index(choice)}", nodes=False)
    # Songs chosen by hand, one of them surely absent.
    command("pause")
    to_list()
    if song(8):
        result(f"offline, song 8 chosen, {choice}", "; ".join(watch(15)[0]) + f"; then {p.playing(PKG)}")
        p.describe(f"offline {CHOICES.index(choice)} song 8")
    lines, _ = app_log(mark)
    result(f"offline, DSM Audio, {choice}", told_by_app(lines))
    print("\n".join("APP " + l[:200] for l in lines if "documents:" in l)[-9000:])
    command("pause")
    network(True)
    # Some stop working after a refusal: from here on, only whether the network is used again.
    if p.find("went horribly wrong"):
        result(f"crash, {choice}", "the player shows its own error screen")
        p.sh(f"am force-stop {PKG}")
        launch(PKG)
    to_list()
    # Not song 8: some open the last one again at the next start, and it must be absent then.
    song(7)
    result(f"network back, song 7, {choice}", "; ".join(watch(20, lambda now: now[0] == "PLAYING" and now[1] > 3000 and "7" in now[2])[0]))


def as_app(files):
    """Writes [files], by path within what DSM Audio keeps out of backups, while it is stopped. By the address of the NAS, as it does."""
    url = re.search(r">(https://[^<]+)<", p.sh(f"cat /data/data/{APP}/shared_prefs/login.xml"))[1].rstrip("/")
    home = f"/data/data/{APP}/no_backup"
    owner = p.sh(f"stat -c %U /data/data/{APP}").strip()
    p.sh(f"am force-stop {APP}")
    for path, content in files.items():
        target = f"{home}/{path.replace('NAS', short(url))}"
        with open("one", "wb") as f:
            f.write(content)
        p.adb("push", "one", "/data/local/tmp/one")
        p.sh(f"mkdir -p {target.rsplit('/', 1)[0]}; cp /data/local/tmp/one {target}")
    p.sh(f"chown -R {owner}:{owner} {home}; restorecon -R {home}")
    print("  written", p.sh(f"ls -l {home}/*/{short(url)} {home}/nas/{short(url)}/bare"))


def short(text):
    return hashlib.sha256(text.encode()).hexdigest()[:16]


BLUE = (0, 0, 255)


def image(color, side):
    """A PNG of one color."""
    part = lambda kind, data: struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    row = b"\0" + bytes(color) * side
    return b"\x89PNG\r\n\x1a\n" + part(b"IHDR", struct.pack(">IIBBBBB", side, side, 8, 2, 0, 0, 0)) + part(b"IDAT", zlib.compress(row * side)) + part(b"IEND", b"")


def found():
    """A cover found on the web for the folder Songs, in the list "Folders without a cover": nothing approved, nothing played. See BareFolders."""
    utf = lambda text: struct.pack(">H", len(text)) + text.encode()
    texts = lambda *those: b"".join(map(utf, those))
    told = struct.pack(">ii", 1, 1) + utf("/Songs") + struct.pack(">q", int(float(p.sh("date +%s")) * 1000)) + struct.pack(">i", 1)
    told += texts("/Songs", "Test album", "Test artist", "FOUND") + b"\0\1" + texts("no-such-album", "Another album", "Test artist", "1999")
    as_app({"nas/NAS/bare/list": told, f"nas/NAS/bare/{short('/Songs')}.image": image(BLUE, 250)})


def scan(kind):
    """Musicolet's own scan. The advanced one reads all the tags again."""
    # Its three dots have no name.
    p.sh("input tap 1012 2196")
    time.sleep(1)
    p.tap("^Scan$")
    if kind == "advanced":
        p.tap("#tv_advancedScan")
        p.tap("#cb_reloadTags")
    p.tap("#b_scanNow")
    time.sleep(15)
    p.describe(f"{kind} scan", nodes=False)


def cover():
    """The folder Songs has no cover, and songs 1, 5, 8 and 10 none inside them. One is found on the web after the scan, nobody approves it:
    who shows it, when? Musicolet must, in its list and while it plays: that is checked."""
    must = PLAYERS[PKG] is musicolet
    # In the list, left of the title. Where the cover is while a song plays.
    thumb = lambda n: (104, p.find(f"^Song {n:02d}$").middle[1])
    playing = (540, 700)

    def look(what, mark):
        """How many times it was opened since [mark], and the next mark."""
        lines, end = app_log(mark)
        asked = [l for l in lines if re.search(r"\.(jpe?g|png)|covers:", l)]
        opened = sum(f"covers: {PKG} opens the one of" in l and l.endswith("KB") for l in asked)
        result(f"folder.jpg, {what}", f"opened {opened} times")
        print("\n".join("APP " + l[:220] for l in asked[:12] + ["..."] + asked[-4:]))
        p.describe(what, nodes=False)
        return opened, end

    def plays(n, mark):
        to_list()
        song(n)
        time.sleep(6)
        opened, mark = look(f"song {n} plays", mark)
        if must:
            check(f"song {n} plays: the cover is opened", opened > 0)
            check(f"song {n} plays: the cover is shown", p.shows(playing, BLUE))
        return mark

    if must:
        # "Never" in a new installation.
        p.sh("input tap 1012 2196")
        time.sleep(1)
        for wanted in ("^Settings$", "^Song library and tags$", "^Use folder.jpg, cover.jpg etc files$", "^Always$"):
            p.tap(wanted)
        start_player()
        scan("advanced")
        start_player()
    opened, mark = look("scanned without a cover", 0)
    if must:
        check("no cover at first", opened == 0 and not p.shows(thumb(1), BLUE, 0))
    found()
    p.sh(f"am force-stop {PKG}")
    start_player()
    opened, mark = look("found on the web, new start", mark)
    if must:
        check("in the list: the cover is opened", opened > 0)
        for n in (1, 5):
            check(f"in the list: song {n} shows the cover", p.shows(thumb(n), BLUE))
        check("in the list: song 2 keeps its own", not p.shows(thumb(2), BLUE, 0))
    mark = plays(1, mark)
    plays(8, mark)
    if must:
        # As root, whatever the folder is named. In the list for the user, with what was found for it.
        bare = p.adb("shell", f"cat $(find /data/data/{APP}/no_backup/nas -path '*/bare/list')", text=False)
        print("  the list in DSM Audio:", bare)
        check("the folder still waits for a yes in DSM Audio", b"/Songs" in bare and b"FOUND" in bare)


def main():
    nas("set?failure=none" + ("&covers=none" if PART == "cover" else ""))
    for scale in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
        p.sh(f"settings put global {scale} 0")
    launch(APP)
    p.describe("DSM Audio")
    if p.find("#password"):
        sys.exit("DSM Audio is not logged in: see build/players/login.txt")
    asked()
    start = time.time()
    PLAYERS[PKG]()
    there = p.wait("^Song 01", 60)
    result("folder", "NO SONG SHOWN" if not there else "takes none: songs opened from Files" if BY_FILES else "opens")
    time.sleep(8)
    p.describe("the songs in the player")
    result("scan", f"{asked()}; first song shown {time.time() - start - 8:.0f} s after the start, taps included")
    lines, mark = app_log(0)
    print("\n".join("APP " + l[:220] for l in lines[-70:]))
    if not there:
        if PART == "cover":
            check("the songs are there", False)
        return

    if PART == "cover":
        return cover()
    since = p.listen(60)
    # Songs 3 then 4 have a cover inside them.
    song(3)
    told, last = watch(15, lambda now: now[0] == "PLAYING" and now[1] > 3000)
    result("play", "; ".join(told))
    result("sound", "Android has a started audio player" if p.sounding(PKG) else "no started audio player seen")
    p.describe("playing song 3", nodes=False)
    if last[0] == "no session":
        p.describe("no media session")
        print(p.sh("logcat -d | grep -E 'AndroidRuntime|FATAL|SecurityException' | tail -30"))
        return
    if PART in ("minimal", "basics", "everything"):
        # Is a pause heard too?
        command("pause")
        time.sleep(4)
        command("play")
        time.sleep(4)
    result("heard", p.heard(since))
    print(p.sh("logcat -d -s Ear:I | tail -12"))
    if PART == "minimal":
        return
    if PART == "cuts":
        return cuts()
    if PART == "long":
        cut(11, 5)
        return cut(12, 12)
    if PART == "returns":
        return returns()
    if PART == "waits":
        return waits()
    if PART == "slow":
        return slow()
    if PART in ("0", "1", "2", "3"):
        return offline(CHOICES[int(PART)])
    since = p.listen(90)
    command("next")
    result("next", "; ".join(watch(8)[0]))
    here = p.playing(PKG)
    title = (here and here[2] or "").split(",")[0]
    result("end of the song", "; ".join(watch(45, lambda now: now[2] not in ("", title) or now[0] in ("STOPPED", "no session"))[0]))
    time.sleep(2)
    print("AFTER", p.playing(PKG))
    result("next, then the end of the song, heard", p.heard(since))
    result("whole songs", asked())

    if PART == "basics":
        return
    cuts()
    cut(11, 5)
    cut(12, 12)
    for choice in CHOICES:
        offline(choice)


try:
    main()
finally:
    network(True)
    # Not those of uiautomator, which now and then stops on a screen that moves.
    print("CRASHES", p.sh(f"logcat -d -b crash | grep -A15 -E 'Process: ({PKG}|{APP})|>>> ({PKG}|{APP})' | tail -60"))
if FAILED:
    sys.exit("FAILED: " + "; ".join(FAILED))
