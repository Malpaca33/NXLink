[简体中文](README.md) · [English](README.en.md)

# NXLink v3.0 · 通用安卓 ↔ Mac 近场同步工具

**面向主流 Android 10–16（含 HarmonyOS 2–4.2）与 Apple Silicon Mac（macOS 13.0+）的开源近场互联方案：零云端、免登录、断网可用，聚焦双向剪贴板、轻量验证码通知与高速文件互传。**

---

## 核心能力（v3.0）

- **全主流平台兼容**：
  - Android：`minSdk 29`（Android 10–16，兼容 HarmonyOS 2–4.2，不支持纯血 HarmonyOS NEXT 5.0+），覆盖 `arm64-v8a` / `armeabi-v7a` / `x86` / `x86_64` 四架构。
  - macOS：`arm64` 原生 Swift 6 + AppKit（`macOS 13.0+`，适配 Apple Silicon M1–M6+），内置于菜单栏 `Lainux`。
- **6 位短码配对与视觉安全指纹**：
  - 支持扫码配对、6 位纯数字配对码（HKDF-SHA256 确定性派生）并向后兼容 32 字节 Base64 主密钥。
  - 双端实时展示 6 位数字与 8 位短标安全指纹（`NNN NNN · XXXX-XXXX`）及会话指纹，一眼核验 X25519 前向保密与 ChaCha20-Poly1305 端到端加密。
- **双向剪贴板互通（A + B 双模，免权限可用）**：
  - **Mac → 手机**：后台全自动同步文本与图片。
  - **手机 → Mac（方案 A · 零权限通用）**：任意 App 长按选字点「发到 Mac」（`ACTION_PROCESS_TEXT`），或下拉通知栏 / 控制中心磁贴一键瞬推。
  - **手机 → Mac（方案 B · Shizuku 进阶）**：授权 Shizuku 后自动升级为后台无感全自动同步。
  - **溯源与去重**：Mac 端写入 `Lainux` 剪贴板历史并标注来源设备与时间，全程 SHA-256 防回声。
- **轻量通知与验证码同步（`0x0A`）**：
  - 默认关闭、零后台开销；开启后默认仅放行含验证码或白名单应用通知，经加密帧直达 macOS 原生通知中心，支持通知内一键复制验证码且不触发回声。
- **三级通道分工与热点协商优化**：
  - **BLE 5.0**：控制面 + 剪贴板文本 + 轻量通知（离网兜底，不再硬扛常规文件）。
  - **Wi-Fi / 热点 / Tailscale TCP**：常规图片与文件互传；并发竞速探测全部本机 IPv4，适配 iPhone 个人热点与 AP 隔离诊断，单次探测失败不锁死蓝牙。
  - **USB ADB SmartSocket（`127.0.0.1:5037`）**：大文件与批量高速投送（实测 25–35 MB/s），绕过 AP 隔离，支持中途热插拔续传与强制 SHA-256 落盘校验。

---

## 快速上手

1. **Mac 端**：打开菜单栏 `Lainux` → 开启「手机同步」→ 进入「手机互联」面板 → 查看 6 位数字配对码或切换二维码。
2. **Android 端**：打开 `NXLink` → 点击「配对」输入 6 位数字码或扫码 → 核对双端视觉安全指纹一致即可开始同步。
3. **可选开启验证码通知**：在 Android 端开启通知同步开关并授权通知使用权，手机验证码将直达 macOS 通知中心。
4. **隔空投送**：
   - **手机 → Mac**：在 NXLink 批量选择或通过系统分享选「隔空投送到 Mac」，文件落入 `~/Downloads/NXLink` 并自动访达定位。
   - **Mac → 手机**：在访达右键文件选「隔空投送到 <设备名>」或拖入手机互联面板，媒体自动入相册 `DCIM/NXLink`。

---

## 构建与测试

### Android 端
```bash
cd NXLinkAndroid
./gradlew :app:testDebugUnitTest :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### macOS 端（Lainux 集成）
```bash
cd /path/to/lainux
bash src/scripts/build.sh
src/build/Lainux.app/Contents/MacOS/Lainux --self-test
```

---

## 配套文档

- [项目地图](MAP.md)
- [架构与协议规范 v3.0](docs/architecture/ARCHITECTURE.md)
- [产品需求 PRD v3.0](docs/product/PRD.md)
- [核心架构决策 ADR-001](docs/decisions/proposed/ADR-001-sync-core-and-transport.md)
- [安全模型说明](docs/SECURITY.md)
- [5 样本一手竞品调研](docs/ref/competitor-research-handwritten-5.md)

---

## Companion Ecosystem · 配套开源生态

NXLink 与 **[1124](https://github.com/Malpaca33/1124)**（Apple Silicon Mac 原生蓝牙语音输入 + 14 键遥控器映射工具）共同组成零云端、本地优先的 macOS 近场互联工具套件：
- **NXLink**：Android / HarmonyOS ↔ macOS 离线剪贴板、轻量验证码通知与 USB / Wi-Fi / BLE 文件互传。
- **[1124](https://github.com/Malpaca33/1124)**：macOS 低延迟 BLE ATVV 语音直采、本地 Metal GPU 离线转写与 14 键硬件映射。

---

## Help Wanted · 社区共建

欢迎熟悉 **CoreBluetooth / Android BLE / L2CAP CoC / 跨端传输协议** 的开发者参与：
1. **BLE 离线兜底提速**：跨平台 GATT MTU、连接间隔调度与 L2CAP CoC 流控优化。
2. **复杂网络与机型边界测试**：AP 隔离热点切换、热插拔 USB 瞬断续传、多品牌 Android ROM 后台保活与剪贴板边界用例。
3. 直接在 [Issues](https://github.com/Malpaca33/NXLink/issues) 认领或提交 PR。
