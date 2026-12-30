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
| `update.txt` | made by `build.sh`; the app (0.6+) compares itself with it on GitHub and updates itself, settings kept. Push it together with the APK. Test: `test/build_update_test.sh`, `test/t11_update.py` |
| `MainActivity` | screens, buttons, safety rules |

**Travel mode**: the robot's own hotspot, switched on from this app (never Unitree's app). Connecting writes `pair.key` + `pair.lock` next to the
service over SSH; while the lock is there the service accepts only signed packets (unsigned `sit` always works). Connecting in Home removes the lock.
Needs the service version with `Pairing` in `/opt/go2-policy`.
- "Turn on the robot's Wi-Fi" (at home, 0.5): copies `app/assets/robot_wifi.sh` to the robot and runs it: hotspot `Go2-XXXX`, 5 GHz channel 149, password made by the app
  (encrypted on the phone). The app joins, confirms and connects. No phone within 3 minutes: the robot returns to home Wi-Fi. Home out of reach: hotspot again.
- "Robot back to home Wi-Fi" does the reverse. The hotspot survives a restart of the robot.
- The app joins for itself only and rejoins after a loss; driving never restarts by itself. "Other hotspot ..." = type a name and password by hand.
- Tests: `test/wifi_script.sh` (the script, with stand-in commands), `test/t10_robot_wifi.py` (the buttons; APK from `test/build_test.sh`), `t6`, `t7`, `t8` (keyboard off: `ime disable`).
- First real use 2026-12-29 (0.5): worked, but the Wi-Fi dropped for a minute after each switch; fixed in 0.5.1 (KillMode=process), checked by `test/wifi_script.sh` with the real systemd.

Test without a robot: `test/fake_robot.py`, `test/fake_camera.sh` (both on 127.0.0.1 only) and the emulator, then
`test/t1.py` ... `t10_robot_wifi.py`. They tap fixed positions on a 2400 x 1080 screen. Emulator ports must be free (`-ports 5620,5621`, own adb server: `ANDROID_ADB_SERVER_PORT=5038 ADB_LOCAL_TRANSPORT_MAX_PORT=5554`): the GR00T simulations use 5581-5602. In the emulator the laptop is `10.0.2.2`, SSH port 2222.
