# NXLink · 手机与 Mac 近场同步

一句话：零云端、端到端加密的 Android ↔ Mac 近场剪贴板互通与高速隔空投送。

## 当前状态（v2.4）

- **兼容性**：Android 10–16（`minSdk 29`，含 HarmonyOS 2–4.2，4 架构）↔ Apple Silicon Mac（`macOS 13.0+`，M1–M6+）。
- **Mac 端**：已完整并入 **Lainux**（`/Applications/Lainux.app`），提供毛玻璃「手机互联」面板、访达右键快速投送、ADB SmartSocket USB 高速隧道及手机同步记录直写剪贴板库。
- **手机端**：`NXLinkAndroid` 支持 A+B 双模同步（免权限选字「发到 Mac」/ 通知栏与控制中心 1ms 透明瞬推 + Shizuku 全自动后台同步）与 USB/Wi-Fi/Tailscale/BLE 热切换多文件隔空投送。

## 代码入口

- Mac 端：`/Users/mac/Projects/macOS本机工具箱/lainux/src/Sources/Lainux/NXLink/`
  - `NXLinkBridge.swift` / `BleServer.swift` / `AirDropManager.swift` / `AdbClient.swift` / `PhoneLinkPanel.swift`
- Android 端：`NXLinkAndroid/app/src/main/java/com/nxlink/app/`
  - `ble/BleProximityClient.kt` / `transfer/AirDropManager.kt` / `clipboard/ClipboardProvider.kt` / `service/NXLinkDaemonService.kt` / `service/PushClipboardTileService.kt` / `ui/MainActivity.kt` / `ui/PushClipboardActivity.kt`
- 历史归档：`legacy/NXLinkMac_已并入Lainux/`（早期独立菜单栏 App，已停用）

## 核心文档

- [项目总览 README](README.md)
- [产品需求 PRD v3.0](docs/product/PRD.md)
- [5 样本一手竞品调研](docs/ref/competitor-research-handwritten-5.md)
- [核心架构决策 ADR-001](docs/decisions/proposed/ADR-001-sync-core-and-transport.md)
- [安全模型说明](docs/SECURITY.md)
- [历史核心架构白皮书 v2.0](00_文档/20261206_ARCH_核心架构与安全白皮书_v2.0_Review.md)
