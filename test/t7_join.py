"""The app joins the "robot's hotspot" (the emulator's AndroidWifi) by itself in Travel mode. Phone must be set up first (as t6 does). Pictures test/out/w_*.png"""
import re
from drive_test import *
def dump(): return sh("uiautomator dump /sdcard/u.xml >/dev/null 2>&1; cat /sdcard/u.xml")
def find(t, x=None):
    for n in re.findall(r"<node[^>]*>", x or dump()):
        if f'text="{t}' in n or f'content-desc="{t}' in n or f'hint="{t}' in n: a, b, c, d = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n).groups()); return (a + c) // 2, (b + d) // 2
def hit(t, w=1.5):
    p = find(t)
    if not p: shot("w_missing"); raise SystemExit(f"not on screen: {t}\n" + " | ".join(re.findall(r'text="([^"]+)"', dump())))
    tap(*p); time.sleep(w)
def typ(t, s): hit(t); sh("input keyevent 123"); [sh("input keyevent 67") for _ in range(16)]; sh(f"input text {s}"); time.sleep(1)
log = lambda: sh("logcat -d -t 400 | grep -iE 'WifiNetworkFactory|go2phone' | tail -12")
if __name__ == "__main__":
    sh("am force-stop com.go2phone; am start -n com.go2phone/.MainActivity"); time.sleep(3); hit("Home Wi-Fi"); hit("Robot was reinstalled"); hit("Robot root password"); sh("input text testpass"); time.sleep(1.5); hit("Set up this phone", 5)
    hit("Travel (robot"); hit("Other hotspot"); find("AndroidWifi") or typ("Hotspot name", "AndroidWifi"); typ("address", "10.0.2.2"); shot("w_1"); hit("Connect", 7); shot("w_2"); print(re.findall(r'text="([^"]+)"', dump())[:12]); print(log())
