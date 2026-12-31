# Temporary: looks at the screens of a player, to write its driver. python3 recon.py <package>
import sys, time
import phone as p

pkg = sys.argv[1]
PLAN = {
    "org.oxycblt.auxio": ["?", "music sources|music folders|load music|grant|start|get started", "?", "^add|new folder|^new$|\\+", "?"],
    "io.github.zyrouge.symphony": ["<", "?", "more|options|menu", "?", "settings", "?", "groove|library", "?", "folders", "?"],
    "org.videolan.vlc": ["skip", "?", "browse", "?", "^more$", "?", "settings", "?"],
    "is.xyz.mpv": ["open document tree", "?"],
}[pkg]
PICKER = ["show roots", "?", "sdk_gphone|pixel|emulator|internal", "?", "^music$", "^tests$", "?", "use this folder", "^allow$", "?"]


def go(steps):
    for i, s in enumerate(steps):
        if s == "?":
            p.describe(f"{pkg} {i} after {steps[i-1] if i else 'start'}")
        elif s == "<":
            p.back()
        else:
            p.tap(s, 6)


p.sh(f"monkey -p {pkg} -c android.intent.category.LAUNCHER 1")
time.sleep(8)
go(PLAN)
if any(n.package and "documentsui" in n.package for n in p.screen()):
    go(PICKER)
    time.sleep(6)
    p.describe("after the picker, later")
    for t in ("song one|^one", ):
        if p.tap(t, 5):
            time.sleep(5)
            p.describe("after the song")
            print("PLAYING", p.playing(pkg), p.sounding(pkg))
# The way of the Files app: it gives the right to read, as for a person.
p.sh("am force-stop " + pkg)
print(p.sh("am start -W -a android.intent.action.VIEW -t vnd.android.document/root -d content://com.android.externalstorage.documents/root/primary"))
time.sleep(4)
for s in ("^music$", "^tests$"):
    p.tap(s, 6)
p.describe("Files, folder")
p.tap("one.mp3", 6)
time.sleep(3)
p.describe("Files, after the song")
print("PLAYING", p.playing(pkg), p.sounding(pkg))
print(p.sh("dumpsys media_session | grep -A25 'Sessions Stack'"))
