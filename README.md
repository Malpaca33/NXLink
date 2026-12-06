# NXLink 2.0 · 安卓与 Mac 近场剪贴板与隔空投送

**不经过云端、不依赖登录、断网也能用：在手机上复制，Mac 直接 `Cmd+V`；在 Mac 上复制文字或截图，手机直接粘贴或入相册；任意照片、视频、文件双向批量隔空投送。**

---

## 核心能力（v2.0）

- **后台全局剪贴板双向同步**：手机在微信、浏览器或桌面复制后，2 秒内直达 Mac；Mac 复制文字/截图，手机自动接收。通过 Shizuku 纯 `Parcel` Binder 通道实现 Android 14–16 后台零崩溃读取。
- **全格式批量高速隔空投送**：支持照片、视频、PDF、ZIP、APK 及任意格式批量互传。同 Wi-Fi / Tailscale 自动走高速 TCP 通道（30–80 MB/s），纯 5G / 无网时自动降级走 **BLE 5.0 2M PHY + 高优先级 L2CAP** 离线通道。
- **X25519 前向保密端到端加密**：每次连接临时协商 Curve25519 椭圆曲线密钥（安全强度等同 RSA-3072），结合配对码与 HKDF-SHA256 派生会话密钥，全链路 ChaCha20-Poly1305（256 位 AEAD）加密；配对码分别存入 **macOS Keychain** 与 **Android Keystore**。
- **Mac 端原生毛玻璃「手机互联」面板**：集成于菜单栏 `Lainux`，支持文件拖拽投送、实时速率与批量进度、配对二维码、以及「推送剪贴板（含敏感密钥）」一键临时放行。
- **收完即见与防误触**：手机收到的照片/视频存入 `DCIM/NXLink` 并自动刷新系统相册，App 内置「已收文件」一键打开；常驻通知栏采用 `正文预览【Mac·17:24】` 格式清晰区分双端；支持熄屏暂停与密码管理器敏感条目拦截。

---

## 快速上手（2 分钟）

1. **Mac 端**：点击菜单栏 `Lainux` → 开启「手机同步」→ 点「打开手机互联面板」→ 点「扫码配对」或「复制配对码」。
2. **Android 端**：打开 `NXLink` → 右上角「设置」→ 粘贴配对码 →「保存并重连」→ 点「开启同步」。
3. **后台全局同步（可选但推荐）**：手机装好 Shizuku 并授权 NXLink，顶部徽章变为绿色「后台全局同步」，切到任意应用均可自动同步。
4. **隔空投送**：
   - **手机 → Mac**：在 NXLink 点「批量隔空投送」，或在相册/微信点分享选「隔空投送到 Mac」。接收文件自动存入 `~/Downloads/NXLink` 并弹出 Finder 定位。
   - **Mac → 手机**：在 `Lainux`「手机互联面板」直接拖入任意多文件，或点击选择；手机端自动入相册/下载并在「已收文件」一键打开。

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
```

---

## 配套文档

- [产品需求 PRD v2.0](00_文档/20261206_PRD_NXLink2.0_v2.0_Review.md)
- [开源生态调研报告 v2.0](00_文档/20261206_RES_开源调研报告_v2.0_Review.md)
- [核心架构与安全白皮书 v2.0](00_文档/20261206_ARCH_核心架构与安全白皮书_v2.0_Review.md)
- [安全模型说明](docs/SECURITY.md)
