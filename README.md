[简体中文](README.md) · [English](README.en.md)

# Laink v3.0 · 通用安卓 ↔ Mac 近场同步工具

> 统一产品品牌为 **Laink**（原 `NXLink / Lainux`；为保障老用户平滑升级，Android 包名 `com.nxlink.app`、二进制协议魔数 `NX` 及 macOS 本地数据目录保持兼容不变）。

**面向主流 Android 10–16（含 HarmonyOS 2–4.2）与 Apple Silicon Mac（macOS 13.0+）的开源近场互联方案：零云端、免登录、断网可用，聚焦双向剪切板、轻量验证码通知与多通道文件互传。**

---

## 核心能力（v3.0）

- **全主流平台兼容**：
  - Android：`minSdk 29`（Android 10–16，兼容 HarmonyOS 2–4.2，不支持纯血 HarmonyOS NEXT 5.0+），覆盖 `arm64-v8a` / `armeabi-v7a` / `x86` / `x86_64` 四架构。
  - macOS：`arm64` 原生 Swift 6 + AppKit（`macOS 13.0+`，适配 Apple Silicon M1–M6+），菜单栏统一显示为 `Laink`（原 `Lainux`）。
- **6 位短码配对与极简安全码**：
  - 支持扫码配对、6 位纯数字配对码（HKDF-SHA256 确定性派生）并向后兼容 32 字节 Base64 主密钥。
  - 双端已连接主卡片统一展示清晰易读的 6 位数字安全码（`安全码 NNN NNN`），两端一致即可直观确认 X25519 前向保密与 ChaCha20-Poly1305 端到端加密。
- **双向剪切板互通（A + B 双模，免权限可用）**：
  - **Mac → 手机**：后台全自动同步文本与图片。
  - **手机 → Mac（方案 A · 零权限通用）**：任意 App 长按选字点「发到 Mac」（`ACTION_PROCESS_TEXT`），或下拉通知栏 / 控制中心磁贴一键瞬推。
  - **手机 → Mac（方案 B · Shizuku 进阶）**：授权 Shizuku 后自动升级为后台无感全自动同步。
  - **溯源与去重**：Mac 端写入 `Laink` 剪切板历史并标注来源设备与时间，全程 SHA-256 防回声。
- **轻量通知与验证码同步（`0x0A`）**：
  - 默认关闭、零后台开销；开启后默认仅放行含验证码或白名单应用通知，经加密帧直达 macOS 原生通知中心，支持通知内一键复制验证码且不触发回声。
- **实测双向通道真相与三级分工**：
  - **双向 TCP 实探同步**：握手与心跳阶段通过 `HelloAuthMessage.tcpPort` 与 `PingPongMessage`（`reportedChannel` / `apIsolated`）执行 1.5 秒真实双向 TCP 可达性探测并同步结果，杜绝「手机显示 Wi-Fi、Mac 显示蓝牙」的状态错位；校园网（`10.x.x.x`）或 iPhone 热点（`172.20.10.x`）存在 AP 隔离时，如实标注 `蓝牙 · Wi-Fi隔离` 并提示切换热点 / USB / Tailscale。
  - **BLE 5.0 + 经典蓝牙 RFCOMM 流水线优化**：BLE 负责控制面、剪切板文本与轻量通知；离网文件兜底走经典蓝牙 RFCOMM（macOS 异步 `writeAsync` 4–8 MTU 并发流水线 + Android 64 KB 缓冲分片，传输期间暂缓非必要 BLE 心跳降低 2.4 GHz 争抢）。
  - **Wi-Fi / 热点 / Tailscale TCP**：常规图片与文件互传，并发竞速探测全部本机 IPv4，单次探测失败不锁死蓝牙。
  - **USB ADB SmartSocket（`127.0.0.1:5037`）**：大文件与批量高速投送（实测 25–35 MB/s），绕过 AP 隔离，支持中途热插拔续传与强制 SHA-256 落盘校验。
- **Mac 端默认置顶浮窗拖放**：
  - `Laink` 手机互联面板打开时默认开启置顶（`Pin`），点击访达选择文件并拖拽进面板不会自动隐藏，随时支持取消置顶或 `Esc` / `⌘W` 关闭。

---

## 快速上手

1. **Mac 端**：打开菜单栏 `Laink` → 开启「手机同步」→ 进入「手机互联」面板 → 查看 6 位数字配对码或切换二维码。
2. **Android 端**：打开 `Laink` → 点击「配对」输入 6 位数字码或扫码 → 核对双端 `安全码 NNN NNN` 一致即可开始同步。
3. **可选开启验证码通知**：在 Android 端开启通知同步开关并授权通知使用权，手机验证码将直达 macOS 通知中心。
4. **隔空投送**：
   - **手机 → Mac**：在 `Laink` 批量选择或通过系统分享选「隔空投送到 Mac」，文件落入 `~/Downloads/NXLink` 并自动访达定位。
   - **Mac → 手机**：在访达右键文件选「隔空投送到 <设备名>」或直接拖入默认置顶的手机互联面板，媒体自动入相册 `DCIM/NXLink`。

---

## 构建与测试

### Android 端
```bash
cd NXLinkAndroid
./gradlew :app:testDebugUnitTest :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### macOS 端（原 Lainux 工程集成）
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

Laink（原 NXLink / Lainux）与 **[1124](https://github.com/Malpaca33/1124)**（Apple Silicon Mac 原生蓝牙语音输入 + 14 键遥控器映射工具）共同组成零云端、本地优先的 macOS 近场互联工具套件：
- **Laink**：Android / HarmonyOS ↔ macOS 离线剪切板、轻量验证码通知与 USB / Wi-Fi / 蓝牙文件互传。
- **[1124](https://github.com/Malpaca33/1124)**：macOS 低延迟 BLE ATVV 语音直采、本地 Metal GPU 离线转写与 14 键硬件映射。

---

## Help Wanted · 社区共建

欢迎熟悉 **CoreBluetooth / Android BLE / RFCOMM / L2CAP CoC / 跨端传输协议** 的开发者参与：
1. **蓝牙离线兜底提速**：跨平台 GATT MTU、RFCOMM 流水线流控与 L2CAP CoC 吞吐调优。
2. **复杂网络与机型边界测试**：AP 隔离热点切换、热插拔 USB 瞬断续传、多品牌 Android ROM 后台保活与剪切板边界用例。
3. 直接在 [Issues](https://github.com/Malpaca33/NXLink/issues) 认领或提交 PR。
