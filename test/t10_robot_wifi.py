"""One button: robot's own Wi-Fi on -> join -> connect; Leave; Connect again; robot back home. Needs the APK built by test/build_test.sh:
the emulator's AndroidWifi has no password and its robot is 10.0.2.2, not 192.168.12.1. Pictures test/out/x_*.png"""
from t7_join import *
W = "test/out/wifi_asked"; ok = []
def check(n, c): ok.append(bool(c)); print("PASS" if c else "FAIL", n, flush=True)
def asked(): return open(W).read().split("\n")[:-1] if os.path.exists(W) else []
def seen(t): return open("test/out/fake.log").read().count(t)  # what the app asked the robot: the drive screen never stops redrawing, so it cannot be read
PAIR, HOME = "grep -q pair.lock", "asked: '{ rm -f /opt/go2-policy/pair.lock"
def leave(): tap(2311, 1015); time.sleep(3)
def until(f, s):
    t = time.time()
    while time.time() - t < s:
        if f(): return True
        time.sleep(1)
os.path.exists(W) and os.remove(W); p0, h0 = seen(PAIR), seen(HOME)
sh("pm clear com.go2phone; am start -n com.go2phone/.MainActivity"); time.sleep(3)
hit("Travel (robot"); shot("x_1"); hit("Turn on the robot"); check("not set up yet: it says what to do", find("First open Home")); hit("Connect"); check("Connect without a hotspot explains", find("First, at home"))
hit("Home Wi-Fi"); typ("address", "10.0.2.2"); hit("22"); sh("input keyevent 123; input keyevent 67; input keyevent 67; input text 2222"); hit("Robot root password"); sh("input text testpass"); time.sleep(1); hit("Set up this phone", 5)
hit("Travel (robot"); hit("Turn on the robot", 4); shot("x_2"); check("robot got the script and a 20-letter password", asked()[:1] == ["travel pw20 script1"]); print(asked())
hit("Connect"); check("no second action while switching", find("Turn on the robot"))
until(lambda: "temporary Wi" in dump(), 40); shot("x_3"); tap(1828, 750); check("robot told that a phone arrived", until(lambda: "confirmed" in asked(), 30)); time.sleep(6); shot("x_4"); check("connected by itself, in Travel", seen(PAIR) == p0 + 1)
leave(); shot("x_5"); check("shows the robot's Wi-Fi name", find("Connect to AndroidWifi")); hit("Connect to", 12); shot("x_5b"); check("connects again without a question", seen(PAIR) == p0 + 2); leave()
hit("Robot back to home", 14); shot("x_6"); check("robot told to go home", asked()[-1:] == ["home script1"]); check("app is on the Home page", find("The robot is going back"))
hit("Connect", 6); shot("x_7"); check("connects at home, not in Travel", seen(HOME) == h0 + 1 and seen(PAIR) == p0 + 2); leave(); hit("2222"); sh("input keyevent 123; input keyevent 67; input text 3"); hit("Connect", 5); tap(*START); time.sleep(4); shot("x_8"); print("ALL PASS" if all(ok) else "FAILED")
