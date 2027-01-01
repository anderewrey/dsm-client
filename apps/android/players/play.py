# SPDX-FileCopyrightText: 2026 anderewrey
# SPDX-License-Identifier: LGPL-3.0-or-later
"""Plays one scenario with a real player on DSM Audio, as a person would, and tells what happened.

python3 play.py <package> <url of mock-nas>: run.sh does the rest. Nothing is a pass or a failure here: players differ, and the
lines RESULT say how.
"""
import json
import re
import ssl
import sys
import time
import urllib.request

import phone as p

APP = "io.github.anderewrey.dsmclient"
PKG, NAS = sys.argv[1], sys.argv[2]
CHOICES = ["Refuse to open it", "Open it without its sound", "Play its start, then end of file", "Play its start, then read error"]


def result(what, value):
    print(f"RESULT {PKG} | {what} | {value}", flush=True)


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
    """In Android's file picker: DSM Audio, its folder Songs."""
    p.wait("show roots|use this folder", 10)
    if not p.find("^Songs$"):
        p.tap("show roots")
        p.tap("^DSM Audio$")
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
    launch(PKG)
    p.tap("#b_next")
    # Without this, it looks at the phone's own list of music too.
    p.tap("#iv_clear")
    p.describe("musicolet folders")
    p.tap("#b_addFolder")
    # A sheet from the bottom, longer than what it shows.
    p.sh("input swipe 540 2000 540 900 300")
    time.sleep(1)
    p.describe("musicolet storages")
    for wanted in ("^other|^another|browse|document|provider|cloud|^add", "internal storage"):
        if p.wait("show roots|use this folder", 1):
            break
        p.tap(wanted, 2)
        p.describe("musicolet after the storage")
    pick()
    p.describe("musicolet folder added")
    p.tap("#b_next")
    p.tap("#b_next")
    p.tap("^no thanks$")
    time.sleep(10)
    # Its first list stays empty although it has read the songs: again after a new start, then after a new scan.
    for step in range(4):
        p.tap("^folders$")
        p.describe(f"musicolet folders {step}")
        if p.find("^Songs"):
            p.tap("^Songs")
        if p.wait("^Song 01", 3):
            return
        if step == 0:
            p.sh(f"am force-stop {PKG}")
            launch(PKG)
            continue
        p.tap("#iv_tabSettings2" if step == 2 else "#mi_main_menu")
        p.describe(f"musicolet menu {step}")
        p.tap("scan|refresh|update")
        p.describe(f"musicolet scan {step}")
        p.tap("^(ok|scan|start|done|full.*|quick.*)$", 2)
        time.sleep(8)
        p.describe(f"musicolet after the scan {step}")
        launch(PKG)
    print(p.sh(f"logcat -d --pid=$(pidof {PKG}) | tail -60"))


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
        if node:
            break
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
        if p.find("^Song 0[1-4]") and not p.find("^(just once|pause)$"):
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


def cut_early():
    """The network goes in the first seconds of a song of 30 s: does it play to its end?"""
    for n, after in ((2, 1), (6, 4), (9, 8)):
        p.sh(f"am force-stop {PKG}")
        settings(CHOICES[0])
        asked()
        launch(PKG)
        to_list()
        _, mark = app_log(0)
        song(n)
        watch(15, lambda now: now[0] == "PLAYING" and now[1] > after * 1000)
        before = p.playing(PKG)
        network(False, pause=False)
        told = watch(50, lambda now: now[0] in ("STOPPED", "no session"))[0]
        lines, _ = app_log(mark)
        result(f"network cut {after} s after the start of song {n}", f"was {before}, had {asked()}; " + "; ".join(told) + f"; then {p.playing(PKG)}")
        print("\n".join("APP " + l[:220] for l in lines[-25:]))
        command("pause")
        network(True)


def main():
    nas("set?failure=none")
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
        return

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
    command("next")
    result("next", "; ".join(watch(8)[0]))
    here = p.playing(PKG)
    title = (here and here[2] or "").split(",")[0]
    result("end of the song", "; ".join(watch(45, lambda now: now[2] not in ("", title) or now[0] in ("STOPPED", "no session"))[0]))
    time.sleep(2)
    print("AFTER", p.playing(PKG))
    result("whole songs", asked())

    if PLAYERS[PKG] is musicolet:
        cut_early()
    for choice in CHOICES:
        p.sh(f"am force-stop {PKG}")
        settings(choice)
        if choice == CHOICES[1] and PLAYERS[PKG] in (auxio, symphony, musicolet):
            # Only for a song that the player has scanned: a new installation scans again. The others never scan.
            p.sh(f"pm clear {PKG}; for right in POST_NOTIFICATIONS READ_MEDIA_AUDIO; do pm grant {PKG} android.permission.$right; done")
            PLAYERS[PKG]()
            time.sleep(10)
            p.sh(f"am force-stop {PKG}")
        asked()
        if BY_FILES:
            files()
        else:
            launch(PKG)
            if PKG == "is.xyz.mpv":
                mpv()
        to_list()
        _, mark = app_log(0)
        song(1)
        if PLAYERS[PKG] in (symphony, files):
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
        network(False)
        told, last = watch(75)
        result(f"offline, {choice}", f"was {before}, had {kept}; " + "; ".join(told) + f"; then {p.playing(PKG)}")
        p.describe(f"offline {CHOICES.index(choice)}", nodes=False)
        # Songs chosen by hand, one of them surely absent.
        command("pause")
        to_list()
        if song(8):
            result(f"offline, song 8 chosen, {choice}", "; ".join(watch(15)[0]) + f"; then {p.playing(PKG)}")
            p.describe(f"offline {CHOICES.index(choice)} song 8")
        lines, _ = app_log(mark)
        result(f"offline, DSM Audio, {choice}", told_by_app(lines))
        print("\n".join("APP " + l[:200] for l in lines if "documents:" in l)[-5000:])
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


try:
    main()
finally:
    network(True)
    # Not those of uiautomator, which now and then stops on a screen that moves.
    print("CRASHES", p.sh(f"logcat -d -b crash | grep -A15 -E 'Process: ({PKG}|{APP})|>>> ({PKG}|{APP})' | tail -60"))
