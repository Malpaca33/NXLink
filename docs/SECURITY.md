# Laink（原 NXLink / Lainux）安全说明

> 统一产品品牌已更新为 **Laink**（原 `NXLink / Lainux`）。本文保留 v1.0 初始安全基线审计记录；v3.0 已升级 X25519 前向保密握手、Android Keystore / macOS Keychain 托管、6 位短码 HKDF 派生与 `安全码 NNN NNN` 核验，最新协议细节请同步参阅 [架构与协议规范 v3.0](architecture/ARCHITECTURE.md)。

本文说明 Laink 的加密设计、密钥保管方式、威胁模型和已知边界。面向想了解"数据到底安不安全"的用户，以及要审计实现的开发者。

基线版本对应 Android `versionName 1.0.0`（`versionCode 1`）与原 Lainux 内置的 NXLink 模块。

---

## 一、设计目标

1. **数据不出两台设备**：没有云端中转、没有账号体系、没有遥测；剪切板内容只通过近场通道点对点传输。
2. **同一房间内不可被旁路窃听**：即使别人也在扫蓝牙，也拿不到明文。
3. **未配对设备连不上**：没有配对码就无法派生正确的会话密钥，也无法通过双向身份校验。
4. **内容不被篡改**：每个加密帧都带 Poly1305 认证标签，校验失败即断开。

### 非目标

Laink 不试图防御以下情况：

- 已经解锁你手机/电脑的人直接查看屏幕或剪切板；
- 拿到配对码的人（配对码 = 主密钥，等同于钥匙）；
- 系统级恶意软件、Root/Xposed 模块、被攻陷的操作系统；
- 蓝牙射频层干扰、拒绝服务、流量分析（设备标识、连接时间等元数据仍可能被观察到）；
- 你主动把剪切板内容发到第三方应用或云端。

---

## 二、密钥与配对码

### 主密钥（MasterKey）

- 长度：**32 字节**，由 macOS 端使用系统安全随机源生成。
- 形式：以 Base64 文本呈现，就是界面上的「配对码」。
- 传递：由用户手动从 Mac 复制到手机，**不经过服务器、不写入日志、不进入二维码**（v1.0 基线记录；v3.0 已支持 6 位纯数字短码与扫码配对）。
- 作用：不是直接用来加密每条消息，而是作为 HKDF 的输入密钥材料（IKM），为每次连接派生独立会话密钥。

### 会话密钥派生（HKDF-SHA256）

每次连接使用双方新生成的随机数派生会话密钥：

```text
ikm   = MasterKey（32 字节）
salt  = macNonce（16 字节） ‖ androidNonce（16 字节）   // Mac 的随机数在前
info  = "NXLink-v1-SessionKey"
L     = 32 字节
```

- 两端都实现 RFC 5869 的 `extract` + `expand`，并用逐字节一致性测试对齐。
- 会话密钥**只在内存中使用**，连接结束即丢弃，不落盘。
- 由于 nonce 每次连接都不同，同一对设备在不同会话中得到不同密钥。

### 配对码的本地保管

| 平台 | 存储位置 | 保护方式 | 基线现状（v1.0） |
|---|---|---|---|
| Android | `SharedPreferences` 文件 `nxlink_prefs`，键 `master_key_b64` | `MODE_PRIVATE`；应用 `allowBackup=false`，不进入系统备份 | v1.0 明文（v3.0 已迁入 Android Keystore AES-256-GCM） |
| macOS | `UserDefaults`，键 `lainux.nxLinkMasterKey` | 仅当前用户可读的偏好设置域 | v1.0 明文（v3.0 已迁入 macOS Keychain） |

补充说明：

- macOS 端保留了从旧独立版 `com.nxlink.mac` 偏好域中的 `com.nxlink.mac.masterKeyBase64` 键迁移主密钥的逻辑，避免老用户重新配对。
- 两端都不会把配对码写入日志；日志只记录状态、字节数、PSM/设备标识等技术信息，**不记录剪切板明文**。
- 配对码泄露后的处置：重新生成主密钥并在手机端重新配对；旧主密钥随即失效。

---

## 三、连接与身份鉴别

### 发现与建连

1. Mac 常驻广播自定义 GATT 服务（Service UUID `7E400001-…`）。
2. 手机扫描到设备后，读取 PSM 特征（`7E400002-…`），拿到 L2CAP 动态端口。
3. 手机先停止扫描，再发起 L2CAP CoC 连接，避免蓝牙与 Wi-Fi/扫描争抢射频导致握手超时。

### 三步 HELLO_AUTH

| 步骤 | 发送方 | 内容 | 校验 |
|---|---|---|---|
| 1 | Android | `deviceId`、`androidNonce`、`role="android"`、`authHmacB64=null` | Mac 记录 nonce 与设备 ID |
| 2 | Mac | `macNonce`、`HMAC-SHA256(sessionKey, "AUTH:" + androidDeviceId)` | Android 用自己派生的会话密钥复算并比对 |
| 3 | Android | `HMAC-SHA256(sessionKey, "AUTH:" + macDeviceId)` | Mac 复算并比对 |

- 使用**常量时间比较**，避免通过响应时间猜测 HMAC。
- 双方只有在步骤 2/3 都通过后才进入 ACTIVE 状态并开始同步剪切板。
- `HELLO_AUTH` 帧本身不加密，但只包含设备标识、随机数和 HMAC，**不包含剪切板内容**；没有主密钥无法伪造出正确的 HMAC。
- 设备标识是随机生成的稳定 ID（Android 为 `nx721j-` 前缀 + 随机串，Mac 为 `lainux-` + UUID），不是硬件序列号，也不含 MAC 地址。

