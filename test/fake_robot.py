"""Local stand-in for the robot, for testing the phone app in the emulator. Listens on 127.0.0.1 ONLY (the emulator reaches it as
10.0.2.2) and executes nothing it receives: each command the app uses is recognised and answered by a fixed function here.

    tools/venv/bin/python test/fake_robot.py            SSH on 127.0.0.1:2222, throwaway password 'testpass'
  sidecar --stream   -> data/go2_lidar/walk3.npz through the REAL sidecar Core + pack_frame, in real time (test/replay_map.py)
  height-scan reader -> this laptop's /dev/shm/go2-height-scan, in the reader's own answer format
  systemctl start    -> the REAL go2_policy_service.py --sim with the LiDAR policy
Keeps the policy's height scan fresh (flat floor), as tests/service_lidar_sim.py does; pauses while test/out/map_off exists.
"""
import asyncio
import importlib.util
import os
import signal
import struct
import subprocess
import sys
import time

import asyncssh

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = f"{HERE}/out"
LOCO = os.path.expanduser("~/unitree-locomotion")
PY = os.path.expanduser("~/miniconda3/envs/unitree_isaaclab/bin/python")
SCAN = "/dev/shm/go2-height-scan"
os.makedirs(OUT, exist_ok=True)
keys, procs = set(), {}


def start_service():
    if procs.get("svc") and procs["svc"].poll() is None:
        return
    procs["svc"] = subprocess.Popen(
        [PY, f"{LOCO}/deploy/robot/go2_policy_service.py", "--sim", "--policy", f"{LOCO}/go2mimic/runs/nohit5/n_04.npz",
         "--log-dir", f"{OUT}/svc", "--max-vx", "0.5"], stdout=open(f"{OUT}/service.log", "a"), stderr=subprocess.STDOUT)


class Server(asyncssh.SSHServer):
    def begin_auth(self, user):
        return True

    def password_auth_supported(self):
        return True

    def validate_password(self, user, pw):
        return user == "root" and pw == "testpass"

    def public_key_auth_supported(self):
        return True

    def validate_public_key(self, user, key):
        return user == "root" and key.export_public_key().decode().split()[1] in keys


async def map_stream(p):
    q = await asyncio.create_subprocess_exec(PY, f"{HERE}/replay_map.py", stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    try:
        while d := await q.stdout.read(65536):
            p.stdout.write(d)
            await p.stdout.drain()
    finally:
        if q.returncode is None:
            q.kill()


async def scan_answers(p):
    while await p.stdin.readline():
        try:
            rec = open(SCAN, "rb").read(784).ljust(784, b"\0")
        except OSError:
            rec = bytes(784)
        p.stdout.write(b"GO2H" + struct.pack("<d", time.monotonic()) + rec)


async def handle(p):
    cmd = p.command or ""
    print(time.strftime("%T"), "asked:", repr(cmd[:100]), flush=True)
    code = 0
    try:
        if "sidecar.py --stream" in cmd:
            await map_stream(p)
        elif "go2-height-scan" in cmd:
            await scan_answers(p)
        elif "authorized_keys" in cmd and "ecdsa-sha2-nistp256 " in cmd:
            keys.add(cmd.split("ecdsa-sha2-nistp256 ")[1].split()[0])
        elif "authorized_keys" in cmd and "sed -i" in cmd:
            keys.clear()
        elif "systemctl start" in cmd:
            start_service()
        elif "ACTIVE" in cmd:
            p.stdout.write(b"policy_lidar.npz\ninactive inactive ")
        elif "journalctl" in cmd and os.path.exists(f"{OUT}/service.log"):
            p.stdout.write("".join(open(f"{OUT}/service.log").readlines()[-40:]).encode())
        else:
            p.stdout.write(b"the fake robot does not know this")
            code = 126
        p.exit(code)
    except (BrokenPipeError, ConnectionError, asyncssh.Error):
        pass


async def main():
    spec = importlib.util.spec_from_file_location("height_link", f"{LOCO}/source/go2_gym/go2_gym/height_link.py")
    H = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(H)
    await asyncssh.create_server(Server, "127.0.0.1", 2222, server_host_keys=[asyncssh.generate_private_key("ecdsa-sha2-nistp256")],
                                 process_factory=handle, encoding=None)
    print("fake robot up on 127.0.0.1:2222", flush=True)
    w = H.Writer()
    while True:
        if not os.path.exists(f"{OUT}/map_off"):
            w.put(H.FLAT, 0.93, time.monotonic())
        await asyncio.sleep(0.02)


signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
try:
    asyncio.run(main())
finally:
    if procs.get("svc"):
        procs["svc"].send_signal(signal.SIGINT)
