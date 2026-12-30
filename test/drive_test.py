"""Drives the app's real UI in the emulator against go2_policy_service.py --sim and checks the service's own 50 Hz recording."""
import glob, os, subprocess, sys, time, numpy as np
A = ["adb", "-s", os.environ.get("DEVICE", "127.0.0.1:5621"), "shell"]
def sh(c): return subprocess.run(A + [c], capture_output=True, text=True).stdout
def tap(x, y): sh(f"input tap {x} {y}")
def ev(k, x, y): sh(f"input motionevent {k} {x} {y}")
def shot(n): open(f"test/out/{n}.png", "wb").write(subprocess.run(A[:-1] + ["exec-out", "screencap", "-p"], capture_output=True).stdout)
START, STAND, WALK, SIT, STOP, YES = (2038, 545), (2272, 545), (2038, 680), (2272, 680), (2155, 245), (1186, 660)
FWD = [("DOWN", 216, 870), ("MOVE", 216, 800), ("MOVE", 216, 740)]
marks = []
def mark(n): marks.append((n, time.time()))
def push():
    for e in FWD: ev(*e)
def up(): tap(*STAND); time.sleep(.6); tap(*YES); time.sleep(6); tap(*WALK); time.sleep(1.5)
def rec():
    d = sorted(glob.glob("test/out/svc/*/"))[-1]; R = [np.load(f) for f in sorted(glob.glob(d + "part*.npz"))]
    return {k: np.concatenate([r[k] for r in R]) for k in ("t", "mode", "raw_cmd", "cmd", "height")}
def after(R, name, t0):
    """time from the mark until the asked-for speed is zero for good"""
    m = (R["t"] > t0 - 1) & (R["t"] < t0 + 1.8); T, c = R["t"][m], np.abs(R["raw_cmd"][m]).max(1)
    last = T[c > 1e-3].max() if (c > 1e-3).any() else float("nan")
    print(f"{name:42s} asked speed before {c[T < t0].max():.2f}  zero {1e3 * (last - t0):+.0f} ms after the event", flush=True)