---

## 四、传输加密

### 帧格式

```text
magic(2) = "NX" | version(1) = 0x01 | type(1) | payloadLen(4, 大端) | payload
```

- 固定 8 字节帧头，所有多字节整数显式使用大端序。
- `payloadLen > 300000` 直接判为非法并断开，避免内存滥用。
- 除 `HELLO_AUTH` 外，所有帧的载荷都经过认证加密。

### ChaCha20-Poly1305

- 每条消息使用 **12 字节随机 nonce**，由系统安全随机源生成。
- 组合布局：`nonce(12) ‖ ciphertext(N) ‖ tag(16)`，接收端先切出 nonce 再解密。
- 不使用 AAD；帧类型与长度由外层帧头承载，解析时严格校验。
- 认证标签校验失败会抛出异常并断开连接，不会把未通过校验的数据写入剪切板。
- 明文上限：剪切板内联文本 32 KB（`32,768` 字节），超过则跳过，不发送。

### 防回环与去重

- 写入剪切板前先记录内容的 SHA-256；本地轮询到相同摘要时直接丢弃，不再回传。
- 对同一段内容重复复制不会重复发送，减少无意义流量。
- 这套机制同时避免两端"收到→再发→再收"的无限循环。

### 心跳与断连

- 20 秒发送一次 `PING_PONG`；60 秒没有收到任何入站数据即判定超时并断开。
- 断线后回到待机/广播状态，按退避策略重连；重连会重新走完整的 nonce + HKDF + HMAC 流程，不复用旧会话密钥。

---

## 五、本地数据与隐私

- **Android**：最近 3 条同步记录只保存在进程内存（`DaemonState`），应用退出即丢失；不建立剪切板历史数据库。
- **macOS**：Laink 收到的文本会写入系统剪切板，并进入本机 SQLite 剪切板历史（数据目录保留 `~/Library/Application Support/Lainux` 以平滑兼容）；如需清理，请使用菜单栏中的「清空未固定剪切板」。
- **通知预览**：Android 常驻通知会显示最近几条同步记录的方向和内容摘要。锁屏可见性由系统通知设置决定；敏感场景建议在系统设置中关闭该应用的通知内容预览。
- **调试后门**：debug 构建包含 `com.nxlink.app.DEBUG_SET_CLIP` 广播接收器，用于联调时写入剪切板；它只存在于 `src/debug/`，release 构建不包含。**不要把 debug APK 当作正式版分发。**
- **日志**：两端日志只记录状态、字节数、错误类型，不记录剪切板明文。

---

## 六、已知限制与风险

1. **物理距离不是认证**：蓝牙信号强度只用于省电与连接策略，不构成安全边界；真正阻止未授权设备的是主密钥、X25519 握手与 HMAC 校验。
2. **已配对端即信任端**：任何持有主密钥的设备都能连接并读写剪切板；当前没有设备白名单、逐次确认或权限分级。
3. **敏感内容过滤边界**：密码管理器标记的敏感内容需谨慎核验，建议敏感密码场景手动清理剪切板历史。
4. **元数据可见**：同一空间的观察者可以看到 BLE 广播、设备标识和连接起止时间，只是看不到剪切板明文。
5. **通知与历史泄露面**：通知预览、macOS 本机剪切板历史都可能在本机留下内容副本，需要用户自行管理。
6. **依赖系统与厂商策略**：Shizuku（可选用于后台读取）被系统杀死后后台同步会回退至免权限手动瞬推；厂商省电策略也可能冻结服务。这些属于可用性问题，不改变加密设计。

---

## 七、安全审计建议

如果要独立验证实现，建议从以下入口开始：

- Android：`NXLinkAndroid/app/src/main/java/com/nxlink/app/protocol/CryptoEngine.kt`、`NXLinkProtocol.kt`、`ble/BleProximityClient.kt`
- macOS：原 Lainux 仓库 `src/Sources/Lainux/NXLink/CryptoEngine.swift`、`NXLinkProtocol.swift`、`BleServer.swift`
- 协议一致性测试：`NXLinkAndroid/app/src/test/java/com/nxlink/app/ProtocolParityTest.kt`

重点核对：

1. HKDF 的 salt 顺序是否为 `macNonce ‖ androidNonce` 及对应 `info`（v2/v3 PFS 为 `NXLink-v2-PFS-SessionKey`）；
2. AEAD 组合布局是否为 `nonce ‖ ciphertext ‖ tag`，接收端是否正确切分；
3. 双向 HMAC 的输入是否为对端设备 ID，是否使用常量时间比较；
4. 帧长、帧型、魔数、版本校验是否在解密前完成；
5. 防回环标记是否在写入剪切板**之前**落下。

---

## 八、报告安全问题

请通过 GitHub Security Advisory（仓库发布后可用）或维护者公开的私下渠道报告，**不要**在公开 issue 中附带：

- 真实配对码 / 主密钥；
- 设备序列号、MAC 地址、完整设备 ID；
- 真实剪切板内容、验证码、密码；
- 可复现的完整攻击链细节（先私下沟通，修复后再公开）。

我们会在确认问题后尽快回复，并在修复说明中致谢（如你愿意署名）。
