# SIM 工具箱

[![Build APK](https://github.com/tymolu233/sim-toolbox-vowifi/actions/workflows/build.yml/badge.svg)](https://github.com/tymolu233/sim-toolbox-vowifi/actions/workflows/build.yml)
[![Release](https://img.shields.io/github/v/release/tymolu233/sim-toolbox-vowifi)](https://github.com/tymolu233/sim-toolbox-vowifi/releases/latest)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

> 在 Android 手机上，**不依赖系统 IMS / 运营商基带配置**，用纯 Java 自己跑一遍 VoWiFi：收发 Wi-Fi 短信、打接电话、自动录音，并附带一套 SIM / IMS 诊断工具。特权调用走 [Shizuku](https://shizuku.rikka.app/)（无线调试启动即可），有 Root 时也可以走 `su`。

- 包名：`com.simtool.manager`　|　当前版本：**v1.3.0**　|　APK 约 **140 KB**
- 纯 Java，**零 NDK、不使用 `VpnService`**，不需要 Gradle 即可编译。Shizuku API 13.1.5 以 jar 放在 `libs/`，编译时打进 APK
- 鉴权直接使用**本机卡槽里的 SIM**（经 Shizuku 或 Root 调用系统 SIM 接口），不需要外置读卡器

下载：[Releases](https://github.com/tymolu233/sim-toolbox-vowifi/releases/latest) · 更新记录：[CHANGELOG.md](CHANGELOG.md) · 介绍：[docs/开源推广.md](docs/开源推广.md)

---

## 目录

- [它能做什么](#它能做什么)
- [工作原理](#工作原理)
- [使用前提](#使用前提)
- [快速开始](#快速开始)
- [兼容性](#兼容性)
- [验证状态](#验证状态)
- [常见问题](#常见问题)
- [从源码编译](#从源码编译)
- [项目结构](#项目结构)
- [隐私与安全](#隐私与安全)
- [免责声明与致谢](#免责声明与致谢)

---

## 它能做什么

| 功能 | 说明 |
|---|---|
| **Wi-Fi 短信** | 通过 IMS 收发短信（SMS-over-IP）。支持 GSM-7、UCS-2（中文）、字母发件人；长短信按 UDH 自动合并；重传自动去重。 |
| **Wi-Fi 通话** | 呼出与呼入。语音编码使用系统自带 `MediaCodec` 的 AMR-WB / AMR-NB，并可回退到 G.711（PCMU/PCMA）。含抖动缓冲、丢包平滑、回声消除与降噪、通话中拨号键盘（DTMF）。 |
| **通话录音** | 默认开启，保存本机麦克风 + 对方语音的双边 16-bit WAV，可在 App 内回放/删除，同时导出到 `Music/SIMToolCallRecords`。可在通话页关闭。 |
| **SIM 状态** | 查看各卡槽的驻网、信号、APN、IMS 状态等信息。 |
| **快捷设置** | 一键打开系统隐藏设置页，以及若干需要 Shizuku 或 Root 的快捷开关。 |
| **网络诊断** | ePDG 域名解析检测、IMS 日志抓取。 |

界面为 iOS 风格：5 个底部标签页（Wi-Fi 短信 / Wi-Fi 通话 / SIM 状态 / 快捷设置 / 网络诊断），支持浅色与深色模式。

## 工作原理

整个协议栈都在应用进程里实现，没有借用系统的 IMS 服务：

```mermaid
flowchart LR
    SIM["本机 SIM 卡槽<br/>(Shizuku 或 Root)"] --> IKE["IkeV2Client<br/>IKEv2 + EAP-AKA"]
    IKE --> ESP["EspTunnel<br/>外层 ePDG ESP + 内层 Gm ESP"]
    ESP <--> EPDG["运营商 ePDG<br/>UDP 500 / 4500"]
    ESP <--> SIP["ImsSipClient<br/>REGISTER / MESSAGE / INVITE"]
    SIP --> SMS["SmsPduCodec<br/>短信编解码"]
    SIP --> CALL["ImsCallSession<br/>呼出 / 呼入"]
    CALL --> RTP["RtpAudioEngine<br/>AMR / G.711 + 抖动缓冲"]
    RTP <--> ESP
    RTP --> REC["CallRecorder<br/>双边 WAV 录音"]
```

大致流程：

1. 通过 Shizuku 或 Root 读取本机 SIM 的 IMSI，解析运营商 ePDG 域名（`epdg.epc.mncXXX.mccXXX.pub.3gppnetwork.org`）。
2. 与 ePDG 完成 IKEv2 握手，用 SIM 做 EAP-AKA 鉴权，建立 IPsec 隧道并拿到隧道 IP 与 P-CSCF 地址。
3. 经隧道向 P-CSCF 发起 IMS 注册；如运营商要求，会协商并启用内层 Gm IPsec。
4. 注册成功后即可收发短信、拨打/接听电话；媒体（RTP）直接走同一条 ESP 隧道。

涉及的标准：3GPP TS 24.302 / 33.203 / 24.229 / 23.040 / 24.011，RFC 7296 / 4303 / 3261 / 3310 / 3312 / 4867。

## 使用前提

1. **Shizuku 已启动，且已授权给本 App。** 用无线调试或 ADB 启动即可，手机不必 Root。Shizuku 需为 11 及以上（当前接入 API 13.1.5）。已 Root 的设备也可以改用 Magisk、KernelSU 或 APatch 的 `su`，两条路都能完成 SIM 鉴权。
2. **SIM 卡已开通运营商的 Wi-Fi Calling / VoWiFi 业务。**
3. 手机已连上 **Wi-Fi**，且网络能访问运营商的 ePDG（UDP 500 / 4500 未被拦截）。
4. 授予以下权限：电话状态、麦克风（通话用）、通知（Android 13+），以及 Shizuku 权限。

读取 SIM 时按顺序尝试：`su 1001`、`su -u 1001`、`su 2000`、`su`，最后用已授权的 Shizuku 直接执行（身份与 Shizuku 服务相同：无线调试 / ADB 为 shell UID 2000，Root 启动则为 UID 0）。本机没有 `su` 时，其余需要特权的 shell 命令也会转到 Shizuku。

## 快速开始

1. 安装并启动 [Shizuku](https://shizuku.rikka.app/)。Android 11 及以上用 Shizuku 里的无线调试启动即可。
2. 从 [Releases](https://github.com/tymolu233/sim-toolbox-vowifi/releases/latest) 下载 `sim-toolbox-debug.apk` 并安装。
3. 首次打开授予电话状态、录音、通知权限。顶部状态为 **「点击授权 Shizuku」** 时点一下，在弹窗里允许。状态变为 **「Shizuku (shell)」** 或 **「Shizuku (root)」** 后即可继续。使用 Root 时，在 Root 管理器里允许 `su`，状态会显示 **「Root 就绪」**。
4. 进入 **「Wi-Fi 短信」** 页，选择要使用的卡槽，点 **「启动 Wi-Fi Calling 在线」**。
5. 日志出现 `IMS REGISTER 200 OK` 即表示已上线：
   - 在 **「Wi-Fi 短信」** 页收发短信；
   - 在 **「Wi-Fi 通话」** 页拨号或接听来电。
6. 通话录音默认开启；文件在 **「Wi-Fi 通话」** 页的录音列表里，也可在手机的 `Music/SIMToolCallRecords` 目录找到。

> 想避免与蜂窝网络互相干扰，可以先开飞行模式，再单独打开 Wi-Fi。

## 兼容性

| 项目 | 范围 |
|---|---|
| Android | 8.0（API 26）– 15（API 35） |
| 已做的适配 | Android 13 通知权限；Android 12+ 的通话音频路由；Android 14/15 前台服务类型与全面屏边到边显示 |
| 特权通道 | Shizuku 11+（无线调试 / ADB / Root 启动，已正常使用）；或 Magisk、KernelSU、APatch |
| 运营商 | 需支持 VoWiFi；协议按标准实现，**实测范围见下** |

## 验证状态

按实际测试情况如实列出，未测过的不保证可用：

- ✅ **已实测**：仅 VOXI（Vodafone UK，MCC-MNC `23415`）+ 小白卡，设备为 Android 11（HydrogenOS 移植版）。覆盖 ePDG 隧道建立、IMS 注册、Wi-Fi 短信收发、语音呼出与双边录音。
- ✅ **Shizuku**：已适配并在日常使用中正常工作。无线调试启动的 Shizuku（shell）即可完成 SIM 鉴权与 VoWiFi；Root 是可选路径。
- ⚠️ **未实测**：其他运营商、Android 8–10 与 12–15 的真机运行（这些版本只做了代码层面的 API 适配）、KernelSU / APatch 的实机 Root 流程、通话呼入的多场景。
- ℹ️ 部分运营商不支持 `SUBSCRIBE Event: reg`（返回 `489 Bad Event`），这**不影响**短信与通话。
- ℹ️ 呼出通话中，对方可能先于本方挂断（收到 `BYE`），App 会按流程应答并结束通话。

## 常见问题

**注册失败 / 一直卡在 ePDG 握手？**
确认 SIM 已开通 Wi-Fi Calling、当前 Wi-Fi 能访问 ePDG；部分网络会拦截 UDP 500/4500。可用「网络诊断」页检查 ePDG 域名能否解析。

**提示拿不到 SIM / 鉴权失败？**
看顶部状态。应为 **「Shizuku (shell)」**、**「Shizuku (root)」** 或 **「Root 就绪」**。若显示 **「点击授权 Shizuku」**，点一下并在 Shizuku 里允许；同时确认 Shizuku 服务正在运行。走 Root 时，在 Root 管理器里允许本 App，鉴权会自动换用下一种 `su` 写法，最后再试 Shizuku。

**通话有杂音或断续？**
App 内置约 80 ms 的抖动缓冲和丢包平滑，网络较差时仍可能有丢包。尝试换到更稳定的 Wi-Fi。

**手机有时变卡、注册偶尔超时？**
在测试机（MIX 2S，HydrogenOS 移植）的系统日志里，我们观察到 `com.android.phone` 进程每隔数小时出现 ANR，且内存余量较小。这可能影响 SIM 鉴权的响应时间，但与 App 的因果关系**尚未确认**。

**ADB 反复提示授权？**
这是开发调试问题，与 App 本身无关；保持 ADB 服务常驻、使用同一台电脑的同一个密钥即可。

## 从源码编译

无需 Gradle。需要 **JDK 11 或更高（推荐 17）**、**Android SDK（platform 34 + build-tools 34.0.0）** 和 **Python 3**。

**Windows（PowerShell）**
```powershell
$env:JAVA_HOME = "C:\path\to\jdk-17"
$env:ANDROID_HOME = "C:\path\to\android-sdk"
powershell -ExecutionPolicy Bypass -File .\build.ps1
```

**Linux / macOS**
```bash
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk
bash ./build.sh
```

产物：`app/build/outputs/apk/debug/sim-toolbox-debug.apk`。

脚本会自动检测 `JAVA_HOME`、`ANDROID_HOME` 以及仓库同级的 `jdk-17`、`android-sdk` 目录。仓库已配置 GitHub Actions（[build.yml](.github/workflows/build.yml)），每次推送自动编译。

## 项目结构

```
app/src/main/java/com/simtool/manager/
├── MainActivity.java, UiHelper.java      界面（5 个标签页、深浅色）
├── ShizukuShell.java                      Shizuku 命令执行（shell / root 身份）
├── ShellExecutor.java                     su / shell；没有 su 时转到 Shizuku
├── SimInfoRepository.java                 SIM 状态信息读取
└── vowifi/
    ├── VoWiFiService.java                 前台服务、通知、通话控制
    ├── IkeV2Client.java, IkeCrypto.java   IKEv2 / EAP-AKA
    ├── EspTunnel.java                     外层 ePDG ESP + 内层 Gm ESP
    ├── ImsSipClient.java                  IMS SIP（注册、短信、通话信令）
    ├── SimAuthBridge.java, SimAuthClient.java  本机 SIM 鉴权（Shizuku 或 Root）
    ├── SmsPduCodec.java, SmsStore.java    短信编解码与存储
    ├── ImsCallSession.java, QosPreconditions.java  通话会话与 QoS 前置条件
    ├── AmrCodec.java, AmrPayload.java     AMR 编解码与 RTP 载荷
    ├── RtpAudioEngine.java                RTP 收发、抖动缓冲、音频
    └── CallRecorder.java                  通话录音
```

## 隐私与安全

- App 只在本机运行，**不上传任何数据**；IMSI、手机号、短信、录音都仅保存在本机。
- 代码与仓库中**不包含**任何个人或运营商的硬编码标识。
- 通话录音涉及对方隐私，请在遵守当地法律、必要时告知对方的前提下使用。

## 免责声明与致谢

- 本项目仅用于学习研究 3GPP VoWiFi / IMS 协议及**个人合法自用**。请遵守当地法律法规和运营商服务条款；因使用本软件产生的任何后果由使用者自行承担。
- 纯 Java IMS 与 `MediaCodec` 语音的设计思路参考了开源项目 [VoAny](https://github.com/pccr10001/VoAny)。
- 特权调用使用 [Shizuku](https://github.com/RikkaApps/Shizuku)（Apache-2.0）。

## 许可证

[MIT](LICENSE)
