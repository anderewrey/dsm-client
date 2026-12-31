# SPDX-FileCopyrightText: 2026 anderewrey
# SPDX-License-Identifier: LGPL-3.0-or-later
"""Temporary: can a real player be driven in the emulator? python3 drive.py <package>"""
import re, subprocess, sys, time
import xml.etree.ElementTree as ET

pkg = sys.argv[1]


def sh(*a):
    return subprocess.run(["adb", "shell", *a], capture_output=True, text=True, timeout=60).stdout


def screen():
    for _ in range(4):
        sh("rm -f /sdcard/w.xml; uiautomator dump /sdcard/w.xml")
        try:
            nodes = list(ET.fromstring(sh("cat /sdcard/w.xml")).iter("node"))
            if nodes:
                return nodes
        except ET.ParseError:
            time.sleep(1)
    return []


def label(n):
    return n.get("text") or n.get("content-desc") or ""


def tap(n):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
    print("  TAP", label(n), flush=True)
    sh("input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
    time.sleep(2)


def state(what):
    s = sh("dumpsys media_session")
    ses = [m for m in re.findall(r"package=(\S+)|state=PlaybackState \{state=(\w+)\(?(\d*)\)?, position=(\d+)|metadata: (.*)", s)]
    print("STATE", what, [tuple(x for x in m if x) for m in ses][:8])
    pl = sh("dumpsys audio | grep -A12 'players:'")
    print("AUDIO", *[l.strip() for l in pl.splitlines() if "type:" in l][-4:], sep="\n   ", flush=True)


VIEW = pkg in ("org.videolan.vlc", "is.xyz.mpv")
if VIEW:
    print(sh("am", "start", "-W", "-a", "android.intent.action.VIEW", "-t", "audio/mpeg", "--grant-read-uri-permission", "-p", pkg,
             "-d", "content://com.android.externalstorage.documents/document/primary%3AMusic%2FTests%2FA.mp3"))
    time.sleep(6)
    print("SCREEN", " | ".join(label(n) for n in screen() if label(n))[:600])
    state("after opening A.mp3 by its address")
    print("FD", sh("ls -l /proc/$(pidof " + pkg + ")/fd | grep -iE 'mp3|fuse'")[:300])
    sh("cmd media_session dispatch pause"); time.sleep(2); state("after pause")
    sh("am force-stop " + pkg)
sh("monkey", "-p", pkg, "-c", "android.intent.category.LAUNCHER", "1")
time.sleep(6)
WANT = [r"use this folder", r"^allow$", r"^tests$", r"^music$", r"^(add|new) .*(folder|location|source)|^(select|choose|pick|add)( a| music| media)* folders?|grant|^add$|^load music|^media folders?$",
        r"^(let.s|get started|continue|next|done|ok|save|close|start|got it|finish)", r"^shuffle|^play$|play all|song (one|a)$"]
seen = {}
for step in range(8 if VIEW else 22):
    nodes = screen()
    front = nodes[0].get("package") if nodes else "?"
    texts = [label(n) for n in nodes if label(n)]
    print(f"[{step}] {front}: {' | '.join(texts)[:600]}", flush=True)
    if any("song" in t.lower() and "test" not in t.lower() for t in texts) and front == pkg:
        hit = [n for n in nodes if re.search(r"^song a", label(n), re.I)]
        if hit:
            tap(hit[0])
            break
    for w in WANT:
        hit = [n for n in nodes if re.search(w, label(n), re.I) and seen.get((front, label(n)), 0) < 2]
        if hit:
            seen[(front, label(hit[0]))] = seen.get((front, label(hit[0])), 0) + 1
            tap(hit[0])
            break
    else:
        roots = [n for n in nodes if "show roots" in label(n).lower()]
        time.sleep(3)
        if roots:
            tap(roots[0])
time.sleep(4)
state("after tap on Song A")
sh("cmd media_session dispatch next"); time.sleep(4); state("after next")
print("waiting for the end of a song"); time.sleep(22); state("after its end")
sh("cmd media_session dispatch pause"); time.sleep(2); state("after pause")
print("LAST", " | ".join(label(n) for n in screen() if label(n))[:600])
