from drive_test import *
import re
tap(2310, 1015); time.sleep(1.5); shot("t0")   # leave the screen of the last test (not ours: leaves at once)
tap(1200, 358); time.sleep(4); tap(*START); time.sleep(8); tap(*YES); time.sleep(3); up()
tap(2310, 1015); time.sleep(1); t0 = time.time(); tap(1186, 585); time.sleep(8); shot("q_left")
R = rec(); M = ["PASSIVE", "STAND_UP", "WALK", "DAMPING", "SIT"]; k = np.flatnonzero(np.diff(R["mode"]))
print("sit, then leave:", [(M[R["mode"][i + 1]], round(R["t"][i + 1] - t0, 2)) for i in k if R["t"][i] > t0], "end height", R["height"][-1].round(3))
tap(1200, 358); time.sleep(3); tap(2000, 1015); time.sleep(1); tap(325, 70); time.sleep(3); shot("u_share"); print("share sheet:", "ChooserActivity" in sh("dumpsys activity activities | grep -i topResumed")); sh("input keyevent BACK"); time.sleep(1); tap(1590, 70); tap(2310, 1015); time.sleep(1.5)
tap(1200, 790); time.sleep(3); shot("v_removed")
tap(1200, 358); time.sleep(4); tap(*WALK); shot("w_nokey")
