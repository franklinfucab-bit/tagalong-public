# Tagalong 跟随 App — 阶段 0 + 1

Honor 50 通过 USB OTG 连接 Pico + SEN0325，手机直接收原始 7 路音频并运行 RX4 声源定位。
相机、人体检测和融合是后续阶段，本版本还没有。

```
目标人手机 (BeaconLoop, coded-20) ──声波──► SEN0325 ──I2S──► Pico ──USB OTG──► Honor 50（本 App）
```

## 和桌面版的关系

| 部分 | 处理方式 |
|---|---|
| Pico 固件 / GPIO / 包格式 | **不改**。仍然是 HELP 握手 → STOP / LEDOFF / FREQ → 循环 RECORD |
| 收包 | `usb/PicoProtocol.kt` 是 `raw_packet.py` 的逐行移植，错误类别名称相同（header_timeout、crc_mismatch 等） |
| RX4 算法 | `app/src/main/python/` 下 6 个 `.py` 是仓库原文件的**逐字节拷贝**，哈希值见 `RX4_SOURCES.sha256`。通过 Chaquopy 在手机上运行 |
| 桥接 | `tagalong_bridge.py`：把包转成和 `Session.record_beacon()` 相同的 (4096,7) 数组和 health 字典 |
| 试验录制 | 文件格式和 `tests/capture_rx4_phone_trial.py` 一致（`trial.json` + `raw-seven-channel.npz`） |

保留的约束：无效结果不当作 0°，不做先验角度否决，手机（接收端）不发声。

## Pico 固件：App 每次自动加载 RAM 版

仓库的 `sen0325_setup-RAM.uf2`（v0.6-RX2，SHA-256 `76470847…e8471151`）已打包进 APK。**不需要工具链，也不改 flash。** 跟桌面 launcher 的做法一致：

| 插上手机时 Pico 的状态 | App 怎么处理 |
|---|---|
| 运行的是 v0.6 / v0.7 | 直接连接 |
| 运行的是别的固件（比如 flash 里的 `PICO_GAP_STANDALONE`） | 通过 SDK 的 USB Reset 接口软重启进 BOOTSEL |
| 处于 BOOTSEL（PID 0x0003） | 用 PICOBOOT 协议写入 SRAM，逐字节读回校验，然后从 0x20000000 启动（和 `picotool load -x` 一样） |
| 没有 Reset 接口，或者连续 2 次加载失败 | 提示"按住 BOOTSEL 键再插线" |

- 加载前会核对 uf2 的哈希值，并检查所有数据块都在 SRAM 地址范围内；只要有一个块指向 flash，就拒绝加载。
- 断电后 Pico 会回到 flash 里原来的程序。下次插上时 App 会再加载一次，大约多花 2 秒。
- Pico 会重新出现在 USB 上（PID 000A → 0003 → 000A），每次 Android 都可能弹出 USB 权限对话框。在对话框里勾选"默认用 Tagalong 打开"可以减少弹窗。
- 2026-11-21 在 Windows 上验证过同样的流程：`picotool reboot -u` → 把 uf2 拷到 RPI-RP2 → v0.6 标识 → 5 个 RECORD 包 CRC 全部正确。**Android 上的 PICOBOOT 实现还没有上真机测试。**

## 编译

需要：Android Studio（自带 JDK 17）和 **Python 3.11**（Chaquopy 编译时要用，主次版本号必须一致）。

1. Android Studio → Open → 选择 `tagalong-follow` 文件夹，等待 Gradle 同步（首次会下载 Gradle 8.10.2、AGP、Chaquopy 和 numpy）。
2. 如果 Python 3.11 不在 PATH 上，在 `app/build.gradle.kts` 里取消注释 `buildPython(...)`，并填上路径。
3. Honor 50 打开开发者选项和 USB 调试，然后 Run。手机只有一个 USB-C 口，所以安装完 App 再拔掉数据线、接 OTG。也可以用 `adb tcpip` 走无线调试。

## 测试步骤

### 阶段 0：只收包
1. OTG 线连接 Pico，系统弹窗选择用 Tagalong 打开并允许。
2. 取消勾选"运行 RX4"，点"开始"。
3. 看统计行：包率应接近桌面版（约 5–6 包/s，单包约 160 ms）。**验收标准：连续 5 分钟 CRC/short_payload 为 0，seq 不跳号。**

