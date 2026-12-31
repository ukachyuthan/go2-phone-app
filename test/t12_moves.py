"""The buttons Go low / Look / Shake / Step in the app, against the real service in simulation (fake_robot.py with MOVES=1). The look / shake / step inputs do nothing in
this policy: it tests the buttons and the signal, NOT the moves. Reads the service's own recording. Pictures test/out/x_*.png"""
from t7_join import *
ok = []
def check(n, c): ok.append(bool(c)); print("PASS" if c else "FAIL", n, flush=True)
Q = []  # (name, moment, test): judged at the end, because the service writes its recording in pieces of 5 s
def at(n, f): Q.append((n, time.time(), f))
def judge():
    d = sorted(glob.glob("test/out/svc/*/"))[-1]; R = [np.load(f) for f in sorted(glob.glob(d + "part*.npz"))]
    R = {k: np.concatenate([r[k] for r in R]) for k in ("t", "mode", "cmd", "height", "low", "asked")}
    for n, t, f in Q:
        i = np.searchsorted(R["t"], t); r = {k: v[min(i, len(R["t"]) - 1)] for k, v in R.items()}
        check(f"{n} ({r['asked'] or '-'}, low {r['low']:.1f}, {r['height']:.2f} m, mode {r['mode']}, sideways {r['cmd'][1]:.2f})", i < len(R["t"]) and f(r))
Y, X = 0, []  # found from a picture: the row's buttons lie side by side between the sticks
def row():
    """centres of the 7 buttons: equal widths, found by their colours in the picture"""
    from PIL import Image
    im = np.asarray(Image.open("test/out/x_1.png").convert("RGB")).astype(int); blue = (np.abs(im - (0x2C, 0x6B, 0xA8)).max(2) < 12) | (np.abs(im - (0x1F, 0x8A, 0x7F)).max(2) < 12); blue[:, 1880:] = False; blue[:600] = False
    y = int(np.argmax(blue.sum(1))); r = blue[max(0, y - 25):y + 26].mean(0) > .3; e = np.flatnonzero(np.diff(np.r_[0, r.astype(int), 0])); s = [(a, b) for a, b in zip(e[::2], e[1::2])]
    m = [list(s[0])]
    for a, b in s[1:]:
        if a - m[-1][1] < 6: m[-1][1] = b
        else: m.append([a, b])
    ys = np.flatnonzero(blue[:, (m[0][0] + m[0][1]) // 2]); print("row at", y, m, flush=True); return int(ys.mean()), [(a + b) // 2 for a, b in m if b - a > 40]
sh("pm clear com.go2phone; am start -n com.go2phone/.MainActivity"); time.sleep(3); hit("Home Wi-Fi"); hit("Robot was reinstalled"); typ("address", "10.0.2.2"); typ("22", "2222"); hit("Robot root password"); sh("input text testpass"); time.sleep(1); hit("Set up this phone", 5)
hit("Connect", 6); tap(*START); time.sleep(9); tap(*YES); time.sleep(4); up(); shot("x_1"); Y, X = row(); check("seven buttons", len(X) == 7)
if len(X) != 7: raise SystemExit("FAILED")
b = lambda i: tap(X[i], Y)
none = lambda r: r["asked"] == "" and r["mode"] == 2
b(0); time.sleep(2); shot("x_2low"); at("Go low", lambda r: r["low"] < -.9 and r["height"] < .23); b(3); time.sleep(1); at("no shake while low", none)
b(0); time.sleep(2); at("Stand tall", lambda r: r["low"] == 0 and r["height"] > .26)
for i, n in ((1, "look 10"), (2, "look -10"), (3, "shake left"), (4, "shake right")):
    b(i); time.sleep(3.5); at(f"{n} is held", lambda r, n=n: r["asked"] == n); shot(f"x_3_{i}") if i in (1, 4) else None; b(i); time.sleep(1); at("End ends it", none)
b(4); time.sleep(2); at("shake", lambda r: r["asked"] == "shake right"); push(); time.sleep(1.5); at("the stick ends it", none); ev("UP", 216, 740); time.sleep(2); at("it does not come back", none)
b(5); time.sleep(2); ev("DOWN", 216, 870); ev("MOVE", 260, 870); ev("MOVE", 340, 870); time.sleep(2.5); shot("x_4step"); at("Step 1 while driving to the right", lambda r: r["asked"] == "cross 1" and r["cmd"][1] < -.08); ev("UP", 340, 870)
b(6); time.sleep(1); at("Step 2 replaces Step 1", lambda r: r["asked"] == "cross 2"); sh("input keyevent 3"); time.sleep(1.5); at("app left: the move ends", none); sh("am start -n com.go2phone/.MainActivity"); time.sleep(4); at("and stays ended", none)
b(3); time.sleep(2); at("shake again", lambda r: r["asked"] == "shake left"); sh("svc wifi disable; svc data disable"); time.sleep(2.5); at("Wi-Fi gone: the move ends, still standing", none); sh("svc wifi enable; svc data enable"); time.sleep(14); at("link back: it does not start again", none)
b(3); time.sleep(2); at("shake once more", lambda r: r["asked"] == "shake left"); tap(*STOP); time.sleep(8); at("STOP with a paw up sits down", lambda r: r["mode"] in (0, 3, 4) and r["height"] < .2); time.sleep(6)
tap(2155, 428); time.sleep(3); shot("x_5list"); tap(955, 703); time.sleep(5); shot("x_6"); check("Upgrade 4 in use (see x_6.png: no move buttons)", "up4" in open("test/out/bundle/robot/ACTIVE").read())
judge(); print("ALL PASS" if all(ok) else "FAILED")
