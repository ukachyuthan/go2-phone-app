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

Test without a robot: `test/fake_robot.py`, `test/fake_camera.sh` (both on 127.0.0.1 only) and the emulator, then
`test/t1.py` ... `t5.py`. They tap fixed positions on a 2400 x 1080 screen. In the emulator the laptop is `10.0.2.2`, SSH port 2222.
