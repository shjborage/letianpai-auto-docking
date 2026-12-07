# letianpai-auto-docking

[![Android Build & Test](https://github.com/shjborage/letianpai-auto-docking/actions/workflows/build.yml/badge.svg)](https://github.com/shjborage/letianpai-auto-docking/actions/workflows/build.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-green.svg)](./LICENSE)

[English](./README_EN.md) | **简体中文** | [Releases / 下载 APK](https://github.com/shjborage/letianpai-auto-docking/releases)

为 **乐天派桌面机器人（Letianpai Rux / AAD2C）** 打造的第三方开源**全自动无线回充系统**（Android 11 / Kotlin + C++ JNI）。

无需贴任何 AprilTag 二维码、无需刷机或破坏原厂系统功能，直接识别官方黑色能量站（`🏠⚡` 图标），结合胸前红外信标、50Hz 陀螺仪闭环与四路脚底光感，实现**低电量/夜间/久置自动唤醒 → 寻找对准 → 转身倒车爬坡 → 确认无线充电 → 3 秒后自动退回原厂界面**。

---

## 核心特性

- **免贴纸纯整数视觉识别（50–70 FPS）**：通过 Camera2 直接读取 640×480 Y 平面，14–22ms/帧识别官方黑色能量站上的白色 `🏠⚡` 图标，零第三方 CV 依赖。
- **零 Root 礼貌串口交接**：通过 `ILetianpaiService` Binder 协议礼貌借用/归还 `/dev/ttyS5`（`close_mcu` / `open_mcu`），回充结束或退出页面立即归还串口，**不影响原厂唱歌跳舞、语音交互与桌宠模式**。
- **传感器闭环登台（适配不同机器与桌面）**：
  - **红外中线对准**：利用 `IR 2 ↔ 3` 物理中线穿越校正偏轴站位；
  - **50Hz 陀螺仪偏航闭环**：直接使用 QMI8658 陀螺仪做两段式 180° 掉头与爬坡偏航纠偏（避开固件 `AT+FiAGW` 漂移坑）；
  - **四脚底光感状态机**：实时监测 `[LA, LF, RF, RA]` 四角上台状态，自动执行平地直倒 → 高抬腿爬坡 → 对称单边脱钩横移纠偏 → 线圈甜区微调；
  - **一键 `CAL` 桌面/充电垫自适应**：支持浅色桌面与深色桌面回退模式。
- **硬件级防跌落安全**：启动时强制开启 `AT+FunCtr,5,1`（脚底悬崖+ToF供电），全程监听悬崖、抱起悬空、倾倒与摸头急停。
- **真正无人值守后台自动回充**：
  - `AutoDockMonitorService` 开机自启 + Android 11 后台自动唤醒；
  - 默认策略（未充电时生效，15 分钟冷却，充上电自动静默）：
    - **低电量**：电量 `≤ 35%`
    - **夜间待机**：`23:00–07:00` 未充电满 15 分钟且电量 `< 70%`
    - **白天久置**：未充电满 45 分钟且电量 `< 60%`
  - 确认稳定无线充电 2 秒后亮绿灯 3 秒、自动熄灯关闭摄像头并退出回到原厂桌面（实测普通 **5V/2A** 充电头开机无线充可达约 **+18%/小时**）。

---

## 工作流程

```mermaid
flowchart LR
    A[SEARCH / EXPLORE<br/>青灯: 360°扫找与小范围安全探索] --> B[APPROACH & ALIGN<br/>蓝灯: 视觉+红外 2↔3 物理中线对准]
    B --> C[BOARDING<br/>紫灯: 180°掉头 + 平地直倒 + 四角光感闭环爬坡]
    C -->|偏边连撞| C
    C -->|四脚上台未起充| D[FINE_DOCK_SEARCH<br/>黄灯: 台上微步寻甜区]
    C -->|失败| E[RECOVER<br/>橙灯: 退回平地重找]
    E --> A
    C -->|ac=1| F[VERIFY_CHARGING<br/>绿灯: 连续 2s 确认无线充]
    D -->|ac=1| F
    F --> G[DOCKED<br/>3s 后熄灯释放串口退回原厂]
```

### 耳朵灯效说明

| 颜色 | 阶段 |
|---|---|
| 青色 | 搜索 / 桌面安全探索 |
| 蓝色 | 锁定图标，逼近并对齐中线 |
| 紫色 | 转身 180° 与倒车爬坡登台 |
| 黄色 | 四脚在板上微调寻找无线充甜区 |
| 橙色 | 脱钩退回平地重试 |
| 绿色 | 回充成功（亮 3 秒后自动熄灭并退回原厂界面） |
| 红色 | 超时 / 异常中止 |

---

## 安装与首次配置

> **前置条件**：
> 1. 在乐天派手机 App 中**关闭原厂「辅助回充 Beta」**，避免两个程序争夺 `/dev/ttyS5`。
> 2. 电脑通过 USB-C 线连接机器人并开启 ADB。

### 1. 编译或下载 APK 并安装

```bash
# 从源码编译（需要 Android SDK 34 + NDK 27.1 + CMake 3.22）
./gradlew assembleDebug

# 安装到机器人
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 2. 授予必要权限（特别是 Android 11 后台自动唤醒权限）

```bash
# 授予相机与存储权限
adb shell pm grant com.ltp.autodocking android.permission.CAMERA
adb shell pm grant com.ltp.autodocking android.permission.WRITE_EXTERNAL_STORAGE
adb shell pm grant com.ltp.autodocking android.permission.READ_EXTERNAL_STORAGE

# 关键：允许后台服务在低电量时自动拉起回充界面
adb shell appops set com.ltp.autodocking SYSTEM_ALERT_WINDOW allow
```

### 3. 首次启动与一键校准（只需做一次）

1. 在机器人屏幕上打开 **LTP AutoDock**（或在电脑执行 `adb shell am start -n com.ltp.autodocking/.MainActivity`），确保 `AUTO:ON` 为绿色亮起（首次打开后，以后重启机器也会自动后台自启）。
2. 把机器人**手工摆正放到无线充电底座的充电甜区上**（确认已显示充电），点击屏幕右下角 **`CAL`** 按钮，等待约 2 秒完成你本机充电垫光感指纹校准。
3. 把机器人放到充电座前方 15–25cm 桌面，拔掉 USB 线，点击 **`DOCK`** 实测一次即可！

---

## 高级调试与微调（ADB）

由于每台双足机器人的舵机零位与桌面摩擦力略有差异，你可以通过 ADB 实时调整参数（持久化保存，无需重新编译）：

```bash
# 手动延迟 5 秒启动回充
adb shell am start -n com.ltp.autodocking/.MainActivity --es cmd dock --ei delay 5

# 调整转身 180° 后的横移前馈补偿（默认 -2；0=关闭，负值=向左蟹行，正值=向右蟹行）
adb shell am start -n com.ltp.autodocking/.MainActivity --es cmd set_cal --ei turn_crab -2

# 静置校准底座光感指纹（等效界面 CAL 按钮）
adb shell am start -n com.ltp.autodocking/.MainActivity --es cmd cal_pad

# 单独测试某个爬坡步态的直行偏航漂移（可插 USB 线测试）
adb shell am start -n com.ltp.autodocking/.MainActivity --es cmd bench_gait --ei act 64 --ei steps 2 --ei spd 3

# 测试后台自动唤醒（可在原厂时钟界面执行）
adb shell am start-foreground-service -n com.ltp.autodocking/.AutoDockMonitorService -a com.ltp.autodocking.ACTION_TRIGGER_DOCK

# 拉取最近一次完整回充日志
adb pull /sdcard/Android/data/com.ltp.autodocking/files/logs/autodock_session.log
```

---

## 项目结构

```text
app/src/main/
├── cpp/
│   ├── CMakeLists.txt
│   └── serial_port.cpp            # POSIX termios 115200 8N1 raw JNI 串口驱动
└── java/com/ltp/autodocking/
    ├── MainActivity.kt            # 480×480 圆形暗色 HUD、DOCK/AUTO/CAL、onStop 自动还串口
    ├── AutoDockMonitorService.kt  # 低电量/夜间/久置监听服务 + 开机自启 + 后台唤醒
    ├── DockingFsmController.kt    # 核心回充状态机（搜索/对准/转身/闭环爬坡/甜区微调/恢复）
    ├── HeadingTracker.kt          # 50Hz QMI8658 陀螺仪两段式 180° 掉头与偏航闭环
    ├── PadFootSensor.kt           # 4 路脚底光感 [LA, LF, RF, RA] 分类与深色桌面自适应
    ├── HouseBoltDetector.kt       # 零依赖 640×480 能量站 🏠⚡ 图标检测器
    ├── Camera2FrameSource.kt      # Camera2 实时预览与 Y 平面回调
    ├── VisionOverlayView.kt       # 圆形屏幕视觉锁定框叠加层
    ├── McuSerialBridge.kt         # 单飞 AT 指令队列与异步中断解析
    ├── LetianpaiHandoff.kt        # ILetianpaiService Binder close_mcu/open_mcu 交接
    ├── PowerMonitor.kt            # 电量与 /sys/class/power_supply 无线充电检测
    └── CalibrationStore.kt        # SharedPreferences 校准参数持久化
docs/
└── mcu-protocol.md                # 乐天派 Rux MCU 串口与 AT 协议实测参考
```

---

## 常见问题（FAQ）

- **Q：需要 Root 权限吗？**  
  不需要。`/dev/ttyS5` 权限为 `crw-rw-rw-`，通过 `ILetianpaiService` 礼貌请求释放即可打开。
- **Q：会影响原厂跳舞、语音聊天或闹钟吗？**  
  不会。只要不在回充运行中，`MainActivity.onStop()` 和回充成功 3 秒后都会自动关闭 `/dev/ttyS5` 并发送 `open_mcu` 归还原厂。
- **Q：需要换大功率 PD 充电头吗？**  
  不需要。因为回充成功后 App 会自动关闭摄像头并退场省电，实测普通 **5V/2A** 充电头开机无线充电净速度约 **+18%/小时**。
- **Q：不同桌面颜色都能用吗？**  
  支持。浅色/木色桌面会自动根据光感对比度识别 4 只脚上台状态；遇到极暗/纯黑桌垫时会自动切入低对比度陀螺仪+充电检测回退模式。建议首次使用点一次 `CAL`。
- **Q：拔掉某些快充头后电脑偶尔识别不到 ADB？**  
  RK3566 USB Gadget 偶发卡在纯充电态，重启一次机器人即可恢复 ADB。

---

## 安全与免责声明

本项目为社区开源项目，与乐天派官方无从属关系。虽然内置了悬崖防跌落（`AT+FunCtr,5,1`）、抱起悬空暂停、倾倒急停与超时保护，但双足机器人在不同桌面边缘与光照条件下仍有物理不确定性，**首次测试时请在旁看护**。

## License

[MIT](./LICENSE)
