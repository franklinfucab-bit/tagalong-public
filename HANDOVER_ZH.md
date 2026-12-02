# Tagalong 跟随小车 — 交接文档（给 Hongyi，2026-12-02）

一句话：Honor 50 手机放在小车上，当"大脑"：通过 Pico + 麦克风阵列听信标声音，找到拿信标的人；用相机（YOLOX）认人、记住他的外观；再通过 Pico 的 UART 给小车发运动命令。**现在做到 M1（手机能通过 Pico 控制小车），实测已通过。下一步是 M2 标定。**

## 1. 硬件和连接

```
被跟随的人：手机播放信标（Tagalong 的"信标模式"或 BeaconLoop，间隙测试 18–22 kHz）
        │ 声波
        ▼
SEN0325 麦克风阵列 ──I2S──► Pico ──USB OTG──► Honor 50（Tagalong App：RX4 + 相机 + 融合）
                             │
                             └─UART0（GP0 发送 / GP1 接收，115200 8N1，GND 共地）──► 小车控制板
```

- Pico 固件不写 flash：App 每次连接时把 `v0.8-DRIVE` 写进 Pico 的 RAM 运行（PICOBOOT），断电后 Pico 恢复 flash 里原来的程序。
- 手机只有一个 USB 口，接的是 Pico；小车命令通过 Pico 转发，不需要 USB 集线器。

## 2. 已完成的部分（都在真机上测过，除非特别说明）

| 阶段 | 内容 | 结果 |
|---|---|---|
| A 声音 | Pico 原始 7 路音频 → 手机上运行 RX4（仓库 Python 文件原样复制，通过 Chaquopy 运行） | 能用。标定后的剩余误差中位数 7.7–11°，但只有约 25–30% 的窗口有效（反射是主要问题） |
| B 视觉 | YOLOX Nano/Tiny（onnxruntime，XNNPACK），简单 IoU 跟踪 | Honor 50 上 Nano 约 8 fps |
| C 融合 | `fusion.py`：声音和人对上就锁定（打分版 / 简单版两种策略），10 s 声音标定，转向角 | 能用；容差建议 ±20° |
| D 外观找回 | 3 段颜色直方图；离开画面后 30 s 内回来能认回；交叉换号检测 | 0.3-1124-1721 实测效果很好（已存档）；换号检测是后来加的 |
| 网页 | 手机开"Wi-Fi 传输"，浏览器打开 `http://<手机IP>:8080/live`：实时画面、遥控按钮、声音罗盘 | 能用 |
| 其他 | 手选中间的人；关闭声音选人；声音方向翻转；画面翻转；信标模式；App 内 OTA 更新 | 画面翻转和信标模式还没在真机上测过 |
| **M1 连接** | Pico 固件 v0.8-DRIVE + App"小车测试"按钮 + 三层停车保护 | **2026-12-02 实测通过** |

## 3. 重要版本

- **当前版本**：App `0.3-1202-1530` + Pico `v0.8-DRIVE`（uf2 SHA-256 `aaf7e080…1ab2`）。
- **已知的好版本**：`0.3-1124-1721`（跟人和外观找回效果最好），存档在 `versions/0.3-1124-1721-important/`（APK、源码 zip、实测日志）。新版本出问题时可以退回到这个版本。

## 4. 代码地图（`tagalong-follow/`）

| 位置 | 内容 |
|---|---|
| `app/src/main/java/.../MainActivity.kt` | 主界面：采集开关、RX4、信标、小车测试、OTA、Wi-Fi 传输 |
| `CaptureWorker.kt` | 连接 Pico、加载 RAM 固件、收包、RX4、DRIVE 发送线程 |
| `CartDrive.kt` | 小车命令（只有测试序列会用到）；命令超过 400 ms 就作废 |
| `CvActivity.kt` | 相机界面：检测、跟踪、外观、融合、日志、画面翻转 |
| `usb/PicoBoot.kt`、`PicoProtocol.kt`、`PicoLink.kt` | RAM 固件加载（带哈希校验）、握手（只认 v0.8-DRIVE）、串口 |
| `cv/` | YOLOX、跟踪器、外观描述 `Appearance.kt`、日志 |
| `python/fusion.py` | **融合逻辑**：手机和笔记本共用同一份文件 |
| `python/*_dsp.py` 等 | RX4（仓库原文件，**逐字节一致，不要改**，见 `RX4_SOURCES.sha256`） |
| `net/` | Wi-Fi 网页、实时画面、遥控、OTA |
| `firmware/sen0325-drive/` | Pico 固件源码（仓库 v0.7-LINK 的副本 + DRIVE），见 `firmware/README_ZH.md` |
| `tools/replay_fusion.py` | 用 `fusion.py` 回放手机日志，检查和手机结果是否一致，也可以试不同参数 |
| `tools/test_fusion.py` | 融合的合成测试（必须 PASS） |
| `tools/follow_sim.py` | 跟随控制律的延迟模拟 |
| `tools/firmware/` | 固件编译脚本、ELF→UF2 转换、PIO 检查 |
| `FOLLOW_DESIGN_ZH.md` | **跟随运动设计**（状态机、控制律、安全、M1–M5） |
| `PROGRESS_NOTES_ZH.md` | 完整的进度记录（按时间，每次实测的数据都在里面） |

