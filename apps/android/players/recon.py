# Temporary: looks at the screens of a player, to write its driver. python3 recon.py <package>
import sys, time
import phone as p

pkg = sys.argv[1]
print(p.sh("pm list packages | grep -iE 'fermata|aap'"))
PLAN = {
    "org.videolan.vlc": ["skip", "?", "^browse$", "?", "^more$", "?"],
    "me.aap.fermata": ["?", "agree|accept|^ok$|allow|continue", "?", "folders", "?", "^add|\\+", "?"],
}[pkg]
if "fermata" in pkg:
    pkg = p.sh("pm list packages | grep -i fermata").strip().split(":")[-1]
print(p.sh("getprop ro.product.cpu.abilist"))
p.sh(f"monkey -p {pkg} -c android.intent.category.LAUNCHER 1")
time.sleep(8)
for i, s in enumerate(PLAN):
    if s == "?":
        p.describe(f"{pkg} {i} after {PLAN[i-1] if i else 'start'}")
    else:
        p.tap(s, 5)
