# NXLink

**让 Android 手机和 Mac 共用一块剪贴板：在手机上复制，走到电脑前直接粘贴；在电脑上复制，回到手机也能直接粘贴。**

NXLink 不经过云端、不需要登录、不要求两台设备连同一个 Wi-Fi。它用蓝牙把两台设备直接连起来，剪贴板内容加密后点对点传输，断网也能用。

---

## 它能做什么

- **文字剪贴板双向同步**：手机 → Mac、Mac → 手机，复制后通常 2 秒内就能在另一端粘贴。
- **蓝牙直连**：Mac 负责广播；手机开启同步后，靠近会自动发现并建立连接，不依赖路由器或服务器。
- **离线可用**：没有网络、没有 Wi-Fi 也能工作，只要两台设备都有蓝牙。
- **加密传输**：会话密钥由 HKDF-SHA256 派生，剪贴板帧用 ChaCha20-Poly1305 加密并校验完整性。
- **靠近即连、远离休眠**：手机根据信号强弱自动进入/退出近场连接，减少无谓耗电。
- **防回环**：两端都不会把刚收到的内容再发回去，避免"复制—同步—再同步"的死循环。
- **说人话的状态**：界面只显示"已连上，就在旁边""把手机拿近电脑一点"这类提示，技术细节收进设置或日志。

一个典型场景：手机收到验证码，坐到电脑前，直接在表单里 `Cmd+V`，不用低头看手机再手打。

---

## 目前状态与限制

当前已在 nubia NX721J（Android 14）与 macOS 15 上完成前台双向文字同步的实机验证。

### 已经可用

| 能力 | 状态 |
|---|---|
| 文字剪贴板双向同步 | 可用（Android 前台运行时已实机验证） |
| 蓝牙近场发现、L2CAP 直连 | 可用 |
| 加密与双向身份校验 | 可用 |
| 断网使用 | 可用 |
| 防回环、心跳保活、自动重连 | 可用 |

### 还没做

| 能力 | 状态 |
|---|---|
| 手机锁屏 / 切到后台时同步 | **未实现**。Android 14 限制后台读取剪贴板，当前必须让 NXLink 停留在前台 |
| 图片剪贴板 | **未实现**，计划走 Wi-Fi/局域网文件通道 |
| 文件传输、系统分享面板入口 | **未实现** |
| 二维码配对、多设备、剪贴板历史互看 | **未实现**（P2） |
| 敏感内容过滤（密码、验证码） | **未实现**，密码/验证码等文本目前不做特殊处理 |

### 已知限制

- **后台同步需要 Shizuku**：下一阶段（T3）计划接入 Shizuku，用 ADB 权限在后台读取剪贴板，免 Root，但需要用户额外安装并授权。**当前版本尚未包含这一能力**，不装 Shizuku 时只能前台同步。
- **只支持纯文本**：单条上限 32 KB，超长内容目前直接跳过且没有提示；富文本只取纯文本。
- **一次只配一台电脑**：换电脑需要重新配对，暂不支持多设备列表。
- **平台限定**：Android 14 及以上（`minSdk 34`）；macOS 端随 Lainux 提供，要求 macOS 15 及以上、Apple Silicon。不支持 Windows / Linux / iPhone。
- **厂商省电策略**：部分系统（如 MyOS）可能冻结后台服务，需要把 NXLink 加入电池白名单。
- **配对码明文落盘**：目前保存在 Android `SharedPreferences` / macOS `UserDefaults`，尚未迁入 Keystore / Keychain。详见 [安全说明](docs/SECURITY.md)。
- **通知会显示预览**：手机常驻通知会展示最近几条同步记录的摘要，敏感场景请自行留意。
- **当前是开发构建**：仓库目前只提供 debug 构建方式，未附带签名的正式安装包，也未上架应用商店。

---

## 截图

> 以下图片尚未作为正式截图引用，**没有伪造或生成占位图**。补图时请先打码配对码、设备名称和真实剪贴板内容。

| 文件 | 应展示的内容 |
|---|---|
| `docs/screenshots/phone-idle.png` | 手机端首页：小黄怪兽图标、当前状态、「开启同步」按钮。更多连接态与配对弹窗截图见 `docs/screenshots/`。 |

截图建议使用真机 + 真实 macOS 菜单栏，将图片放入下列路径后，再把本节改成实际的图片引用。

---

## 安装与构建

### Android 端

**环境要求**

- JDK 17
- Android SDK Platform 35（`compileSdk = 35`）
- Android 14 及以上、支持 Bluetooth LE 的手机
- 项目使用 Gradle 8.9、AGP 8.7.3、Kotlin 2.0.21、Jetpack Compose（Material 3）

**构建 debug APK**

