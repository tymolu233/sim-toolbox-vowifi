# SIM 工具箱（纯 Java 独立 VoWiFi 客户端 + SIM/IMS 工具）

一款面向已 Root Android 设备的**纯 Java、零 NDK、零 `VpnService`** 独立 VoWiFi（Wi-Fi Calling）与 SIM/IMS 诊断工具箱。

直接通过本机卡槽 SIM/USIM/ISIM（无需外置读卡器，也不依赖系统 OMAPI 或运营商基带 MBN），在用户态完成 **ePDG IKEv2 / EAP-AKA + 双层 IPsec ESP + IMS SIP + SMS-over-IP + RTP 语音通话 + 双边自动录音**。

---

## 核心特性

- **纯 Java 用户态 ePDG 隧道**：
  - 标准 RFC 7296 / 3GPP TS 24.302 IKEv2 握手（MODP-2048、AES-256、HMAC-SHA2-256、IKE 分片重组 `SKF=53`、NAT-T UDP 4500、DPD 保活）。
  - 支持 `EAP-AKA` 与 `EAP-AKA'`，通过本机卡槽 Root 鉴权（自动适配 Magisk `su 1001`、KernelSU `su -u 1001` 及 APatch）。
- **完整 3GPP IMS 注册与 Gm IPsec**：
  - 优先读取卡内 ISIM 身份与真实 SMSC 短信中心，缺失时自动回退 USIM/IMSI。
  - 支持内层 3GPP TS 33.203 传输模式 ESP（`ealg=aes-cbc` / `ealg=null`，`hmac-sha-1-96` / `hmac-md5-96`，双出站 SA 独立序列号）。
  - 支持 `AUTS` 同步重认证、`423 Min-Expires`、自动续期保活与 `SUBSCRIBE Event: reg`。
- **Wi-Fi 短信（SMS-over-IP）**：
  - 3GPP TS 24.011 / TS 23.040 PDU 编解码（GSM-7 / UCS-2 中文 / 字母发件人 Alphanumeric Sender ID）。
  - 支持 SIP `MESSAGE` / `RP-DATA` 重传去重与 **UDH 长短信自动合并**，iMessage 风格气泡展示与一键复制。
- **Wi-Fi 语音通话（呼出 + 呼入）与默认自动录音**：
  - 零 NDK：直接调用 Android 内置 `MediaCodec` 实现 **AMR-WB (16kHz)** / **AMR-NB (8kHz)** + RFC 4867，并支持 **G.711 PCMU/PCMA** 回退。
  - RTP 媒体流直通外层 ePDG ESP 隧道，内置 **80ms 序排自适应 Jitter Buffer**、丢包平滑隐藏（PLC）、硬件 AEC 回声消除与降噪、`URGENT_AUDIO` 实时线程。
  - 支持 `100rel (PRACK)`、RFC 3312 QoS 前置条件（`UPDATE`）、早期媒体、静音/免提切换及**通话中 DTMF 按键键盘**。
  - **默认双边自动通话录音**：同步混录本机麦克风与对方语音为 16-bit PCM WAV，App 内直接回放管理，并同步导出到 `Music/SIMToolCallRecords`。
- **Apple iOS / SIMHub 风格界面**：
  - 5 个独立底部 Tab（`Wi-Fi 短信` · `Wi-Fi 通话` · `SIM 状态` · `快捷设置` · `网络诊断`），原生支持 **浅色模式 + iOS 深色模式（Dark Mode）**。
- **SIM / IMS 诊断与快捷设置**：
  - 查看双卡驻网/信号/APN/IMS 实时状态、ePDG DNS 检测、IMS 日志抓取、隐藏系统设置快捷入口与 Root 快捷开关。

---

## 协议栈架构

```mermaid
flowchart LR
    SIM["本机 SIM 卡槽 (su 1001 / radio)"] --> IKE["IkeV2Client (IKEv2 + EAP-AKA)"]
    IKE --> ESP["EspTunnel (外层 ePDG ESP + 内层 Gm ESP)"]
    ESP <--> EPDG["运营商 ePDG (UDP 500 / 4500)"]
    ESP <--> SIP["ImsSipClient (REGISTER / MESSAGE / INVITE)"]
    SIP --> SMS["SmsPduCodec (SMS-over-IP + 长短信合并)"]
    SIP --> CALL["ImsCallSession (呼出 / 呼入 / PRACK / QoS)"]
    CALL --> RTP["RtpAudioEngine (MediaCodec AMR-WB/NB + G.711 + 80ms JB)"]
    RTP <--> ESP
    RTP --> REC["CallRecorder (双边同步 WAV 自动录音)"]
```

---

## 系统与环境兼容性

| 项目 | 支持范围 |
|---|---|
| **Android 版本** | Android 8.0 (API 26) ~ Android 15 (API 35)（已适配 Android 13 通知权限、Android 12+ `setCommunicationDevice`、Android 14/15 `foregroundServiceType` 与 Edge-to-Edge） |
| **Root 方案** | Magisk、KernelSU、APatch（自动探测 `su 1001` / `su -u 1001` / `su 2000` / `su`） |
| **依赖体积** | 零第三方依赖、零 NDK，编译产物仅约 **140 KB** |
| **运营商要求** | SIM 卡需开通运营商 VoWiFi 业务，且当前网络可正常访问对应 `epdg.epc.mncXXX.mccXXX.pub.3gppnetwork.org` |

---

## 快速编译

无需 Gradle，仅需 **JDK 11/17+**、**Android SDK (platform 34 + build-tools 34.0.0)** 与 **Python 3**：

### Windows (PowerShell)
```powershell
$env:JAVA_HOME = "C:\path\to\jdk-17"
$env:ANDROID_HOME = "C:\path\to\android-sdk"
powershell -ExecutionPolicy Bypass -File .\build.ps1
```

### Linux / macOS
```bash
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk
bash ./build.sh
```

编译产物位于：`app/build/outputs/apk/debug/sim-toolbox-debug.apk`（仓库同时内置 GitHub Actions 自动编译工作流）。

---

## 使用提示

1. 安装 APK 并授予 **Root 权限**、**电话状态**、**通知** 与 **录音** 权限。
2. 在 **「Wi-Fi 短信」** 页选择目标卡槽，点击 **「启动 Wi-Fi Calling 在线」**。
3. 注册返回 `SIP/2.0 200 OK` 后即可收发 Wi-Fi 短信，或切换到 **「Wi-Fi 通话」** 页拨打/接听语音电话。
4. 如需彻底避免与蜂窝漫游混用，可先开启 **飞行模式** 再单独打开 **Wi-Fi**。

---

## 致谢与声明

- 协议实现严格遵循 3GPP TS 24.302 / TS 33.203 / TS 24.229 / TS 23.040 / TS 24.011 与 RFC 7296 / 4303 / 3261 / 3310 / 3312 / 4867 标准，并参考了开源项目 [VoAny](https://github.com/pccr10001/VoAny) 的纯 Java IMS 与 `MediaCodec` 语音设计思路。
- 本项目仅供学习研究 3GPP VoWiFi / IMS 协议与个人合法自用，请遵守当地法律法规及运营商服务条款。
