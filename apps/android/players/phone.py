# SPDX-FileCopyrightText: 2026 anderewrey
# SPDX-License-Identifier: LGPL-3.0-or-later
"""The phone as a person uses it: what is on the screen, where to tap, and what Android says is playing."""
import base64
import re
import shutil
import subprocess
import time
import xml.etree.ElementTree as ET


def adb(*args, timeout=60, text=True):
    return subprocess.run(["adb", *args], capture_output=True, text=text, timeout=timeout).stdout


def sh(command, timeout=60):
    return adb("shell", command, timeout=timeout)


class Node:
    def __init__(self, node):
        self.text = node.get("text") or ""
        self.about = node.get("content-desc") or ""
        self.id = (node.get("resource-id") or "").split("/")[-1]
        self.kind = (node.get("class") or "").split(".")[-1]
        self.package = node.get("package")
        self.clickable = node.get("clickable") == "true"
        self.checked = node.get("checked") == "true"
        self.box = list(map(int, re.findall(r"\d+", node.get("bounds"))))
        self.label = self.text or self.about

    @property
    def middle(self):
        x1, y1, x2, y2 = self.box
        return (x1 + x2) // 2, (y1 + y2) // 2

    def __str__(self):
        marks = ("*" if self.clickable else "") + ("[x]" if self.checked else "")
        return f"{marks}{self.kind}#{self.id} {self.label[:80]!r} {self.middle}"


def screen():
    """The nodes of the screen, from the top. An animation may refuse the reading for a while."""
    for _ in range(5):
        xml = sh("rm -f /sdcard/w.xml; uiautomator dump /sdcard/w.xml > /dev/null; cat /sdcard/w.xml")
        try:
            nodes = [Node(n) for n in ET.fromstring(xml).iter("node")]
            if nodes:
                return nodes
        except ET.ParseError:
            pass
        time.sleep(1)
    return []


def find(wanted, nodes=None):
    """The first node whose text, description or #id matches."""
    for n in screen() if nodes is None else nodes:
        if wanted.startswith("#"):
            if n.id == wanted[1:]:
                return n
        elif re.search(wanted, n.text, re.I) or re.search(wanted, n.about, re.I):
            return n
    return None


def wait(wanted, seconds=10):
    end = time.time() + seconds
    while True:
        node = find(wanted)
        if node or time.time() > end:
            return node


def touch(node, pause=0.4):
    """The next reading of the screen takes 2 s, enough for it to change: animations are off."""
    sh("input tap %d %d" % node.middle)
    time.sleep(pause)


def tap(wanted, seconds=10):
    node = wait(wanted, seconds)
    print(f"  tap {wanted!r}: {node or 'NOT THERE'}", flush=True)
    if node:
        touch(node)
    return node


def back():
    sh("input keyevent BACK")
    time.sleep(0.4)


def describe(title, nodes=True):
    """For the log, the only thing that comes back from a run: the nodes, and a small picture in base64. Without the nodes while
    a song plays: reading a screen that moves takes up to a minute."""
    print(f"--- {title}")
    for n in screen() if nodes else []:
        if n.label or n.clickable:
            print("   ", n)
    if not shutil.which("ffmpeg"):
        return
    png = adb("exec-out", "screencap", "-p", text=False)
    jpg = subprocess.run(["ffmpeg", "-loglevel", "error", "-i", "-", "-vf", "scale=270:-1", "-q:v", "9", "-f", "mjpeg", "-"],
                         input=png, capture_output=True).stdout
    print(f"PICTURE {title.replace(' ', '_')} {base64.b64encode(jpg).decode()}", flush=True)


def shows(at, color, seconds=10):
    """Whether the screen has about this color there, by the end of the wait. JPEG changes it a little."""
    end = time.time() + seconds
    while True:
        # Width, height, format, color space, then 4 bytes for each dot.
        raw = adb("exec-out", "screencap", text=False)
        width = int.from_bytes(raw[:4], "little")
        start = 16 + 4 * (at[1] * width + at[0])
        got = tuple(raw[start:start + 3])
        same = len(got) == 3 and all(abs(a - b) < 40 for a, b in zip(got, color))
        if same or time.time() > end:
            print(f"  color at {at}: {got}", flush=True)
            return same
        time.sleep(1)