```bash
cd NXLinkAndroid
./gradlew :app:assembleDebug
```

产物：

```text
NXLinkAndroid/app/build/outputs/apk/debug/app-debug.apk
```

**安装到手机**（在 `NXLinkAndroid/` 目录下执行）

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

如果本机没有配置 `ANDROID_HOME`，请在 `NXLinkAndroid/local.properties` 中写入 SDK 路径（该文件已被 `.gitignore` 忽略，不要提交）：

```properties
sdk.dir=/path/to/Android/sdk
```

**首次运行**

1. 授予蓝牙扫描/连接和通知权限。
2. 打开蓝牙。
3. 在「设置」中粘贴 Mac 端复制的配对码。
4. 回到首页点「开启同步」。

**运行协议测试**

```bash
cd NXLinkAndroid
./gradlew :app:testDebugUnitTest
```

测试覆盖 HKDF 派生、AEAD 布局、粘包/半包、帧字段、超长拒绝等协议层逻辑，不依赖手机。

**构建 release 包**

```bash
./gradlew :app:assembleRelease
```

当前没有配置签名，产物未签名，不能直接分发；正式发布前需要补充签名配置。

### macOS 端（Lainux 集成）

macOS 端**不在本仓库内**，它已经并入 Lainux 这个菜单栏 App（Lainux 使用独立仓库发布）。本仓库的 `legacy/` 只保留早期独立菜单栏版本的存档，已停止维护。

**环境要求**

- macOS 15 及以上，Apple Silicon（arm64）
- Xcode Command Line Tools（Swift 6）
- 蓝牙可用

**构建 Lainux**

在 Lainux 仓库根目录执行：

```bash
bash src/scripts/build.sh
```

产物为 `src/build/Lainux.app`。首次启动需允许蓝牙权限；辅助功能权限是 Lainux 的粘贴/划词功能所需，与 NXLink 的蓝牙通道无关。

**集成到其它 Lainux 源码副本**

NXLink 的 macOS 实现随 Lainux 发布，位于 Lainux 仓库的 `src/Sources/Lainux/NXLink/`，包含四个文件：

- `NXLinkProtocol.swift` — 协议常量、帧编解码、JSON 模型
- `CryptoEngine.swift` — HKDF-SHA256、HMAC 鉴别、ChaCha20-Poly1305
- `BleServer.swift` — BLE 广播、GATT/PSM、L2CAP、握手与心跳
- `NXLinkBridge.swift` — 与 Lainux 剪贴板、菜单、设置对接

如果你维护的是另一份 Lainux 源码副本：

1. 确认上述四个文件位于 `src/Sources/Lainux/NXLink/`；
2. 确认 `src/scripts/build.sh` 中 `swiftc` 的文件列表包含这四个文件；
3. 重新执行 `bash src/scripts/build.sh`。

**在 Mac 上开启同步**

1. 点击菜单栏的 Lainux 图标。
2. 点「手机同步：未开启」，使其变为开启状态。
3. 再点「复制手机配对密钥」，把配对码发到手机（手动粘贴，不要发到公开渠道）。
4. 手机端连接成功后，菜单会显示当前状态和手机名称。

### 配对与使用

1. Mac：Lainux 菜单 → 开启「手机同步」→「复制手机配对密钥」。
2. 手机：打开 NXLink → 右上角「设置」→ 粘贴配对码 →「保存」。
3. 手机：回到首页 →「开启同步」。
4. 两台设备靠近，状态变为「已连上，就在旁边」。
5. 在任意一端复制文字，到另一端粘贴即可。

> 配对码就是两端共享的 32 字节主密钥的 Base64 文本，等同于"这块剪贴板的钥匙"。不要截图、不要提交到 Git、不要发到群聊。怀疑泄露时，请清除 Lainux 偏好设置中的配对密钥项，让 Mac 重新生成一对新密钥，再在手机端重新粘贴配对。

---

## 工作原理（开发者向）

```text
Android（NXLink）                                  Mac（Lainux）
┌─────────────────────┐                     ┌─────────────────────┐
│ Jetpack Compose UI  │                     │ 菜单栏 / 剪贴板历史  │
│ 前台服务 + 通知      │                     │ NXLinkBridge        │
│ BLE 扫描 → 读 PSM    │  GATT / L2CAP CoC   │ BLE 广播 + GATT     │
│ L2CAP 发起连接       │ ←───────────────→   │ L2CAP 服务端        │
│ 三步 HELLO_AUTH      │                     │ 三步 HELLO_AUTH     │
│ HKDF → 会话密钥      │                     │ HKDF → 会话密钥     │
│ ChaCha20-Poly1305    │                     │ ChaCha20-Poly1305   │
└─────────────────────┘                     └─────────────────────┘
```

