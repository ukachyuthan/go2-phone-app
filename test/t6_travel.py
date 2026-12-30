"""Travel mode in the emulator: set up, connect in Travel, drive, thumb off, STOP, back Home. Pictures in test/out/v_*.png"""
import json, os, re, socket
from drive_test import *
B = [l for l in open("test/fake_robot.py")] and "test/out/bundle/robot"
def find(t):
    x = sh("uiautomator dump /sdcard/u.xml >/dev/null; cat /sdcard/u.xml")
    for n in re.findall(r"<node[^>]*>", x):
        if f'text="{t}' in n or f'content-desc="{t}' in n: a, b, c, d = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n).groups()); return (a + c) // 2, (b + d) // 2
    raise SystemExit(f"not on screen: {t}")
def hit(t, w=1.5): tap(*find(t)); time.sleep(w)
ok = []
def check(n, c): ok.append(bool(c)); print("PASS" if c else "FAIL", n, flush=True)
def plain(**m):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.settimeout(1); s.sendto(json.dumps(m).encode(), ("127.0.0.1", 9100))
    try: return json.loads(s.recv(8192))["type"]
    except (OSError, ValueError): return "nothing"
sh("pm clear com.go2phone; am start -n com.go2phone/.MainActivity"); time.sleep(3); hit("Home Wi-Fi"); hit("Robot was reinstalled"); a = find("address"); tap(*a); sh("input text 10.0.2.2"); tap(*find("22")); sh("input keyevent 123; input keyevent 67; input keyevent 67; input text 2222"); hit("Robot root password"); sh("input text testpass"); time.sleep(1.5); hit("Set up this phone", 5); shot("v_1")
hit("Travel (robot"); hit("Other hotspot"); a = find("Robot address") if "Robot address" in sh("cat /sdcard/u.xml") else find("address"); tap(*a); sh("input keyevent 123"); [sh("input keyevent 67") for _ in range(16)]; sh("input text 10.0.2.2"); time.sleep(1); shot("v_2")
hit("Connect", 6); check("robot locked", os.path.exists(f"{B}/pair.lock")); tap(*START); time.sleep(9); shot("v_3check"); check("an unpaired laptop gets no control", plain(cmd="hello") == "locked")
tap(1188, 850); time.sleep(3); up(); shot("v_4walk"); push(); time.sleep(3); shot("v_5drive"); mark("thumb lifted"); ev("UP", 216, 740); time.sleep(2)
push(); time.sleep(2); mark("Wi-Fi gone while driving"); sh("svc wifi disable; svc data disable"); time.sleep(4); shot("v_5b"); ev("UP", 216, 740); check("still standing without a link", rec()["mode"][-1] == 2); sh("svc wifi enable; svc data enable"); time.sleep(14)
open("test/out/soc", "w").write("14"); time.sleep(4); shot("v_5c"); os.remove("test/out/soc")
push(); time.sleep(2); mark("STOP while driving"); tap(*STOP); t0 = time.time(); time.sleep(7); shot("v_6stop"); time.sleep(3); R = rec()
for n, t in marks: after(R, n, t)
m = R["mode"] == 2; check("it walked, driven by signed packets", np.abs(R["raw_cmd"][m]).max() > .1 and np.abs(R["cmd"][m]).max() > .1); check("STOP sat it down", R["mode"][-1] in (0, 3, 4) and R["height"][-1] < .2)
tap(2311, 1015); time.sleep(2); shot("v_7"); hit("Home Wi-Fi"); hit("Connect", 6); shot("v_8home"); check("Home removes the lock", not os.path.exists(f"{B}/pair.lock")); check("unpaired laptop works again", plain(cmd="hello") == "status")
print("ALL PASS" if all(ok) else "FAILED")
