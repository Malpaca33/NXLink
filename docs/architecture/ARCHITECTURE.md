# Laink v3.0 架构与协议规范

- **产品品牌**：**Laink**（原 `NXLink / Lainux`；为保障无损升级，Android `applicationId` `com.nxlink.app`、`nxlink_prefs`、macOS Keychain 与 `~/Library/Application Support/Lainux` 数据目录以及二进制魔数 `NX` 保持不变）
- **版本**：v3.0
- **日期**：2026-12-08
- **关联文档**：[产品需求 PRD v3.0](../product/PRD.md) · [核心架构决策 ADR-001](../decisions/proposed/ADR-001-sync-core-and-transport.md) · [安全说明](../SECURITY.md)

---

## 一、系统总体架构

Laink 采用纯近场、零云端的双端原生架构：Android 端为独立应用（代码目录 `NXLinkAndroid`，`minSdk 29`，支持 Android 10–16 与 HarmonyOS 2–4.2，覆盖 4 种 CPU 架构），macOS 端以原生 Swift 6 + AppKit 模块集成于原 `Lainux` 工程（`macOS 13.0+`，Apple Silicon），界面统一以 `Laink` 品牌呈现。

```mermaid
flowchart LR
    subgraph Android["Android (Laink / NXLinkAndroid)"]
        AUI["MainActivity / QrScannerActivity"]
        ACLIP["ClipboardProvider (免权限 + 可选 Shizuku)"]
        ANOTIF["NXNotificationListenerService (验证码与白名单过滤)"]
        AKS["SecureKeyStore (Android Keystore AES-256-GCM)"]
    end

    subgraph Transport["安全与多通道传输层 (X25519 PFS + ChaCha20-Poly1305)"]
        BLE["BLE 5.0 2M PHY (控制面 / 文本剪切板 / 0x0A 轻量通知)"]
        RFCOMM["经典蓝牙 RFCOMM (离网文件兜底 · 异步流水线 + 64KB 缓冲)"]
        WIFI["Wi-Fi LAN / Hotspot / Tailscale TCP (双向实探 · 常规图片与文件)"]
        USB["USB ADB SmartSocket (大文件与批量高速投送)"]
    end

    subgraph macOS["macOS (Laink / 原 Lainux 工程)"]
        MUI["PhoneLinkPanel (默认置顶拖放) / 访达快速操作"]
        MCLIP["NXLinkBridge (双向剪切板 + SHA-256 防回声)"]
        MNOTIF["UNUserNotificationCenter (原生通知中心 + 一键复制验证码)"]
        MKC["macOS Keychain"]
    end

    Android <--> BLE <--> macOS
    Android <--> RFCOMM <--> macOS
    Android <--> WIFI <--> macOS
    Android <--> USB <--> macOS
```

### Mac 端默认置顶浮窗交互（`PhoneLinkPanel`）
- 面板顶栏提供置顶切换按钮（`pin.fill` / `pin`），**打开时默认开启置顶（`isPinned = true`）**，用户在访达点选文件并直接拖拽入面板时，窗口绝不因失焦而自动隐藏。
- 点击面板外部仅在 `!isPinned && !pickingFiles && !isDraggingOver` 条件下触发自动收起；同时 `DropZoneView` 将拖放生命周期（`draggingEntered` / `draggingExited` / `performDragOperation`）绑定到 `isDraggingOver` 作为额外保护锁。
- 无论是否置顶，`Esc`、`⌘W`、关闭按钮或点击菜单栏图标始终可立即收起面板。

---

## 二、配对、密钥派生与极简安全码（v3.0）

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

### 2. 极简视觉安全码（`安全码 NNN NNN`）
- 双端已连接主状态卡片统一精简为一枚直观盾牌徽章：**`安全码 NNN NNN`**（基于 32 字节 `masterKey` 确定性派生），移除容易造成普通用户困惑的十六进制尾缀（如 `D645-F0D3`）与重复会话编号。两端 6 位数字一致即可直观确认已处于 X25519 + ChaCha20-Poly1305 端到端加密保护之下；完整配对码与二维码收纳在配对视图内。

