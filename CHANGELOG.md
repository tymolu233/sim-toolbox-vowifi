# Changelog

## v1.2.0

- 纯 Java 用户态 VoWiFi：ePDG IKEv2 + EAP-AKA/AKA'、双层 IPsec ESP（外层隧道 + 内层 Gm）、IMS SIP 注册。
- Wi-Fi 短信：SMS-over-IP、GSM-7/UCS-2/字母发件人、UDH 长短信合并、重传去重。
- Wi-Fi 语音：呼出/呼入，AMR-WB/AMR-NB（MediaCodec）+ G.711 回退，80ms Jitter Buffer，PRACK/UPDATE/QoS 前置条件，DTMF。
- 默认双边自动通话录音（WAV，应用内回放，导出到 `Music/SIMToolCallRecords`）。
- iOS 风格 UI（5 个 Tab，浅色/深色模式）。
- 兼容性：Android 8–15（通知权限、前台服务类型、Edge-to-Edge、`setCommunicationDevice`），Magisk / KernelSU / APatch 自动 `su` 回退。
- 开源脚手架：`build.ps1` / `build.sh`、GitHub Actions、MIT 许可证；已清理个人与运营商硬编码数据。

## 已验证 / 未验证

- 已在 Vodafone UK / VOXI 上实测：注册、收发短信、呼出通话与录音。
- 其他运营商未实测，仅按标准协议实现。
- v1.2.0 APK 未能通过 ADB 重新安装验证（设备报 `device unauthorized`，需在手机上确认 USB 调试授权）。

## 已知限制

- 需要 Root；SIM 需开通 VoWiFi；部分运营商不支持 `SUBSCRIBE reg`（返回 489，不影响短信）。
- 使用 ePDG 的 UDP 4500 时偶有超时重传。
