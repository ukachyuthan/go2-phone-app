"""After t7: allow, drive, lose the hotspot, rejoin without a question, leave, connect again without a question."""
from t7_join import *
from drive_test import marks
dlg = lambda: "temporary Wi" in dump()
ok = []
def check(n, c): ok.append(bool(c)); print("PASS" if c else "FAIL", n, flush=True)
def net(): return "Go2Remote" if "com.go2phone" in (re.search(r"Requesting package name: (\S+)", sh("cmd wifi status")) or [0, ""])[1] else "ordinary"
for _ in range(20):
    if 'text="AndroidWifi"' in dump() and dlg() or not dlg(): break
    time.sleep(1)
tap(1828, 750) if dlg() else None; time.sleep(12); shot("w_3"); check("joined for this app only", net() == "Go2Remote")
tap(*START); time.sleep(9); shot("w_4"); tap(1188, 850); time.sleep(3); up(); push(); time.sleep(2); mark("hotspot gone while driving"); sh("svc wifi disable"); time.sleep(4); ev("UP", 216, 740); shot("w_5"); check("stands without a link", rec()["mode"][-1] == 2)
sh("svc wifi enable"); t9 = time.time()
while net() != "Go2Remote" and time.time() - t9 < 40: time.sleep(.5)
print(f"joined again {time.time() - t9:.0f} s after the hotspot came back"); time.sleep(9); shot("w_6"); check("rejoined", net() == "Go2Remote"); push(); time.sleep(2.5); mark("STOP after rejoining"); tap(*STOP); time.sleep(8); shot("w_7"); R = rec()
for n, t in marks: after(R, n, t)
check("sat down", R["height"][-1] < .2); tap(2311, 1015); time.sleep(8); check("back on the ordinary Wi-Fi after Leave", net() == "ordinary")
hit("Other hotspot"); hit("Connect", 10); check("second time: no question", not dlg() and net() == "Go2Remote"); shot("w_8"); tap(2311, 1015); time.sleep(2); print("ALL PASS" if all(ok) else "FAILED")