### 阶段 1：RX4 上手机
1. 勾选"运行 RX4"。首次加载 Python 和 numpy 要几秒。
2. 另一部手机用 BeaconLoop 播放 19–21 kHz 信标。雷达上应出现红色箭头，状态行显示 `estimated`。
3. 点"录制 60 s 试验"，期间拿着信标手机绕阵列走一圈。到 60 s 自动保存，也可以点"结束录制"提前保存。
4. 把文件夹拷到电脑：`/sdcard/Android/data/org.ee475.tagalong/files/trials/phone-trial-*`。MTP 看不到时用 `adb pull`。
5. 在电脑上（仓库 `.venv`）运行：

```powershell
python tools/compare_phone_trial.py <phone-trial 文件夹> --app <仓库>/SEN0325-Pico-Setup
```

**验收标准：每个窗口的 valid/reason 都一致，角度最大差 ≤ 0.01°。** 结果写入 `phone-vs-pc-replay.json`。
这是同输入一致性检查，**不证明物理方向精度**。

## 已知限制 / 未验证

- 2026-11-21 命令行编译通过（Gradle 8.10.2、AGP 8.7.3、JDK 17、Chaquopy 16.0.0、numpy 1.26.2），输出 `app/build/outputs/apk/debug/app-debug.apk`（34 MB）。**还没有上真机测试。**
- 命令行编译方法：设置 `JAVA_HOME` 为 JDK 17，把 `CHAQUOPY_BUILD_PYTHON` 设为 Python 3.11 的 python.exe，写好 `local.properties` 里的 `sdk.dir`，然后运行 `gradle assembleDebug`。
- Honor 50 的 OTG 供电是否稳定（3.3 V 麦克风电源）需要实测。
- 只打包了 arm64-v8a。需要模拟器时，在 `abiFilters` 里加 `x86_64`。
- `CENTER_HZ` 写死在 `CaptureWorker.kt` 里（两个 profile 都是 20000），和 `beacon_dsp.PROFILES` 一致。
- 录制 60 s 大约占 40 MB 内存，保存时采集会暂停几秒。
- 现在是 Activity 内运行，屏幕保持常亮；后台运行（前台服务）留到后续阶段。

## 文件

| 文件 | 作用 |
|---|---|
| `usb/PicoLink.kt` | CDC 串口字节 FIFO（SerialInputOutputManager 连续读） |
| `usb/PicoProtocol.kt` | 握手、RECORD 收包、CRC、停止并重新同步 |
| `CaptureWorker.kt` | 采集循环、统计、试验录制请求 |
| `dsp/Rx4Bridge.kt` | Chaquopy 调用 |
| `ui/RadarView.kt` | 雷达（0° 在上，顺时针；蓝色扇区是计划中的相机视场，未标定） |
| `python/tagalong_bridge.py` | Python 桥接和试验录制 |
| `tools/compare_phone_trial.py` | 电脑端：手机结果和桌面 RX4 对比 |
| `CvActivity.kt` | B3 相机界面：CameraX + 检测 + 跟踪 + 方位角 + 检测日志（横屏） |
| `cv/YoloxDetector.kt` | YOLOX-Tiny（`assets/yolox_tiny.onnx`，Apache-2.0）在 onnxruntime-android 上运行 |
| `cv/SimpleTracker.kt` | IoU / 中心距离跟踪，`bearingDeg()` 方位角（未标定） |
| `cv/CvLogger.kt` | 检测日志 `files/cv-logs/cv-*.jsonl`，时钟和 RX4 一致 |
| `ui/DetectionOverlay.kt` | 在预览上画框、编号、方位角 |
| `net/FileServer.kt` | Wi-Fi 文件浏览/下载，`/upload` 上传到 `uploads/`，`/live` 实时画面 + 遥控 |
| `net/LiveStream.kt` | `/live/stream.mjpg`：带叠加层的相机画面（只在有人看时编码） |
| `net/Remote.kt` | `/api/status`、`/api/cmd`：网页按钮 → 手机上同一个按钮 |
| `cv/Appearance.kt` | D 阶段：上下半身颜色直方图 + clean 判断，供 fusion.py 找回目标 |
| `ui/OverlayPainter.kt` | 框、声音线、转向文字的绘制，屏幕和网页画面共用 |
| `python/fusion.py` | C 阶段融合：标定、打分版 / 简单版锁定、转向角（只显示）。手机和笔记本共用 |
| `fusion/FusionBridge.kt` | Kotlin → fusion.py（Chaquopy） |
| `DoaHub.kt` | RX4 结果共享缓冲（采集线程写，融合界面读） |
| `tools/test_fusion.py` | 笔记本：fusion.py 合成场景测试 |
| `tools/replay_fusion.py` | 笔记本：回放手机融合日志，检查一致性，比较两个策略 |