```text
digest = SHA256(UTF8("NXLink-Fingerprint-v1:") || masterKey)
安全码 = format("%03d %03d", u32 / 1000, u32 % 1000)   // u32 = bigEndianUInt32(digest[0..3]) % 1_000_000
```

### 3. X25519 前向保密握手与存储
每次建连独立生成临时 Curve25519 密钥对与 16 字节随机数，通过三步 `HELLO_AUTH` 完成双向鉴别，握手后立即销毁临时私钥；握手消息同步携带本端可用地址（`lanIps` / `vpnIps`）及可选的 TCP 监听端口 `tcpPort`：

```mermaid
sequenceDiagram
    participant Phone as "Android (Laink)"
    participant Mac as "macOS (Laink)"

    Note over Phone: 生成临时 X25519 密钥对 (a, A) 与 16B androidNonce
    Phone->>Mac: HELLO_AUTH step=1 (deviceId, androidNonce, A, lanIps, vpnIps, tcpPort)
    Note over Mac: 生成临时 (b, B) 与 16B macNonce，计算 ecdhSecret = X25519(b, A)
    Note over Mac: sessionKey = HKDF-SHA256(masterKey || ecdhSecret, macNonce || androidNonce, "NXLink-v2-PFS-SessionKey")
    Mac->>Phone: HELLO_AUTH step=2 (deviceId, macNonce, B, lanIps, vpnIps, tcpPort, HMAC)
    Note over Phone: 计算 ecdhSecret = X25519(a, B)，常量时间验签后销毁 a
    Phone->>Mac: HELLO_AUTH step=3 (HMAC(sessionKey, "AUTH:" + macId))
    Note over Mac: 常量时间验签后销毁 b，进入 ChaCha20-Poly1305 加密会话并启动双向 TCP 实探
```

- **帧级认证加密**：除 `HELLO_AUTH` 外全部帧使用 ChaCha20-Poly1305（256 位 AEAD），载荷布局为 `nonce(12B) || ciphertext(N) || tag(16B)`。
- **静态密钥保管**：macOS 使用系统 Keychain，Android 使用 Keystore（AES-256-GCM 硬件密钥加密）。

---

## 三、多通道分工、双向实探与 RFCOMM 优化（v3.0）

| 通道 | 职责边界 | 典型速率与特性 |
|---|---|---|
| **USB ADB SmartSocket**（`127.0.0.1:5037`） | 大文件与批量文件高速投送 | 绕过校园网、企业网与热点 AP 隔离，实测 25–35 MB/s |
| **Wi-Fi / Hotspot / Tailscale TCP** | 常规图片与文件互传 | 局域网 30–80 MB/s，手机热点可达数 MB/s；分片上限 240 KB；**仅经真实 TCP 探通后启用** |
| **经典蓝牙 RFCOMM** | 离网或 AP 隔离场景下的文件兜底通道 | macOS `writeAsync` 异步流水线 + Android 64 KB 缓冲分片；界面诚实显示 `蓝牙` |
| **BLE 5.0 2M PHY（L2CAP CoC / GATT）** | 控制面、剪切板文本、`0x0A` 轻量通知 | 永远在线、低功耗；Service UUID `7E400001-…`，不承担常规文件传输 |

### 1. 双向通道真相协同与 AP 隔离如实处理
1. **双向 TCP 端口通告（`HelloAuthMessage.tcpPort`）**：双端在 `HelloAuthMessage` 中携带可选 `tcpPort`（macOS `UInt16?` / Android `Int?`）与全部可用 IPv4 地址（`lanIps`、`vpnIps`，按局域网与热点优先于 VPN 排序），确保手机与 Mac 均可主动探测对方。
2. **1.5 秒真实双向可达性探测**：BLE 握手完成后、网络接口变更（macOS `NWPathMonitor` / Android `ConnectivityManager.NetworkCallback`）或用户触发「重连探测」时，先检测 USB ADB，再对对端 `lanIps` + `vpnIps` + `tcpPort` 并发发起 1.5 秒真实 TCP 连接探测。**严禁仅因本机连着 Wi-Fi 就将活跃通道设为 `Wi-Fi`**。
3. **心跳同步通道真相（`PingPongMessage`）**：在 `PingPongMessage` 中扩展可选字段：
   - `reportedChannel: String?`（取值 `"usb"` / `"wifi"` / `"ble"` / `"isolated"`）
   - `apIsolated: Boolean?`
   双端通过心跳持续对齐实测通道真相，彻底消除「手机显示 Wi-Fi、Mac 显示蓝牙」的双端错位。
