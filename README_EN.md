# letianpai-auto-docking

[![Android Build & Test](https://github.com/shjborage/letianpai-auto-docking/actions/workflows/build.yml/badge.svg)](https://github.com/shjborage/letianpai-auto-docking/actions/workflows/build.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-green.svg)](./LICENSE)

**English** | [简体中文](./README.md) | [Releases / Download APK](https://github.com/shjborage/letianpai-auto-docking/releases)

An open-source, fully autonomous wireless auto-docking system for the **Letianpai Desktop Robot (Rux / AAD2C)** on stock Android 11 (Kotlin + C++ JNI).

No AprilTag stickers, no custom ROM, and no root required. It directly detects the official matte-black Energy Station (`🏠⚡`) icon via Camera2, fuses IR beacon centerline crossing, 50Hz QMI8658 gyro heading control, and 4-corner foot optical sensors to autonomously wake on low battery, align, turn 180°, climb onto the wireless pad, verify charging, and exit back to the stock launcher.

---

## Key Features

- **Sticker-Free Integer Vision (50–70 FPS)**: Direct Camera2 640×480 Y-plane detection of the official `🏠⚡` icon in 14–22ms/frame with zero external CV libraries.
- **Zero-Root Polite Serial Handoff**: Borrows `/dev/ttyS5` via `ILetianpaiService` Binder (`close_mcu` / `open_mcu`) and automatically returns it on `onStop()` or 3 seconds after `DOCKED`, preserving all stock pet behaviors, voice assistant, and dancing.
- **Closed-Loop Sensor-Driven Docking**:
  - **IR Centerline Homing**: Crosses the physical `IR 2 ↔ 3` boundary to cancel off-axis placement;
  - **50Hz Gyro Heading Control**: Two-stage 180° turnaround and closed-loop yaw correction via QMI8658 `AT+AG,1` (avoiding firmware `AT+FiAGW` drift);
  - **4-Corner Optical Pad Sensor (`[LA, LF, RF, RA]`)**: Smooth flat-desk back-in → high-lift climb (`ACT_64`) → symmetric single-side unhook & lateral straddle recovery → coil sweet-spot micro-search;
  - **1-Tap `CAL` Button**: On-screen static calibration of your charging pad's optical fingerprint, with automatic dark-desk fallback.
- **Hardware Safety Interlocks**: Forces `AT+FunCtr,5,1` (foot cliff + ToF power ON), with live cliff retreat, dangling pause, fall-down stop, and head-touch E-STOP.
- **Unattended Background Auto-Trigger**:
  - `AutoDockMonitorService` foreground daemon + `BOOT_COMPLETED` auto-start + Android 11 background wake (`SYSTEM_ALERT_WINDOW` + full-screen intent fallback);
  - Default rules (when unplugged, 15-min cooldown, silent while charging):
    - **Low Battery**: `≤ 35%`
    - **Night Standby**: `23:00–07:00`, unplugged ≥ 15 min, `< 70%`
    - **Daytime Idle**: unplugged ≥ 45 min, `< 60%`
  - Auto-exits 3s after 2s confirmed wireless charging to cut camera/servo draw (achieves ~`+18%/hr` net powered-on wireless charge even on a standard **5V/2A** charger).

---

## Quick Start

> **Prerequisite**: Turn **OFF** the official stock "Auto-Dock Beta" feature in the companion phone app so it does not compete for `/dev/ttyS5`.

```bash
# 1. Build & install (Android SDK 34, NDK 27.1, CMake 3.22)
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk

# 2. Grant runtime + background wake permissions
adb shell pm grant com.ltp.autodocking android.permission.CAMERA
adb shell pm grant com.ltp.autodocking android.permission.WRITE_EXTERNAL_STORAGE
adb shell pm grant com.ltp.autodocking android.permission.READ_EXTERNAL_STORAGE
adb shell appops set com.ltp.autodocking SYSTEM_ALERT_WINDOW allow
```

3. Open **LTP AutoDock** once on the robot to exit Android's first-install stopped state (confirm `AUTO:ON` is green).
4. Place the robot squarely on the wireless charging pad (charging active) and tap **`CAL`** on the bottom-right to save your unit's optical pad fingerprint.
5. Unplug USB, place the robot 15–25cm in front of the Energy Station, and tap **`DOCK`**.

---

## ADB Tuning & Diagnostics

```bash
# Trigger docking with 5s countdown
adb shell am start -n com.ltp.autodocking/.MainActivity --es cmd dock --ei delay 5

# Optional: tune post-180° lateral compensation (default -2; 0=off, negative=crab left, positive=crab right)
adb shell am start -n com.ltp.autodocking/.MainActivity --es cmd set_cal --ei turn_crab -2

# Static pad fingerprint calibration (same as tapping CAL)
adb shell am start -n com.ltp.autodocking/.MainActivity --es cmd cal_pad

# Test unattended background wake from stock launcher
adb shell am start-foreground-service -n com.ltp.autodocking/.AutoDockMonitorService -a com.ltp.autodocking.ACTION_TRIGGER_DOCK

# Pull session log
adb pull /sdcard/Android/data/com.ltp.autodocking/files/logs/autodock_session.log
```

See [docs/mcu-protocol.md](./docs/mcu-protocol.md) for the verified Letianpai Rux `/dev/ttyS5` AT protocol & hardware notes.

## Disclaimer & License

Community project, not affiliated with Letianpai. Always supervise the first few tests near table edges. Released under the [MIT License](./LICENSE).
