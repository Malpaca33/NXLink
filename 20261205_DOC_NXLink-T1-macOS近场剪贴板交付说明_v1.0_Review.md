# NXLink v1 · 工单 T1 交付说明

| 项目 | 内容 |
| :--- | :--- |
| 工程路径 | `/Users/mac/Projects/NXLink/NXLinkMac` |
| 对应工单 | T1 · macOS 端 Swift 菜单栏守护进程与 BLE L2CAP 文本剪贴板闭环 |
| 契约基线 | 《NXLink v1 双端近场剪贴板与跨网隔空投送工程规范书》T0 全局冻结协议契约 |
| 本机环境 | macOS 15.8.2 (24H232) · Apple Swift 6.1.2 · Command Line Tools SDK |
| 状态 | Review（待真机 NX721J 联调后转 Locked） |

## 一、交付文件清单（与工单一致，无额外依赖）

```text
NXLinkMac/
├── Package.swift                 # swift-tools-version 6.0，Swift 6 语言模式，零第三方依赖
├── Info.plist                    # LSUIElement=true + NSBluetoothAlwaysUsageDescription
├── build_app.sh                  # swift build -c release → 最小 .app → codesign - 本地临时签名
└── Sources/NXLinkMac/
    ├── NXLinkProtocol.swift      # T0 常量、帧头、7 种 JSON Schema、STREAM_CHUNK 编解码
    ├── CryptoEngine.swift        # HKDF-SHA256、HMAC 鉴别、ChaCha20-Poly1305、FrameStreamDecoder、自检
    ├── MacClipboard.swift        # 350ms changeCount 轮询、防回环锁、文本读写
    ├── BleServer.swift           # 广播 / 动态 PSM / L2CAP 独立 RunLoop、3 步 HELLO_AUTH、心跳
    └── main.swift                # NSStatusItem 菜单栏、MasterKey 生成与复制、暂停、退出
```

## 二、T0 契约落地对照

| 契约条目 | 落地位置 | 实现要点 |
| :--- | :--- | :--- |
| Service UUID `7E400001-…` | `NXLinkProtocol.serviceUUIDString` | 广播与 GATT 注册同源，避免字面量漂移 |
| PSM 特征 `7E400002-…` | `BleServer.configureStack` | `CBMutableCharacteristic(value: nil, properties: [.read])`，PSM 在 `didReceiveRead` 中动态以大端 2 字节填入 |
| 帧头 8 字节 | `NXFrameParser.parseHeader` | 魔数/版本/帧型非法、`payloadLen > 300000` 一律抛错断连 |
| 大端序 | `NXFrame.encoded`、`NXStreamChunkCodec` | 显式 `UInt32.bigEndian` / 逐字节移位，不依赖平台字节序 |
| HKDF-SHA256 | `CryptoEngine.deriveSessionKey` | `ikm=masterKey`，`salt=macNonce‖androidNonce`（Mac 在前），`info="NXLink-v1-SessionKey"`，`L=32` |
| 双向鉴别 | `L2CAPConnection.handleHello` | step2 = HMAC(sessionKey, `"AUTH:"+androidId`)；step3 = HMAC(sessionKey, `"AUTH:"+macId`)，常量时间比较 |
| ChaCha20-Poly1305 | `CryptoEngine.seal/open` | 显式拼接 `nonce(12)‖ciphertext‖tag(16)`，无 AAD |
| HELLO_AUTH 明文 | `HelloAuthMessage.encode(to:)` | step1 的 `authHmacB64` 必须输出 JSON `null`（非省略键），自检覆盖 |
| CLIP_INLINE ≤32KB | `MacClipboard.pollOnMain` + `ClipInlineMessage` | 超限不外发，留待 T4 高速流 |
| 防死循环 | `MacClipboard` | 先落 `lastAppliedSha256` 再写 `NSPasteboard`；本地轮询命中即丢弃 |
| PING_PONG 20s | `L2CAPConnection.heartbeatTick` | 20s 心跳，60s 无入站数据判定超时断连 |

## 三、本地验证记录（2026-12-05）

