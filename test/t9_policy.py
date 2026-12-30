"""Choosing a policy in the app: list, switch while lying, walk with it, refused while up, r24. Pictures test/out/p_*.png"""
from t7_join import *
import json
ok = []
def check(n, c): ok.append(bool(c)); print("PASS" if c else "FAIL", n, flush=True)
act = lambda: open("test/out/bundle/robot/ACTIVE").read().strip()
POL = (2155, 428)
sh("am force-stop com.go2phone; am start -n com.go2phone/.MainActivity"); time.sleep(3); hit("Home Wi-Fi"); hit("Robot was reinstalled"); hit("Robot root password"); sh("input text testpass"); time.sleep(.5); hit("Set up this phone", 5)
typ("address", "10.0.2.2"); hit("Connect", 5); tap(*POL); time.sleep(9); shot("p_1list"); a0 = act()
print("in use:", a0)
tap(955, 480); time.sleep(3); shot("p_2up5"); check("switched to Upgrade 5 lying down", act() == "cand_up5_0900.npz"); tap(1390, 70); time.sleep(1)
tap(*START); time.sleep(1.5); tap(*YES); time.sleep(3); shot("p_2b"); up(); push(); time.sleep(2.5); ev("UP", 216, 740); time.sleep(1); R = rec(); check("Upgrade 5 walks", np.abs(R["cmd"][R["mode"] == 2]).max() > .1 and R["height"][R["mode"] == 2].min() > .2)
tap(*POL); time.sleep(1.5); shot("p_3refused"); check("no list while up", act() == "cand_up5_0900.npz")
tap(*SIT); time.sleep(6); tap(*POL); time.sleep(2); shot("p_4"); tap(955, 681); time.sleep(4); shot("p_5up4"); check("back to Upgrade 4 after Sit, motors still ours", act() == "cand_up4_0900.npz"); check("stayed down", rec()["height"][-1] < .2)
print("ALL PASS" if all(ok) else "FAILED")
