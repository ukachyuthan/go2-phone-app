"""A recorded walk (data/go2_lidar/walk3.npz) through the real sidecar code, written to stdout exactly as --stream does, in real time."""
import os
import sys
import time

LOCO = os.path.expanduser("~/unitree-locomotion")
sys.path[:0] = [f"{LOCO}/deploy/robot", f"{LOCO}/source/go2_gym"]
import go2_lidar_sidecar as S  # noqa: E402
import numpy as np  # noqa: E402

z = dict(np.load(f"{LOCO}/data/go2_lidar/walk3.npz").items())
L, C = "rt/lowstate|", "rt/utlidar/cloud|"
t, ct, st = z[L + "t"], z[C + "t"], z[C + "stamp"]
off = np.r_[0, np.cumsum(z[C + "len"])] // 32
raw = z[C + "raw"].reshape(-1, 32)[:, :12].copy().view("<f4").astype(float)
core, j, start = S.Core(), 0, time.time()
for i in range(len(t)):
    core.lowstate(int(z[L + "tick"][i]), z[L + "q"][i], z[L + "dq"][i], z[L + "tau"][i], z[L + "quat"][i], z[L + "gyro"][i], t[i])
    while j < len(ct) and ct[j] <= t[i]:
        core.cloud(raw[off[j]:off[j + 1]], st[j])
        time.sleep(max(0, (ct[j] - ct[0]) - (time.time() - start)))
        try:
            sys.stdout.buffer.write(S.pack_frame(core))
            sys.stdout.buffer.flush()
        except BrokenPipeError:
            sys.exit()
        j += 1