- **发现与连接**：Mac 常驻广播自定义 GATT 服务；手机扫描到后读取 PSM 特征，先停止扫描，再发起 L2CAP CoC 连接（避免射频争抢导致握手超时）。
- **握手**：三步 `HELLO_AUTH`。双方交换 16 字节随机数，用 HKDF-SHA256 从 32 字节主密钥派生 32 字节会话密钥；随后用 HMAC-SHA256 互相验证对端设备 ID。握手帧不含剪贴板内容。
- **数据传输**：自定义 8 字节大端帧头（魔数 `NX`、版本、帧类型、载荷长度）+ JSON 载荷；剪贴板帧整体用 ChaCha20-Poly1305 加密，布局为 `nonce(12) ‖ ciphertext ‖ tag(16)`。
- **保活**：20 秒心跳，60 秒无入站数据判定断连；断线后按退避策略重连。
- **近场判断**：对 RSSI 做指数平滑，强于 -65 dBm 进入 ACTIVE，弱于 -75 dBm 持续 15 秒退回 STANDBY。
- **防回环**：写入剪贴板前先记录内容 SHA-256，本地轮询命中即丢弃，不再回传。

协议与加密细节见 [docs/SECURITY.md](docs/SECURITY.md)。

---

## 目录结构

```text
NXLink_手机与Mac剪贴板/
├── README.md                     # 本文件
├── LICENSE                       # MIT 许可证
├── MAP.md                        # 项目入口与五分钟验收
├── 00_文档/                      # PRD、关键决策、开源参考、堵点清单、阶段报告
├── docs/
│   ├── SECURITY.md               # 加密设计与安全边界
│   └── screenshots/              # README 截图（占位清单见上）
├── NXLinkAndroid/                # Android 客户端（Kotlin + Jetpack Compose）
│   ├── app/src/main/java/com/nxlink/app/
│   │   ├── protocol/             # 帧编解码、HKDF、HMAC、ChaCha20-Poly1305
│   │   ├── ble/                  # 扫描、GATT 读 PSM、L2CAP、握手、心跳
│   │   ├── clipboard/            # 剪贴板读取接口（当前仅前台实现）
│   │   ├── service/              # 前台常驻服务、通知、本地配置
│   │   └── ui/                   # Compose 界面
│   ├── app/src/test/             # 协议一致性测试
│   └── design/                   # 图标源文件
├── legacy/
│   └── NXLinkMac_已并入Lainux/   # 早期独立 macOS 端（已停用，仅存档）
├── 20261205_DOC_NXLink-T1-macOS近场剪贴板交付说明_v1.0_Review.md
└── 20261205_DOC_NXLink-T2-Android近场剪贴板交付说明_v1.0_Review.md
```

macOS 端源码不在本仓库，位于 Lainux 的 `src/Sources/Lainux/NXLink/`。`legacy/` 中的独立版本不再更新。

---

## 安全说明

- 剪贴板内容只在两台已配对设备之间传输，**不经过任何服务器，不做云同步，不收集账号信息**。
- 传输使用 ChaCha20-Poly1305 认证加密；会话密钥每次连接重新派生，不长期复用。
- 配对码（主密钥）只在本地保存，当前为明文存储，尚未接入系统密钥库；这是已知待改进项。
- 当前版本不发起任何互联网或局域网请求；Android 清单中的 `INTERNET` 权限是为未来的文件通道预留，现有代码未使用。
- debug 构建包含一个仅用于联调的广播接收器（`com.nxlink.app.DEBUG_SET_CLIP`），release 构建不包含；不要把 debug 包当正式版分发。

完整威胁模型、密钥派生参数和已知边界见 [docs/SECURITY.md](docs/SECURITY.md)。

如果发现安全问题，请先私下联系维护者（GitHub Security Advisory 或仓库公开后的私下渠道），不要在公开 issue 中附带配对码、设备标识或剪贴板内容。

---

## 开源协议

本项目采用 **MIT License** 发布，版权归 **NXLink contributors** 所有。

你可以自由使用、修改、分发、商用，但需保留版权声明和许可声明；软件按"现状"提供，不附带任何担保。完整条款见 [LICENSE](LICENSE)。

### 参考与致谢

设计过程中参考过 [adb-ble](https://github.com/ShubhamJ010/adb-ble)（无 License，仅借鉴后台读取思路）、[Clipsync](https://github.com/WinShell-Bhanu/Clipsync)（MIT）、[LocalSend](https://localsend.org)（MIT）、[KDE Connect](https://kdeconnect.kde.org)（GPL）等项目的公开资料。**本项目未复制上述项目的源代码**；GPL 项目仅用于思路参考，MIT 项目如后续借用代码会保留其版权声明。