def playing(package):
    """What the media session of the player says: (state, position in ms by now, title), or None without a session."""
    found = None
    uptime, _, sessions = sh("cat /proc/uptime; dumpsys media_session").partition("\n")
    for part in re.split(r"\n(?=\s+\S.* \S+/\S+.*\(userId=\d+\))", sessions):
        if f"package={package}\n" not in part.replace("\r", ""):
            continue
        state = re.search(r"state=PlaybackState \{state=(?:(\w+)\()?(\d+)\)?, position=(-?\d+).*?speed=([\d.]+), updated=(\d+)", part)
        title = re.search(r"metadata: ?size=\d+, description=(.*)", part)
        name = state and (state[1] or state[2])
        position = int(state[3]) if state else 0
        if name in ("PLAYING", "3"):
            # It only tells the position when it changes: the rest is the time since.
            position += int((float(uptime.split()[0]) * 1000 - int(state[5])) * float(state[4]))
        now = (name, position, title and title[1].strip())
        if found is None or now[0] in ("PLAYING", "3"):
            found = now
    return found


def sounding(package):
    """Whether Android has an audio player of this app that is started."""
    uid = re.search(rf"package:{re.escape(package)} uid:(\d+)", sh("pm list packages -U"))
    lines = [l for l in sh("dumpsys audio").splitlines() if "AudioPlaybackConfiguration piid" in l]
    return bool(uid) and any(f"u/pid:{uid[1]}/" in l and "state:started" in l for l in lines)


EAR = "io.github.anderewrey.dsmclient.testplayer"


def clock():
    return float(sh("date +%s.%N"))


def listen(seconds):
    """From now on, the test player hears what comes out of the phone. Gives the time of it, for `heard`."""
    now = clock()
    subprocess.Popen(["adb", "shell", f"content call --uri content://{EAR} --method hear --arg {seconds}"])
    return now


def changes(since):
    """What was heard: (seconds since then, tone or None for silence). The last one goes on."""
    told = []
    for line in sh("logcat -d -v epoch -s Ear:I").splitlines():
        m = re.match(r"\s*([\d.]+) .*Ear\s*: (?:tone (\d+)|(silence))", line)
        if m and float(m[1]) >= since:
            told.append((float(m[1]) - since, int(m[2]) if m[2] else None))
    return told


def deaf(since):
    """Whether the listening has ended, or never began."""
    last = sh("logcat -d -v epoch -s Ear:I").splitlines()[-1].split()
    return last[-1] == "stops" or float(last[0]) < since


def quiet(since):
    """For how long it has been silent after some sound, in seconds."""
    told = changes(since)
    if not any(tone for _, tone in told) or told[-1][1]:
        return 0
    return clock() - since - told[-1][0]


def heard(since):
    """In words: each stretch of a song without a jump, with its first and last second, and each silence. mock-nas gives the song
    the tone 3 + its number, then each second the tone 20 + its place, modulo 30."""
    told = changes(since)
    stretches, song = [], None
    for n, (at, tone) in enumerate(told):
        end = told[n + 1][0] if n + 1 < len(told) else clock() - since
        last = stretches[-1] if stretches else None
        if tone is None:
            stretches.append(["silence", None, None, at, end])
        elif tone < 20:
            song = f"song {tone - 3}"
            if last and last[0] == song:
                last[4] = end
            else:
                stretches.append([song, None, None, at, end])
        else:
            second = tone - 20
            if last and last[0] == song and (last[2] is None or (second - last[2]) % 30 <= 1):
                last[1] = second if last[1] is None else last[1]
                last[2], last[4] = second, end
            else:
                stretches.append([song or "a song", second, second, at, end])
    return ("LISTENING HAD STOPPED: " if deaf(since) else "") + ", ".join(f"{at:.1f}s {what}" + ("" if a is None else f" second {a} to {b}") + f" ({end - at:.1f} s)"
                     for what, a, b, at, end in stretches) or "NOTHING HEARD"