### 1. 编译与打包

```bash
./build_app.sh
```

- `swift build -c release` 通过，**0 warning / 0 error**（Swift 6 严格并发模式）。
- 产物 `build/NXLinkMac.app`（432K，arm64），`codesign --verify --deep --strict` 输出 `valid on disk`。
- `Info.plist` 通过 `plutil -lint`。

### 2. 协议字节层自检（无需手机）

```bash
./build/NXLinkMac.app/Contents/MacOS/NXLinkMac --self-test
```

42 项断言覆盖：HKDF 与手写 RFC 5869 实现逐字节一致、salt 顺序敏感性、AEAD 布局与篡改检测、HMAC 双向鉴别、粘包/半包逐块重组（1/3/7/64/512 字节切分）、非法魔数/版本/超长载荷拒绝、JSON 字段名与 `null` 语义、STREAM_CHUNK 大端布局。

结果：**42 通过 / 0 失败**（退出码 0）。

### 3. 运行时冒烟

实际运行 `.app` 可执行文件，日志确认：

```text
[BLE] 蓝牙已就绪，装配 GATT 与 L2CAP
[BLE] GATT 服务注册成功
[BLE] L2CAP 通道已发布 PSM=192（大端字节 0x00 0xC0）
[BLE] 开始广播 7E400001-B5A3-F393-E0A9-E50E24DCCA9E（PSM=192，isAdvertising=false）
[BLE] 广播已确认生效（退避第 1 次探测）
[BLE] 状态 → 广播中，等待手机靠近
```

进程在无 LaunchServices 启动、直接 exec 二进制的情况下稳定存活，菜单栏图标与首次密钥弹窗正常。

## 四、本机无法自证的部分（需 NX721J 完成）

macOS 不会把**本机**外设的广播回报给**本机** Central（已实测：扫描能看到周围 6 台 BLE 设备，唯独看不到自己），因此以下三项必须在手机上用 nRF Connect 或 T2 App 验收：

1. 扫描可见 `7E400001` 服务；
2. 读取 `7E400002` 得到 2 字节非零 PSM（本机实测 PSM=192，即 `0x00 0xC0`）；
3. 三步 HELLO_AUTH + 双向文本秒贴。

配套探针已放在 `/tmp/nxprobe/`（以 Android 身份扫描→读 PSM→建 L2CAP→握手→加密文本收发），可在**另一台 Mac** 上直接运行：

```bash
/tmp/nxprobe/NXLinkProbe.app/Contents/MacOS/NXLinkProbe "<MasterKey Base64>"
```

## 五、给 T2（Android 端）的对接提示

1. 读取 PSM 特征后**必须先 `bluetoothLeScanner.stopScan()` 再 `socket.connect()`**，否则 WCN785x 射频窗口被扫描抢占导致握手超时。
2. Android 作为 L2CAP 发起方，step1/step3 都需带 `role: "android"` 与稳定的 `deviceId`；`authHmacB64` 在两端的 key 分别是"对端 deviceId"。
3. `Cipher.getInstance("ChaCha20-Poly1305")` 的 `doFinal` 只返回 `ciphertext‖tag`，发送前**手动前置 12 字节 nonce**，否则 Mac 端解不出。
4. 我方会在握手完成后立即下发一个 `PING_PONG`（`ping=true`），Android 需回 `ping=false` 的 pong，否则 60s 后判定心跳超时。
5. 手机侧 close 通道后，Mac 会自动回到"广播中"状态，可原地重连，无需重启 App。

## 六、已知取舍

- 本工单只做纯文本内联通道；图片/文件（>32KB）与 `TRANSFER_OFFER` 帧在 T1 收到时打印忽略日志，由 T4 接管。
- 剪贴板轮询固定 350ms，未做自适应退避；后台功耗在 Mac 上可忽略。
- MasterKey 存于 `UserDefaults`（`com.nxlink.mac.*`），未进 Keychain —— 与规格书"Base64 编码存储"一致；若后续要求抗本地取证，可平移到 Keychain 并保持同一 Base64 序列化。
