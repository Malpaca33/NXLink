# NXLink 2.4 · 通用安卓 ↔ Mac 近场剪贴板与高速隔空投送

**面向主流 Android 10–16（含 HarmonyOS 2–4.2）与 Apple Silicon Mac（macOS 13.0+，M1–M6+）的开源近场互联方案：零云端、免登录、断网可用，支持双向剪贴板互通与全格式高速隔空投送。**

---

## 核心能力（v2.4）

- **全主流平台兼容**：
  - Android：`minSdk 29`（Android 10–16，兼容华为 Pura 70 等 HarmonyOS 2–4.2 机型；不支持纯血 HarmonyOS NEXT 5.0+），内置 `arm64-v8a` / `armeabi-v7a` / `x86` / `x86_64` 四架构。
  - macOS：`arm64` 原生 Swift 6（`macOS 13.0+`，适配全部 Apple Silicon M1–M6+），集成于菜单栏 `Lainux`。
- **剪贴板双向同步（A + B 并存，全机型可靠）**：
  - **Mac → 手机**：后台全自动同步文本与图片。
  - **手机 → Mac（方案 A · 零权限通用）**：在任意 App 长按选中文字点菜单 **「发到 Mac」**（`ACTION_PROCESS_TEXT`），或下拉通知栏点 **「推送剪贴板」** / 控制中心添加 **「推送到 Mac」** 磁贴（独立 `taskAffinity` 1ms 透明页，读完即关不跳主界面）。
  - **手机 → Mac（方案 B · Shizuku 全自动）**：若手机启用了 Shizuku 并授权 NXLink，自动切为后台零点击全自动同步。
  - **Mac 端即刻入库**：手机同步来的文本与图片直接写入 `Lainux` 剪贴板历史库（标注来源设备名），并做 SHA-256 防回声去重。
- **全双工高速隔空投送（热切换 + 校验门禁）**：
  - 支持照片、视频、PDF、ZIP、APK 及任意格式多文件同传；收发记录逐文件独立展示（带异步缩略图、默认折叠 3 条、顶部一键展开/折叠）。
  - 三级通道自动竞速：**USB 高速隧道（通过 `127.0.0.1:5037` ADB SmartSocket，绕过校园/企业 Wi-Fi AP 隔离，实测 25–35 MB/s）** / **同 Wi-Fi & Tailscale TCP** / **BLE 5.0 2M PHY 离线兜底（单批 ≤ 100 MB，16 KB 分片）**。
  - 支持**传输中途热插 USB 加速**与**热拔 USB 无缝降级蓝牙续传**；严格要求接收端完成落盘与 SHA-256 校验并回传 `StreamAck(verified=true)` 后才判定发送成功。
- **X25519 前向保密端到端加密**：每次连接临时协商 Curve25519 会话密钥，结合配对码与 HKDF-SHA256 派生密钥，全链路 ChaCha20-Poly1305（256 位 AEAD）加密。
- **访达快速操作与原生面板**：Mac 端在访达右键文件可直接「隔空投送到 <设备名>」；`Lainux` 主窗支持剪贴板与手机互联原地无跳动切换。

---

## 快速上手

1. **Mac 端**：点击菜单栏 `Lainux` → 开启「手机同步」→ 进入「手机互联」面板 → 点击「扫码配对」或复制「配对码」。
2. **Android 端**：打开 `NXLink` → 右上角点「配对」扫码或粘贴配对码 → 点「保存并重连」。
3. **后台保活**：在系统多任务界面下拉锁定 `NXLink`，可防止锁屏断连。
4. **隔空投送**：
   - **手机 → Mac**：在 NXLink 点「批量隔空投送」，或在相册/微信分享选「隔空投送到 Mac」；Mac 自动保存至 `~/Downloads/NXLink` 并弹出访达定位。
   - **Mac → 手机**：在访达右键文件选「隔空投送到 <设备名>」，或在 `Lainux` 手机互联面板拖入/选择文件；手机端媒体自动入相册 `DCIM/NXLink`。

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
cd /Users/mac/Projects/macOS本机工具箱/lainux
bash src/scripts/build.sh
src/build/Lainux.app/Contents/MacOS/Lainux --self-test
```

---

## 配套文档

- [项目地图](MAP.md)
- [产品需求 PRD v3.0](docs/product/PRD.md)
- [5 样本一手竞品调研](docs/ref/competitor-research-handwritten-5.md)
- [核心架构决策 ADR-001](docs/decisions/proposed/ADR-001-sync-core-and-transport.md)
- [安全模型说明](docs/SECURITY.md)
- [历史架构白皮书 v2.0](00_文档/20261206_ARCH_核心架构与安全白皮书_v2.0_Review.md)

---

## Companion Ecosystem · 配套开源生态

NXLink 与 **[1124](https://github.com/Malpaca33/1124)**（Apple Silicon Mac 原生蓝牙语音输入 + 14 键遥控器映射工具）共同组成**零云端、本地优先的 macOS 近场互联工具套件**：
- **NXLink**：解决 Android / HarmonyOS ↔ macOS 的离线剪贴板互通、USB ADB SmartSocket（25–35 MB/s）与 BLE 5.0 2M PHY 隔空投送。
- **[1124](https://github.com/Malpaca33/1124)**：解决 macOS 下低延迟 BLE ATVV 语音直采、本地 Metal GPU Qwen3-ASR 离线转写与 14 键硬件映射。

---

## Help Wanted · 社区共建与悬赏难题

欢迎熟悉 **CoreBluetooth / Android BLE / L2CAP CoC / 跨端传输协议** 的开发者一起攻克以下核心问题：

1. **BLE 离线兜底通道提速（重点难题）**：当前离线蓝牙通道基于 BLE 5.0 2M PHY + 16 KB 分片，在跨平台 GATT MTU 协商、连接间隔（Connection Interval）调度及无丢包流控上仍有较大吞吐优化空间，欢迎提出 L2CAP CoC（Connection-Oriented Channels）或双通道流水线优化方案。
2. **隐藏边界测试用例征集**：欢迎补充弱网/AP 隔离切换、热插拔 USB 瞬断续传、超大单文件/万级小文件批传、各品牌 Android ROM 后台保活与剪贴板权限边界的自动化测试用例。
3. 直接在 [Issues](https://github.com/Malpaca33/NXLink/issues) 认领或提交 PR！
