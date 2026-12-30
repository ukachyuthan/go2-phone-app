"""Tiny driver for the app in the emulator."""
import os, subprocess, sys, time
A = ["adb", "-s", os.environ.get("DEVICE", "127.0.0.1:5621")]
def sh(c): return subprocess.run(A + ["shell", c], capture_output=True, text=True).stdout
def tap(x, y): sh(f"input tap {x} {y}")
def shot(n): open(f"test/out/{n}.png", "wb").write(subprocess.run(A + ["exec-out", "screencap", "-p"], capture_output=True).stdout)
