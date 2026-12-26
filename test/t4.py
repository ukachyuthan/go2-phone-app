from drive_test import *
import json, os, signal, socket, threading
sh("am start -n com.go2phone/.MainActivity"); time.sleep(4); tap(1200, 358); time.sleep(4)
for i in range(3):
    a = time.time(); shot(f"lat{i}"); print("screenshot asked at", time.strftime("%T", time.localtime(a)) + f"{a % 1:.3f}"[1:], "done after", round(time.time() - a, 2))
up(); tap(2155, 800); time.sleep(1.5); shot("m_cut_tap"); t0 = time.time(); sh("input swipe 2155 800 2155 800 900"); time.sleep(3); shot("n_cut_hold")
tap(2000, 1015); time.sleep(1); tap(955, 70); time.sleep(3); shot("o_log"); tap(1590, 70); time.sleep(.5)
time.sleep(2); up(); tap(2310, 1015); time.sleep(1); shot("p_leave"); tap(*YES); time.sleep(7); shot("q_left")
time.sleep(1); R = rec(); M = ["PASSIVE", "STAND_UP", "WALK", "DAMPING", "SIT"]; k = np.flatnonzero(np.diff(R["mode"]))
print("cut:", [(M[R["mode"][i + 1]], round(R["t"][i + 1] - t0, 2)) for i in k if R["t"][i] > t0], "end height", R["height"][-1].round(3))
# a robot that is standing under someone else's control
pid = int(subprocess.run(["pgrep", "-f", "go2_policy_service.py --sim"], capture_output=True, text=True).stdout.split()[0]); os.kill(pid, signal.SIGINT); time.sleep(7)
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.bind(("127.0.0.1", 9100)); s.settimeout(.1); got, st, run = [], dict(type="status", owner="unitree", mode=None, msg="fake: standing", lying=False, age_ms=3, soc=80, map=None, fault=None, policy="LiDAR policy"), [1]
def srv():
    peer = None
    while run:
        try: d, peer = s.recvfrom(4096); got.append(json.loads(d)["cmd"])
        except OSError: pass
        if peer: s.sendto(json.dumps(st).encode(), peer)
threading.Thread(target=srv).start()
tap(1200, 358); time.sleep(4); tap(*START); time.sleep(1); shot("r_refused"); print("standing robot, Start tapped -> commands the robot got:", sorted(set(got)))
st["lying"] = True; time.sleep(.5); tap(*START); time.sleep(1); st["lying"] = False; time.sleep(.5); tap(*YES); time.sleep(1); shot("s_got_up"); print("got up while the question was open, confirmed -> got:", sorted(set(got)))
run.clear(); time.sleep(.3); s.close()
