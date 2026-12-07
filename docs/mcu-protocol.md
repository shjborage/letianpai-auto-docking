# Letianpai Rux (AAD2C) MCU Serial & AT Protocol Reference

> Verified on stock Android 11 (`GeeUI 1.2.x`, MCU firmware `1.1.31`).

---

## 1. Serial Port & Polite Handoff

| Property | Value | Notes |
|---|---|---|
| Device node | `/dev/ttyS5` | Permissions `crw-rw-rw-` (no root required) |
| Line settings | `115200 8N1 raw` | `-icanon -echo -isig -crtscts` |
| TX Frame Delimiter | **Literal 4 bytes `\r\n` (`0x5C 0x72 0x5C 0x6E`)** | The MCU parser expects literal backslash-`r`-backslash-`n`, **not** ASCII CR+LF (`0x0D 0x0A`)! Standard CR+LF frames are silently ignored. RX parser handles both standard `\n` and literal `\r\n`. |
| Central IPC Service | `com.renhejia.robot.letianpaiservice/.LetianpaiService` | Action: `android.intent.action.LETIANPAI` |

### Polite Serial Handoff (`close_mcu` / `open_mcu`)
Via `ILetianpaiService.setMcuCommand(command, data)` (Binder transaction ID `9`, descriptor `com.renhejia.robot.letianpaiservice.ILetianpaiService`):

1. **Acquire**: Call `setMcuCommand("close_mcu", "close_mcu")` (both `command` and `data` must be non-empty strings). The stock MCU daemon cleanly closes `/dev/ttyS5`.
2. **Operate**: Open `/dev/ttyS5` exclusively via JNI `termios` (`SerialPortNative` + `McuSerialBridge`) with a single-flight command queue.
3. **Release**: Close `/dev/ttyS5` and call `setMcuCommand("open_mcu", "open_mcu")`. Stock robot interactions (pet mode, dancing, voice commands) resume immediately.

---

## 2. Motion Primitives (`AT+MOVEW`)

Format: `AT+MOVEW,<actionId>,<steps>,<speed>\r\n`

> **Concurrency rule**: Sending a new `AT+MOVEW` before the previous gait settles returns `AT+RES,Err,auto_put is running`. Wait for motion settle or issue `AT+MOVEW,0,1,3` (emergency stop) first.

| `actionId` | Meaning | Recommended `speed` | Role in Auto-Docking |
|---:|---|---:|---|
| `0` | Stand / Stop | `1` / `3` | Emergency stop & posture reset |
| `1` | Walk forward | `2` / `3` | Approach, unhook from pad lip, flat-desk exit |
| `2` | Walk backward | `2` / `3` | Laser-straight flat-desk back-in (`spd=2`), smooth on-pad seating (`spd=2/3`) |
| `5` | Crab step LEFT | `2` | Lateral centering & `L-straddle` correction (`spd=2` avoids yaw twist) |
| `6` | Crab step RIGHT | `2` | Lateral centering & `R-straddle` correction (`spd=2` avoids yaw twist) |
| `21` | In-place turn LEFT (CCW) | `1` / `2` | Visual alignment & closed-loop yaw correction |
| `22` | In-place turn RIGHT (CW) | `1` / `2` | 360° search sweep, 180° turnaround, yaw correction |
| `64` | High-lift backward climb | `3` | Full 2-step bipedal climb over the 3mm charging pad lip |
| `110` | Alternate climb gait | `2` | Optional bench-testable climb gait |

> Avoid `55`/`56` for navigation — they produce subtle expressive sway rather than net heading rotation.

---

## 3. Sensors, Power & LED Commands

### Critical Power Switches (`AT+FunCtr`)
- `AT+FunCtr,3,1` — Foot servo power ON.
- `AT+FunCtr,5,1` — **Foot cliff optical sensors + ToF power ON**. **Mandatory for safety**: without `AT+FunCtr,5,1`, cliff IR emitters remain unpowered, `AT+CLIFFR` reads noise (`10–60`), and no `AT+INT,cliff` drop-off interrupts fire.

### Query & Control Commands
All query commands return a two-line response: `AT+RES,ACK` followed ~10ms later by `AT+RES,<payload>`.

| Command | Purpose | Response / Hardware Notes |
|---|---|---|
| `AT+VerR` | Query MCU firmware version | `AT+RES,LRAM.1.1.31` |
| `AT+CLIFFR` | Read 4-corner foot optical ADC | `AT+RES,<LA>,<LF>,<RF>,<RA>` (`[0]=LeftAfter, [1]=LeftFront, [2]=RightFront, [3]=RightAfter`). Matte-black charging pad reads **HIGH (`2800–3300`)** vs light/wood desk (`1000–1900`) and air/drop-off (`< 400`). |
| `AT+TofSet,1,800` | Enable chest ToF reporting | Pushes `AT+INT,tof,<mm>` at ~1.1Hz |
| `AT+IRstart` | Enable IR beacon receiver | Pushes `AT+INT,IR,<1..4>` (`1/2` = left sector, `3/4` = right sector when facing Energy Station) |
| `AT+AGID` | Read IMU chip ID | `AT+RES,0x05` (QMI8658 6-axis IMU) |
| `AT+AG,1` | Read 3-axis gyroscope (rad/s) | `AT+RES,g,wx,wy,wz` — `wx` is the upright yaw axis (`~50Hz` polling gives ±1° relative heading). |
| `AT+LEDOn,<1..8>` / `AT+LEDOff` | Ear RGB LEDs | `1`=Red, `2`=Green, `3`=Blue, `4`=Orange, `5`=White, `6`=Yellow, `7`=Purple, `8`=Cyan |

> **Hardware Caveat (`AT+FiAGW,0`)**: On MCU `1.1.31`, enabling MCU-side heading integration (`AT+FiAGW,0`) exhibits runaway yaw drift and floods `/dev/ttyS5`, corrupting `AT+CLIFFR` reads. Keep `preferHardwareFiAg = false` and use 50Hz `AT+AG,1` software integration instead.

### Asynchronous Interrupts (`AT+INT,...`)
- `AT+INT,cliff,<val>`: Valid drop-off directions are `1..8` (**ignore `0` and `9`**, which signify safe/non-cliff state).
  - `1 / 4 / 8` (front edge) → retreat backward (`ACT_BACK`)
  - `2 / 3 / 6` (rear edge) → retreat forward (`ACT_FORWARD`)
  - `5` (left edge) → crab right (`ACT_CRAB_RIGHT`)
  - `7` (right edge) → crab left (`ACT_CRAB_LEFT`)
- `AT+INT,suspend,dangling` — Robot picked up (pause FSM).
- `AT+INT,down,fall_down` — Tipped over (immediate E-STOP).
- `AT+INT,touch,<1|2|3>` — Head touch (used as physical E-STOP during docking).

---

## 4. Wireless Charging Detection (`rk817` PMIC)

`/sys/class/power_supply/` exposes `ac`, `usb`, and `battery` (no dedicated `wireless` node):
- **USB cable**: `usb/online = 1`, `ac/online = 0`.
- **Wireless charging pad**: `ac/online = 1`, `BatteryManager.EXTRA_PLUGGED = AC (1)`.
- **Important edge case**: Right after unplugging at `100%`, `battery/status` may briefly still report `"Full"` even with `ac=0, usb=0`. Always require active external power (`ac == 1 || usb == 1`) or explicit `"Charging"` status — never treat bare `"Full"` as docked.
