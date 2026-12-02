# Pico 固件 v0.8-DRIVE（M1：手机 → Pico → 小车）

本目录是仓库 `SEN0325-Pico-Setup` 里 v0.7-LINK 源码的**副本**，改动都在这里，GitHub 仓库没有改。
App 每次连上 Pico 时会把 `sen0325_setup-v0.8-DRIVE-RAM.uf2` 写进 RAM 运行，和以前加载 v0.6 的方式一样，不写 flash。

## 和 v0.7-LINK 的区别（原有代码只改了 6 行）
- UART0（GP0 发送、GP1 接收，115200 8N1）**不再发 FEAT 文本**，改为发小车命令帧。
- 新增 USB 命令：
  - `DRIVE <v m/s> <w rad/s>`：不回复任何内容，避免打乱 RECORD 的二进制数据流。超过 |v| > 2.0 或 |w| > 4.0 的命令会被拒绝，并让小车停下。
  - `DRIVE STOP`：立刻停车。
  - `DRIVESTATUS`：打印计数器，只在没有录音时用。
- 一个独立的定时器中断每 50 ms 发一帧 `[0xAA][v float32 LE][w float32 LE][CRC-8/SMBUS]`，和 `test_drive.py`、`RobotProtocol.kt` 的格式一样。录音推流不会影响它。
- 看门狗：超过 300 ms 没收到 `DRIVE`，就连续发 0.5 s 停止帧，然后停止发送；收到 `STOP`、USB 断开、或者命令格式不对时，立刻发停止帧。从来没收到过 `DRIVE` 时，UART0 一个字节都不发。
- 版本标识：`SEN0325_SETUP v0.8-DRIVE;`。App 现在只认这个版本，Pico 上是其他版本时会自动重新加载。
- 录音（RECORD / RX2）部分没有任何改动。

## 编译（2026-12-02 在这台笔记本上验证过）
这台电脑开着 Smart App Control，Raspberry Pi 预编译的 `pioasm.exe` 和 `picotool.exe` 会被拦截，所以：
- PIO 头文件 `sen0325_i2s.pio.h` 是手写的。检查方法：`tools/firmware/check_pio.py` 确认这 13 条指令和官方 v0.6 固件里的完全一致。
- `.uf2` 用 `tools/firmware/elf2uf2_ram.py` 生成。检查方法：把官方 v0.6 的 ELF 转换一遍，结果和官方 `.uf2` 逐字节相同。
- 能正常运行的工具都装在 `%USERPROFILE%\.tagalong-tools\pico\`：ARM GNU Toolchain 14.2.Rel1、CMake 3.31.6、Ninja 1.12.1、pico-sdk 2.1.1（含 TinyUSB）。

```powershell
powershell -ExecutionPolicy Bypass -File tools\firmware\Build-Drive.ps1
```

产物：`firmware/sen0325_setup-v0.8-DRIVE-RAM.uf2` 和对应的 `.elf`，SHA-256 `aaf7e080…1ab2`，写在 `usb/PicoBoot.kt` 里。

## 还没有在实物上测试
需要接上 Pico 和小车实测：轮子方向是否正确、拔线后多久停车、RX4 包率是否和以前一样。
