# Go2 Remote (Android)

Drives the Go2 with our own walking policy from a phone, and shows our LiDAR map, position and debug values.
All motion goes through our `go2-policy` service (UDP 9100, unitree-locomotion `deploy/robot/go2_policy_service.py`).

- `./build.sh` makes `Go2Remote.apk` (no Gradle; needs `tools/jdk` = JDK 17 and `tools/sdk` = Android SDK 34 + build-tools 35.0.1).
- `signing.keystore` is made on the first build. Keep it: updates must be signed with the same key. It is not in git.
- Library: JSch 2.28.10 (BSD licence) for SSH. Nothing else.

| File | Does |
|---|---|
| `PolicyLink` | UDP link: commands, drive, STOP, status |
| `MapFeed` | our map + pose (`go2_lidar_sidecar.py --stream`), the policy's height scan, link latency, over SSH |
| `MapView` | 3D view |
| `Camera` | robot camera, RTSP/TCP H.264, port 8551 |
| `RobotShell` | SSH with this phone's own key |
| `MainActivity` | screens, buttons, safety rules |

**Travel mode** (0.3, tested in the emulator only): phone on the robot's own hotspot (192.168.12.1). Connecting writes `pair.key` + `pair.lock` next to the
service over SSH; while the lock is there the service accepts only signed packets (unsigned `sit` always works). Connecting in Home removes the lock.
Needs the service version with `Pairing` in `/opt/go2-policy`. Test: `test/t6_travel.py`.
Since 0.4 the app joins the hotspot itself (name + password; Android asks once, then never again because `learnAp` stores the access point's address) and rejoins after
a loss; driving never restarts by itself. The password is kept only if ticked, encrypted. Test: `test/t7_join.py`, then `test/t8_join_drive.py` (keyboard off: `ime disable`).
Not tested: a hotspot with a password, a real phone, the robot's own hotspot.

Test without a robot: `test/fake_robot.py`, `test/fake_camera.sh` (both on 127.0.0.1 only) and the emulator, then
`test/t1.py` ... `t5.py`. They tap fixed positions on a 2400 x 1080 screen. Emulator ports must be free (`-ports 5620,5621`, own adb server: `ANDROID_ADB_SERVER_PORT=5038 ADB_LOCAL_TRANSPORT_MAX_PORT=5554`): the GR00T simulations use 5581-5602. In the emulator the laptop is `10.0.2.2`, SSH port 2222.
