"""The app updates itself: old test APK -> damaged download refused -> real one installed, settings kept. Pictures test/out/u_*.png"""
from t7_join import *
ok = []
def check(n, c): ok.append(bool(c)); print("PASS" if c else "FAIL", n, flush=True)
def ver(): return re.search(r"versionName=(\S+)", sh("dumpsys package com.go2phone")).group(1)
def wait(t, s=25):
    e = time.time() + s
    while time.time() < e:
        if find(t): return True
        time.sleep(1)
U = "test/out/upd/update.txt"; good = open(U).read(); srv = subprocess.Popen([sys.executable, "-I", "-m", "http.server", "8099", "--bind", "127.0.0.1", "--directory", "test/out/upd"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
try:
    A0 = A[:-1]; subprocess.run(A0 + ["uninstall", "com.go2phone"], capture_output=True); subprocess.run(A0 + ["install", "test/out/old.apk"], capture_output=True, check=True); sh("appops set com.go2phone REQUEST_INSTALL_PACKAGES allow")
    open(U, "w").write(good[:-10] + "0000000000"[:9] + "\n"); sh("am start -n com.go2phone/.MainActivity"); time.sleep(3)
    check("finds the update by itself", wait("Update to test2")); shot("u_1"); typ("address", "10.9.8.7"); hit("Travel (robot"); hit("Home Wi-Fi")
    hit("Update to"); check("a damaged download is refused", wait("Did not work") and ver() == "test1"); shot("u_2")
    open(U, "w").write(good); sh("am force-stop com.go2phone; am start -n com.go2phone/.MainActivity"); check("offered again", wait("Update to test2")); hit("Update to")
    check("Android asks", wait("Update", 25) and wait("Do you want to update", 20)); shot("u_3"); hit("Update"); time.sleep(8); check("new version installed", ver() == "test2"); shot("u_4")
    sh("am start -n com.go2phone/.MainActivity"); check("settings kept", wait("10.9.8.7")); hit("Check for update", 4); check("says up to date", find("Up to date")); shot("u_5")
finally: srv.kill(); open(U, "w").write(good)
print("ALL PASS" if all(ok) else "FAILED")