## 5. 编译和发布

**App**（JDK 17 + Python 3.11 + Gradle 8.10.2，在 `tagalong-follow` 目录里运行）：
```powershell
$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-17.0.21.102-hotspot'
$env:CHAQUOPY_BUILD_PYTHON="$env:LOCALAPPDATA\Programs\Python\Python311\python.exe"
gradle assembleDebug
.\tools\publish_ota.ps1        # 复制到 ../ota 并写 version.json
python -m http.server 8000 --bind <笔记本IP> --directory ..\ota
```
手机上点"检查更新"（填笔记本地址，例如 `http://10.19.176.136:8000`）。**笔记本 IP 经常变**（校园网 /15 网段），变了要用新地址重新启动服务器，手机上也要改地址。笔记本休眠后服务器会停。

**Pico 固件**：`powershell -File tools\firmware\Build-Drive.ps1`，然后把新的 uf2 复制到 `app/src/main/assets/`，并更新 `PicoBoot.kt` 里的 SHA-256。这台笔记本开着 Smart App Control，所以 pioasm 和 picotool 用了替代办法，原因和验证方法见 `firmware/README_ZH.md`。

## 6. 测试和调试

- **网页**：手机开"Wi-Fi 传输"后，在浏览器里打开 `/live`，手机放在车上也能看画面、按按钮。
- **日志**：相机界面点"记录日志"，日志保存在手机的 `cv-logs/`，通过网页下载。笔记本回放：`python -I tools/replay_fusion.py <log>`（可以加 `--tol 20`、`--reid-sim 0.75` 等参数试）。从 0.3-1124-1810 起，日志开头会记录融合状态，录制时已经锁定也能完整回放。
- **合成测试**：`python -I tools/test_fusion.py`，必须显示 PASS。

## 7. 约束和已做的决定

1. RX4 的 Python 文件和仓库**逐字节一致**，不要改。
2. **改 GitHub 仓库（ee475-acoustic-localization）之前要先问。** 固件改动都放在 `firmware/` 里的副本上。
3. 无效的声音结果不当作 0°。
4. 接收端（接 Pico 的手机）**不能发声**：App 里，采集时不能开信标，开着信标时也不能开始采集。
5. **CV 和融合代码里没有任何电机命令**。目前只有"小车测试"的固定动作序列会让车动。M3 之前加自动驾驶，一定要先做"影子模式"（只显示、不发命令）。
6. 跟踪器会在两个人交叉时把编号对调。外观换号检测能解决颜色明显不同的情况，**两个人只有裤子颜色不同时还解决不了**。

## 8. 下一步（详见 `FOLLOW_DESIGN_ZH.md` 第 6 节）

| 阶段 | 要做的事 | 验收标准 |
|---|---|---|
| **M2 标定**（下一步） | ① 确认前进和左转方向，如果相反加"反转"开关；② 用卷尺测实际速度和转速（命令 0.2 m/s × 5 s，0.5 rad/s × 5 s）；③ **距离估计**：手机固定往上仰约 20°，读重力传感器的俯仰角，人站在 2 m 处按"距离标定"，用 YOLO 框顶部（头顶）的仰角算距离；在 1.5、2、3、4 m 处用卷尺验证；④ 在车上重新做声音标定 | 距离误差 ≤ ±0.2 m；方向正确 |
| M3 只转向 | 没锁定时朝声音转，锁定后把人保持在画面中间（w = −1.5 × 方位角，限速 0.5 rad/s）；**先做影子模式** | 人绕车走一圈，车一直对着人，不来回摆 |
| M4 加距离 | v = 估计的人速 + 0.5 ×（d − 2 m），限速 0.2 m/s，刹车距离限制，离人小于 1.2 m 就停 | 保持 2 ± 0.3 m，人停下时车不会撞上 |
| M5 完整跟随 | 提速到能跟上走路（≥ 1.0 m/s），处理找回、换号和"太像"时的安全动作 | 正常走路速度绕场一圈都能跟上，不会跟错人 |

**需要先问清楚的事**：小车最高速度和加速度？手机能不能固定在车上并往上仰约 20°？允许倒车吗？有没有避障传感器？

## 9. 已知问题

- 声音有效率低（约 25–30%），主要受反射影响。可以考虑专用发声器或 UWB（理由见进度笔记 2026-11-23）。
- 相机界面打开时，Pico 重新连接会把相机界面关掉，可以在网页上点"打开相机界面"重新打开。
- 没有延迟补偿；RX4 和 YOLO 共用 CPU（Nano 约 8 fps）。
- 交叉换号时，如果两人颜色只有部分不同（比如只有裤子不同），检测不出来。

## 10. 文件放在哪里

- **GitHub**：https://github.com/franklinfucab-bit/tagalong-public （公开仓库）：源码、固件源码和编译好的 uf2、工具、文档、实测日志（`logs/`）。不包含 APK、`build/` 和本机配置。
- **本地完整工作文件夹**（在原来那台笔记本上）：`Documents\Dev\ee475-APP-cart intergration\`。里面还有 GitHub 上没有的东西：`versions/`（1721 存档，含 APK）、`ota/`（当前 APK）、`phone-trials/`、`phone-videos/`、`cv-bench/`。
