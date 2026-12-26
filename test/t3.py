from drive_test import *
import os, signal
sh("am force-stop com.go2phone"); subprocess.run(A[:-1] + ["root"], capture_output=True); time.sleep(3); subprocess.run(A[:-1] + ["wait-for-device"])
sh("am start -n com.go2phone/.MainActivity"); time.sleep(4); tap(1200, 358); time.sleep(4)
up()  # from the held sit
cam = int(subprocess.run(["pgrep", "-f", "tools/mtx/mediamtx"], capture_output=True, text=True).stdout.split()[0])
push(); time.sleep(1.5); os.kill(cam, signal.SIGSTOP); tc = time.time(); time.sleep(5); shot("j_camera_frozen"); t1 = time.time(); mark("thumb lifted, camera frozen"); ev("UP", 216, 740); time.sleep(1)
os.kill(cam, signal.SIGCONT); time.sleep(5); shot("k_camera_back")
open("test/out/map_off", "w"); push(); time.sleep(2.5); shot("l_map_died"); ev("UP", 216, 740); os.remove("test/out/map_off"); time.sleep(1); tap(*WALK); time.sleep(1.5)
IF = [i for i in ("wlan0", "eth0", "radio0") if i in sh("ip -br addr")]
for i in IF: print(i, sh(f"tc qdisc add dev {i} root netem loss 60% 2>&1").strip() or "60 % of outgoing packets dropped")
push(); time.sleep(2.5); mark("STOP with 60 % packet loss"); tap(*STOP); t0 = time.time(); time.sleep(6)
for i in IF: sh(f"tc qdisc del dev {i} root")
time.sleep(5); R = rec()
for n, t in marks: after(R, n, t)
m = (R["t"] > tc) & (R["t"] < t1); print(f"camera frozen for {t1-tc:.1f} s while driving: asked speed present in {100*(np.abs(R['raw_cmd'][m]).max(1) > .1).mean():.1f}% of control steps")
M = ["PASSIVE", "STAND_UP", "WALK", "DAMPING", "SIT"]; k = np.flatnonzero(np.diff(R["mode"]))
print("lossy STOP:", [(M[R["mode"][i + 1]], round(R["t"][i + 1] - t0, 2)) for i in k if R["t"][i] > t0], "end height", R["height"][-1].round(3))
