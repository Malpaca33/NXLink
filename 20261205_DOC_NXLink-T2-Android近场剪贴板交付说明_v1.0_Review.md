# NXLink v1 · 工单 T2 交付说明

| 项目 | 内容 |
| :--- | :--- |
| 工程路径 | `/Users/mac/Projects/NXLink/NXLinkAndroid` |
| 对应工单 | T2 · NX721J BLE 近场连接前台服务与前台剪贴板闭环 |
| 契约基线 | T0 全局冻结协议契约 |
| 构建环境 | JDK 17 (Temurin) · Gradle 8.9 · AGP 8.7.3 · Kotlin 2.0.21 · compileSdk 35 / minSdk 34 |
| 实机 | nubia Z60 Ultra（NX721J，Android 14 / MyOS），USB 调试 |
| APK | `app/build/outputs/apk/debug/app-debug.apk`（24 MB，sha256 `83799327…`） |
| 状态 | Review（前台剪贴板闭环已实机跑通；后台同步留待 T3） |

## 一、交付文件

```text
NXLinkAndroid/
├── settings.gradle.kts        # 阿里云 + repo1 镜像（本机 repo.maven.apache.org TLS 握手被中断）
├── build.gradle.kts
├── gradle.properties
├── gradlew / gradlew.bat / gradle/wrapper/
└── app/
    ├── build.gradle.kts
    └── src/
        ├── main/AndroidManifest.xml
        ├── main/java/com/nxlink/app/
        │   ├── protocol/NXLinkProtocol.kt   # T0 常量、帧编解码、粘包解码器、JSON 模型、STREAM_CHUNK
        │   ├── protocol/CryptoEngine.kt     # 手写 RFC 5869 HKDF、HMAC 鉴别、ChaCha20-Poly1305
        │   ├── ble/BleProximityClient.kt    # 扫描 / RSSI 滞回 / GATT 读 PSM / L2CAP / 三步握手 / 心跳
        │   ├── clipboard/ClipboardProvider.kt # 接口 + 前台实现（防回环）
        │   ├── service/NXLinkDaemonService.kt # connectedDevice 前台服务 + DaemonState
        │   └── ui/MainActivity.kt           # Compose 控制台
        └── debug/                            # 仅 debug 构建：DebugClipboardReceiver（联调钩子）
```

## 二、T0 契约落地对照

| 契约条目 | 实现位置 | 要点 |
| :--- | :--- | :--- |
| 帧头 / 大端序 | `FrameCodec` / `FrameDecoder` | 每处显式 `ByteOrder.BIG_ENDIAN`；魔数/版本/帧型/`>300000` 全部抛错断连 |
| HKDF-SHA256 | `CryptoEngine.deriveSessionKey` | 手写 `hkdfExtract`+`hkdfExpand`，`salt = macNonce‖androidNonce`，`info="NXLink-v1-SessionKey"`，`L=32` |
| 双向鉴别 | `BleProximityClient.handleHello` | step2 校验 Mac 对 **本机 deviceId** 的 HMAC；step3 回传对 **Mac deviceId** 的 HMAC |
| ChaCha20-Poly1305 | `CryptoEngine.seal/open` | JCE 的 `doFinal` 只给 `ct‖tag`，发前前置 12B nonce、收后先切 12B |
| PSM 特征读取 | `readPsmViaGatt` | 2 字节大端 → `(b0<<8)|b1`，实测 192 |
| 骁龙避坑铁律 | `startSession` | `createInsecureL2capChannel` 前必 `stopScan()` |
| RSSI 滞回 | `handleScanResult` | EMA α=0.3；≥-65 → ACTIVE；< -75 连续 15s → STANDBY |
| 写并发 | `writeMutex: Mutex` | 心跳帧与剪贴板帧串行写，不交叉 |
| 防死循环 | `ForegroundClipboardProvider` | 先落 `lastAppliedSha256` 再写剪贴板；本地轮询命中即丢弃 |
| 心跳 | `startHeartbeat` | 20s ping / 60s 无入站断连 |

## 三、实机验证记录

1. `gradle :app:assembleDebug` → **BUILD SUCCESSFUL，0 warning**。
2. `adb install -r` 成功；`BLUETOOTH_SCAN/CONNECT`、`POST_NOTIFICATIONS` 已授予；前台服务通知常驻（id=1001）。
3. 手机日志实测：
   ```text
   命中近场阈值，开始读取 PSM 并建立 L2CAP：C8:89:F3:B5:AA:17
   读到 PSM=192（大端 2 字节），GATT 保持连接以承托 L2CAP 的 ACL
   L2CAP 已连接，开始三步 HELLO_AUTH
   双向鉴别通过，进入 ACTIVE，开始剪贴板同步
   ```
4. Mac 侧对应日志：
   ```text
   已应答 PSM 读取：0x00 0xC0（大端）
   已回送 step 2（macNonce=…）
   双向鉴别通过，会话密钥就绪，进入加密同步
   状态 → 已连接：NX721J
   ```
5. **手机 → Mac**：写入手机剪贴板后 2s 内 Mac `pbpaste` 得到同样内容（ASCII 与 UTF-8 均验证，Mac 侧按字节计数一致）。
6. **Mac → 手机**：Mac 写剪贴板后 3s 内手机剪贴板变为同样中文文本（`当前剪贴板：Mac到手机-204707`）。
7. **防回环**：远端写入后本机轮询命中 `lastAppliedSha256`，两端均无回弹重发。
8. **稳定性**：ACTIVE 后静置 95s 无断连（20s 心跳正常）；断连可自动回 STANDBY 并按指数退避重连。

## 四、过程中修掉的两个真问题

1. **GATT 关闭拆掉 ACL，连带杀 L2CAP**：最初读完 PSM 就 `gatt.close()`，导致 L2CAP 建立后 0.65s 必断。改为「GATT 保持连接直到会话结束」，实测稳定。
2. **ACTIVE 期间并发扫描**：WCN785x 在 L2CAP 会话建立后继续扫描会拆链路。改为「连接态不扫描」，远场判定由「L2CAP 断开 → STANDBY → 低占空比扫描」承担（协议允许）。
3. **macOS App Nap 挂起守护进程**：用 `open` 启动（LaunchServices）后，空闲的 LSUIElement 进程被 App Nap 挂起，广播停摆、手机无法发现。已在 `main.swift` 持有 `ProcessInfo.beginActivity(...)` 常驻令牌，复测 `open` 启动后 6s 内重连成功。

## 五、已知限制（T3 处理）

- Android 14/15 限制后台读取剪贴板：**只有 App 在前台（窗口有焦点）时才能读**。因此 T2 的自动上传仅在 App 打开时生效；后台读取由 T3 的 Shizuku / LSPosed 后端接管。
- 手机 → Mac 的验证走 debug 专用广播写剪贴板（`com.nxlink.app.DEBUG_SET_CLIP`），release 包不包含该组件。
- 图片 / 文件剪贴板（>32KB）与 `TRANSFER_OFFER` 帧在 T2 收到时仅打日志忽略，由 T4 接管。

## 六、常用命令

```bash
cd /Users/mac/Projects/NXLink/NXLinkAndroid
./gradlew :app:assembleDebug
~/Library/Android/sdk/platform-tools/adb install -r app/build/outputs/apk/debug/app-debug.apk
~/Library/Android/sdk/platform-tools/adb logcat -s NXLinkService:V NXLinkBLE:V NXLinkClip:V
```
