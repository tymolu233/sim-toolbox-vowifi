# Changelog

## v1.3.0

- 支持 Shizuku 13.1.5。无线调试或 ADB 启动并授权后即可完成 SIM 鉴权与 VoWiFi，Root 不再是必需条件。有 `su` 时仍按 Magisk / KernelSU / APatch 回退；没有 `su` 时，特权 shell 命令转到 Shizuku（ADB 模式为 shell UID 2000）。
- 调试：可强制 SIM 鉴权身份，IMS 日志镜像到 logcat。

## v1.2.0

- 纯 Java 用户态 VoWiFi：ePDG IKEv2 + EAP-AKA/AKA'、双层 IPsec ESP（外层隧道 + 内层 Gm）、IMS SIP 注册。
- Wi-Fi 短信：SMS-over-IP、GSM-7/UCS-2/字母发件人、UDH 长短信合并、重传去重。
- Wi-Fi 语音：呼出/呼入，AMR-WB/AMR-NB（MediaCodec）+ G.711 回退，80ms Jitter Buffer，PRACK/UPDATE/QoS 前置条件，DTMF。
- 默认双边自动通话录音（WAV，应用内回放，导出到 `Music/SIMToolCallRecords`）。
- iOS 风格 UI（5 个 Tab，浅色/深色模式）。
- 兼容性：Android 8–15（通知权限、前台服务类型、Edge-to-Edge、`setCommunicationDevice`），Magisk / KernelSU / APatch 自动 `su` 回退。
- 开源脚手架：`build.ps1` / `build.sh`、GitHub Actions、MIT 许可证；已清理个人与运营商硬编码数据。

## 已验证 / 未验证

- 已在 VOXI（Vodafone UK）+ 小白卡上实测：注册、收发短信、呼出通话与录音。其他运营商、其他卡未测。
- Shizuku（无线调试，shell）已正常用于 SIM 鉴权与 VoWiFi，不依赖 Root。
- 其他运营商未实测，仅按标准协议实现。
- v1.2.0 APK 未能通过 ADB 重新安装验证（设备报 `device unauthorized`，需在手机上确认 USB 调试授权）。

## 已知限制

- 需要已启动并授权的 Shizuku，或 Root，才能调用本机 SIM 鉴权。SIM 需开通 VoWiFi；部分运营商不支持 `SUBSCRIBE reg`（返回 489，不影响短信）。
- 使用 ePDG 的 UDP 4500 时偶有超时重传。
