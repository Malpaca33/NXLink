# NXLink 2.1 · 通用安卓 ↔ Mac 近场剪贴板与高速隔空投送

**面向所有 Android 14+ 手机与 macOS 15+（Apple Silicon）的开源近场互联方案——零云端、免登录、断网可用：双向后台剪贴板互通 + 全格式批量高速隔空投送。**

---

## 核心能力（v2.1）

- **全机型通用**：适配所有 **Android 14+（BLE 5.0+）** 手机与 **macOS 15+（Apple Silicon）**，无厂商或机型绑定（已在 nubia NX721J / Android 16 实机全链路验证）。
- **后台全局剪贴板双向同步**：手机在微信、浏览器或桌面复制后 2 秒内直达 Mac；Mac 复制文字或截图自动同步到手机。通过 Shizuku 纯 `Parcel` Binder 通道实现 Android 14–16 后台零崩溃读取。
- **全双工高速隔空投送（支持收发并发与缩略图）**：支持照片、视频、PDF、ZIP、APK 及任意格式批量互传；收发采用独立并发队列与独立进度卡（带小缩略图预览），互不阻塞。三级通道自动竞速：**USB 高速隧道（绕过公共 Wi-Fi AP 隔离，实测瞬间直达）** / **同 Wi-Fi & Tailscale TCP** / **BLE 5.0 2M PHY 离线兜底**。
- **X25519 前向保密端到端加密**：每次连接临时协商 Curve25519 椭圆曲线密钥（安全强度等同 RSA-3072），结合配对码与 HKDF-SHA256 派生会话密钥，全链路 ChaCha20-Poly1305（256 位 AEAD）加密；Android 端配对码存入硬件 Keystore，macOS 端以 `0600` 仅本用户可读文件落盘（零 Keychain 密码弹窗）。
- **Mac 端原生毛玻璃「手机互联」面板**：集成于菜单栏 `Lainux`，单主窗平滑切换（带弹性动效与返回剪贴板按钮），支持拖拽批量投送、实时速率与缩略图、配对二维码及「推送剪贴板（含敏感密钥）」双击确认。
- **收完即见与防误触**：手机收到的照片/视频存入 `DCIM/NXLink` 并触发相册即时刷新，App 内置带缩略图的「已收文件」一键打开；最近同步支持单击展开全文、大号独立复制图标；清空与敏感推送均配二次确认；常驻通知栏采用 `正文预览【Mac·17:24】` 格式并附「复制最新」按钮。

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
