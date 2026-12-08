# NXLink v3.0 架构与协议规范

- **版本**：v3.0
- **日期**：2026-12-08
- **关联文档**：[产品需求 PRD v3.0](../product/PRD.md) · [核心架构决策 ADR-001](../decisions/proposed/ADR-001-sync-core-and-transport.md) · [安全说明](../SECURITY.md)

---

## 一、系统总体架构

NXLink 采用纯近场、零云端的双端原生架构：Android 端为独立应用（`NXLinkAndroid`，`minSdk 29`，支持 Android 10–16 与 HarmonyOS 2–4.2，覆盖 4 种 CPU 架构），macOS 端以原生 Swift 6 + AppKit 模块集成于 `Lainux`（`macOS 13.0+`，Apple Silicon）。

```mermaid
flowchart LR
    subgraph Android["Android (NXLinkAndroid)"]
        AUI["MainActivity / QrScannerActivity"]
        ACLIP["ClipboardProvider (免权限 + 可选 Shizuku)"]
        ANOTIF["NXNotificationListenerService (验证码与白名单过滤)"]
        AKS["SecureKeyStore (Android Keystore AES-256-GCM)"]
    end

    subgraph Transport["安全与三级传输层 (X25519 PFS + ChaCha20-Poly1305)"]
        BLE["BLE 5.0 2M PHY (控制面 / 文本剪贴板 / 0x0A 轻量通知)"]
        WIFI["Wi-Fi LAN / Hotspot / Tailscale TCP (常规图片与文件)"]
        USB["USB ADB SmartSocket (大文件与批量高速投送)"]
    end

    subgraph macOS["macOS (Lainux 内置 NXLink 模块)"]
        MUI["PhoneLinkPanel / 访达快速操作"]
        MCLIP["NXLinkBridge (双向剪贴板 + SHA-256 防回声)"]
        MNOTIF["UNUserNotificationCenter (原生通知中心 + 一键复制验证码)"]
        MKC["macOS Keychain"]
    end

    Android <--> BLE <--> macOS
    Android <--> WIFI <--> macOS
    Android <--> USB <--> macOS
```

---

## 二、配对、密钥派生与视觉安全指纹（v3.0）

### 1. 主密钥与配对方式
- **向后兼容**：完整保留 32 字节 Base64 `masterKey` 与二维码扫码配对。
- **6 位纯数字配对码（v3.0 新增）**：输入前去除空白与连字符并校验 `^\d{6}$`，按 RFC 5869 确定性派生 32 字节主密钥：

```text
masterKey = HKDF-SHA256(
  ikm  = UTF8(pin6),
  salt = UTF8("NXLink-PIN6-Salt-v1"),
  info = UTF8("NXLink-PIN6-MasterKey-v1"),
  L    = 32
)
```

### 2. 双端视觉安全指纹
双端在配对页与已连接状态栏展示一致的视觉指纹，用于人工核验无中间人篡改：

- **静态配对指纹**（基于 32 字节 `masterKey`）：
  ```text
  digest = SHA256(UTF8("NXLink-Fingerprint-v1:") || masterKey)
  数字校验码 = format("%03d %03d", u32 / 1000, u32 % 1000)   // u32 = bigEndianUInt32(digest[0..3]) % 1_000_000
  十六进制短标 = uppercaseHex(digest[4..7]) 格式化为 XXXX-XXXX
  ```
- **会话指纹**（基于当前活跃的 32 字节 PFS `sessionKey`）：
  ```text
  sDigest = SHA256(UTF8("NXLink-SessionFP-v1:") || sessionKey)
  会话校验码 = 同上 6 位数字格式 NNN NNN
  ```

### 3. X25519 前向保密握手与存储
每次建连独立生成临时 Curve25519 密钥对与 16 字节随机数，通过三步 `HELLO_AUTH` 完成双向鉴别，握手后立即销毁临时私钥：

```mermaid
sequenceDiagram
    participant Phone as "Android (NXLink)"
    participant Mac as "macOS (Lainux)"

    Note over Phone: 生成临时 X25519 密钥对 (a, A) 与 16B androidNonce
    Phone->>Mac: HELLO_AUTH step=1 (deviceId, androidNonce, A)
    Note over Mac: 生成临时 (b, B) 与 16B macNonce，计算 ecdhSecret = X25519(b, A)
    Note over Mac: sessionKey = HKDF-SHA256(masterKey || ecdhSecret, macNonce || androidNonce, "NXLink-v2-PFS-SessionKey")
    Mac->>Phone: HELLO_AUTH step=2 (deviceId, macNonce, B, HMAC(sessionKey, "AUTH:" + androidId))
    Note over Phone: 计算 ecdhSecret = X25519(a, B)，常量时间验签后销毁 a
    Phone->>Mac: HELLO_AUTH step=3 (HMAC(sessionKey, "AUTH:" + macId))
    Note over Mac: 常量时间验签后销毁 b，进入 ChaCha20-Poly1305 加密会话
```