4. **校园网 / iPhone 热点 AP 隔离诚实降级**：当双端均存在局域网 IP（如校园网 `10.x.x.x` 或 iPhone 个人热点 `172.20.10.x`）但真实双向 TCP 探测均超时或被拒时，标记 `apIsolated = true`，双端一致降级并诚实展示 `蓝牙 · Wi-Fi隔离`（附紧凑提示建议切换手机热点 / USB / Tailscale），且绝不永久锁死蓝牙，新传输或切网时自动复探。
5. **热切换与完整性门禁**：支持传输中途热插 USB 加速与热拔降级续传；接收端落盘并完成 SHA-256 校验、回传 `STREAM_ACK(verified=true)` 后才确认成功。

### 2. 经典蓝牙 RFCOMM 异步流水线与缓冲优化
为消除早期每 MTU 同步阻塞等待导致的 ~20 KB/s 吞吐瓶颈，双端在 RFCOMM 路径实施联合优化：
- **macOS 端（`RfcommServer.swift`）**：用基于 `rfcommChannelWriteComplete` 流控的异步 `channel.writeAsync` 替代阻塞式 `writeSync` 循环，保持 4–8 个 MTU 分片并发在途；将 `rfcommChannelData` 入站回调派发到独立高优先级串行队列，避免阻塞 IOBluetooth 回调线程。
- **Android 端（`AirDropManager.kt`）**：使用 64 KB `BufferedOutputStream` 与 `BufferedInputStream` 包装 `rfcommSocket` 流，采用 `RFCOMM_CHUNK_BYTES = 65_536` 分片并按帧/批次 flush，消除零碎小包系统调用。
- **2.4 GHz 射频防争抢与诚实命名**：活跃 RFCOMM 文件传输期间暂缓非必要 BLE 心跳帧，降低同一 2.4 GHz 射频上的蓝牙调度冲突；所有用户界面与日志统一使用诚实的 `蓝牙` 命名，不使用夸大速率的误导标签。

---

## 四、二进制帧协议与 `0x0A` 轻量通知同步

### 1. 通用帧结构
8 字节大端帧头：`magic("NX", 2B) | version(0x01, 1B) | type(1B) | payloadLen(4B) | payload`（单帧载荷上限 `300,000` 字节，心跳间隔 20 秒、超时 60 秒）。

| 代码 | 帧类型 | 加密 | 用途 |
|---|---|---|---|
| `0x01` | `HELLO_AUTH` | 否 | 三步 X25519 + HMAC 双向握手，携带 `lanIps` / `vpnIps` / 可选 `tcpPort` |
| `0x02` | `CLIP_INLINE` | 是 | 内联剪切板同步（文本上限 32 KB，SHA-256 防回声） |
| `0x03` | `TRANSFER_OFFER` | 是 | 文件投送邀约与候选地址通告 |
| `0x04` | `TRANSFER_DECISION` | 是 | 接收端接受或拒绝决定 |
| `0x05` | `STREAM_CHUNK` | 是 | 二进制文件流分片 |
| `0x06` | `STREAM_ACK` | 是 | 落盘与 SHA-256 校验确认 |
| `0x07` | `PING_PONG` | 是 | 连接保活心跳，同步可选 `reportedChannel` 与 `apIsolated` 通道真相 |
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
- **macOS 端原生送达**：`NXLinkBridge` 按 `id` 与 10 秒内容窗口去重后，调用 `UNUserNotificationCenter` 推送至 macOS 原生通知中心；检测到 `otpCode` 时附带「复制验证码」快捷按钮，点击写入系统剪切板并屏蔽回声回传。
