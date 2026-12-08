# Laink · 手机与 Mac 近场同步

> 统一产品品牌为 **Laink**（原 `NXLink / Lainux`）。

零云端、端到端加密的 Android ↔ Mac 近场剪切板、轻量验证码通知与多通道文件互传工具。

## 当前状态（v3.0）

- **兼容性**：Android 10–16（`minSdk 29`，含 HarmonyOS 2–4.2，4 架构）↔ Apple Silicon Mac（`macOS 13.0+`，M1–M6+）。
- **核心特性**：6 位纯数字配对码与双端极简安全码（`安全码 NNN NNN`）、真实双向 TCP 探测通道真相协同（`HelloAuthMessage.tcpPort` + `PingPongMessage`）、BLE / RFCOMM 流水线优化 / Wi-Fi 热点并发竞速 / USB ADB SmartSocket 分流、`0x0A` 轻量验证码通知直出 macOS 通知中心。
- **Mac 端**：以 **Laink** 品牌呈现（内置于 `/Applications/Lainux.app` 工程），提供默认置顶可拖放的手机互联面板、访达右键快速投送、原生通知送达与剪切板历史溯源。
- **Android 端**：`NXLinkAndroid`（应用显示名 `Laink`，包名保留 `com.nxlink.app` 平滑升级）提供免权限剪切板瞬推 + 可选 Shizuku 后台全自动同步、轻量通知监听与全格式批量隔空投送。

## 代码与脚本入口

- **Android 端**：`NXLinkAndroid/app/src/main/java/com/nxlink/app/`
  - `protocol/`（`NXLinkProtocol.kt`、`CryptoEngine.kt`）
  - `ble/BleProximityClient.kt` / `transfer/AirDropManager.kt`
  - `clipboard/ClipboardProvider.kt` / `service/`（`NXLinkDaemonService.kt`、`PushClipboardTileService.kt`、`SecureKeyStore.kt` 及通知监听服务）
  - `ui/`（`MainActivity.kt`、`PushClipboardActivity.kt`、`QrScannerActivity.kt`、`ShareReceiveActivity.kt`）
- **Mac 端（独立仓库）**：`/Users/mac/Projects/macOS本机工具箱/lainux/src/Sources/Lainux/NXLink/`
  - `NXLinkProtocol.swift` / `CryptoEngine.swift` / `NXLinkBridge.swift` / `BleServer.swift` / `RfcommServer.swift` / `AirDropManager.swift` / `AdbClient.swift` / `PhoneLinkPanel.swift` / `NXNotificationCenter.swift`
- **联调脚本**：[scripts/e2e_channel_matrix.py](scripts/e2e_channel_matrix.py)
- **历史归档**：本地已忽略目录 `legacy/NXLinkMac_已并入Lainux/`（早期独立菜单栏 App，已停用，不纳入版本库）

## 核心文档

- [项目总览（中文）](README.md) · [Overview (English)](README.en.md)
- [架构与协议规范 v3.0](docs/architecture/ARCHITECTURE.md)
- [产品需求 PRD v3.0](docs/product/PRD.md)
- [核心架构决策 ADR-001](docs/decisions/proposed/ADR-001-sync-core-and-transport.md)
- [安全模型说明](docs/SECURITY.md)
- [5 样本一手竞品调研](docs/ref/competitor-research-handwritten-5.md)
- [界面截图目录](docs/screenshots)
