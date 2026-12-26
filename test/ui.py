"""Tiny driver for the app in the emulator."""
import subprocess, sys, time
A = ["adb", "-s", "emulator-5580"]
def sh(c): return subprocess.run(A + ["shell", c], capture_output=True, text=True).stdout
def tap(x, y): sh(f"input tap {x} {y}")
def shot(n): open(f"test/out/{n}.png", "wb").write(subprocess.run(A + ["exec-out", "screencap", "-p"], capture_output=True).stdout)
