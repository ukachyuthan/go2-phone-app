from drive_test import *
# the service is still ours + standing in WALK from the last run: reconnect and take it from there
sh("ime disable x"); sh("am start -n com.go2phone/.MainActivity"); time.sleep(4); tap(1200, 358); time.sleep(4); shot("f_reconnect")
push(); time.sleep(2); mark("screen switched off while driving"); sh("input keyevent SLEEP"); time.sleep(3); sh("input keyevent WAKEUP"); sh("wm dismiss-keyguard"); time.sleep(3); ev("UP", 216, 740)
push(); time.sleep(2); mark("thumb lifted"); ev("UP", 216, 740); time.sleep(2)
push(); time.sleep(2); mark("WiFi + mobile data off while driving"); sh("svc wifi disable; svc data disable"); time.sleep(5); shot("g_nowifi"); ev("UP", 216, 740)
sh("svc wifi enable; svc data enable"); time.sleep(12); shot("h_wifi_back")
push(); time.sleep(2); mark("STOP while driving (thumb still down)"); tap(*STOP); t0 = time.time(); time.sleep(5); shot("i_stopped"); time.sleep(4)
R = rec()
for n, t in marks: after(R, n, t)
M = ["PASSIVE", "STAND_UP", "WALK", "DAMPING", "SIT"]; k = np.flatnonzero(np.diff(R["mode"])); 
print("mode changes:", [(M[R["mode"][i + 1]], round(R["t"][i + 1] - t0, 2)) for i in k[-3:]], "s after STOP; body height at the end", R["height"][-1].round(3))