- **帧级认证加密**：除 `HELLO_AUTH` 外全部帧使用 ChaCha20-Poly1305（256 位 AEAD），载荷布局为 `nonce(12B) || ciphertext(N) || tag(16B)`。
- **静态密钥保管**：macOS 使用系统 Keychain，Android 使用 Keystore（AES-256-GCM 硬件密钥加密）。

---

## 三、传输通道分工与热点协商（v3.0）

| 通道 | 职责边界 | 典型速率与特性 |
|---|---|---|
| **USB ADB SmartSocket**（`127.0.0.1:5037`） | 大文件与批量文件高速投送 | 绕过校园网、企业网与热点 AP 隔离，实测 25–35 MB/s |
| **Wi-Fi / Hotspot / Tailscale TCP** | 常规图片与文件互传 | 局域网 30–80 MB/s，手机热点可达数 MB/s；分片上限 240 KB |
| **BLE 5.0 2M PHY（L2CAP CoC / GATT）** | 控制面、剪贴板文本、`0x0A` 轻量通知（仅离网兜底） | 永远在线、低功耗；Service UUID `7E400001-…`，不再硬扛常规图片与文件 |

### 热点与多网卡协商策略
1. **全量可用 IPv4 宣告**：采集并通告本机全部可用 IPv4 地址（`en*`、`bridge*`、`utun*`/Tailscale、`172.20.10.x` iPhone 个人热点、`192.168.x.x`、`10.x.x.x`），按局域网与热点优先于 VPN 排序。
2. **并发竞速探测**：传输协商与通道升级时对全部候选 IP 并发发起 TCP 连接，单次连接超时收紧至 1.5–2.0 秒，取首个可用连接，避免串行超时误退回慢速蓝牙。
3. **禁止永久锁死 BLE**：单次 Wi-Fi 探测失败不锁死蓝牙通道；每次新文件传输或网络接口变化（macOS `NWPathMonitor` / Android `ConnectivityManager.NetworkCallback`）自动重新探测 Wi-Fi 与 USB。
4. **AP 隔离识别与自诊**：若双端处于同网段（如 iPhone 个人热点 `172.20.10.x`）但所有 TCP 探测均超时或被拒，界面明确标注活跃通道（`USB` / `Wi-Fi` / `BLE`）并给出重连探测入口与隔离提示。
5. **热切换与完整性门禁**：支持传输中途热插 USB 加速与热拔降级续传；接收端落盘并完成 SHA-256 校验、回传 `STREAM_ACK(verified=true)` 后才确认成功。

---

## 四、二进制帧协议与 `0x0A` 轻量通知同步

### 1. 通用帧结构
8 字节大端帧头：`magic("NX", 2B) | version(0x01, 1B) | type(1B) | payloadLen(4B) | payload`（单帧载荷上限 `300,000` 字节，心跳间隔 20 秒、超时 60 秒）。

| 代码 | 帧类型 | 加密 | 用途 |
|---|---|---|---|
| `0x01` | `HELLO_AUTH` | 否 | 三步 X25519 + HMAC 双向握手 |
| `0x02` | `CLIP_INLINE` | 是 | 内联剪贴板同步（文本上限 32 KB，SHA-256 防回声） |
| `0x03` | `TRANSFER_OFFER` | 是 | 文件投送邀约与候选地址通告 |
| `0x04` | `TRANSFER_DECISION` | 是 | 接收端接受或拒绝决定 |
| `0x05` | `STREAM_CHUNK` | 是 | 二进制文件流分片 |
| `0x06` | `STREAM_ACK` | 是 | 落盘与 SHA-256 校验确认 |
| `0x07` | `PING_PONG` | 是 | 连接保活心跳 |
| `0x08` | `TRANSFER_UPGRADE` | 是 | 传输中途通道升级协商 |
| `0x09` | `TRANSFER_CANCEL` | 是 | 取消当前传输 |
| `0x0A` | `NOTIFICATION_SYNC` | 是 | v3.0 轻量通知与验证码同步 |

### 2. `0x0A` 轻量通知同步（v3.0）
- **UTF-8 JSON 载荷结构**：
  ```json
  {
    "id": "<string>",
    "packageName": "<string>",
    "appName": "<string>",
    "title": "<string>",
    "body": "<string>",
    "otpCode": "<string|null>",
    "timestampMs": 1733660000000,
    "isOtp": true
  }
  ```
- **Android 端克制过滤**：通过 `NXNotificationListenerService` 捕获通知，默认关闭（零后台开销）；开启后默认仅放行命中中英文验证码正则（4–8 位验证码，排除手机号与日期）或用户白名单的应用，忽略常驻、低优先级及自身通知，并执行 10 秒内容去重。
- **macOS 端原生送达**：`NXLinkBridge` 按 `id` 与 10 秒内容窗口去重后，调用 `UNUserNotificationCenter` 推送至 macOS 原生通知中心；检测到 `otpCode` 时附带「复制验证码」快捷按钮，点击写入系统剪贴板并屏蔽回声回传。
