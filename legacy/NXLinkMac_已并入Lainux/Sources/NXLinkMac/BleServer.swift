import Foundation
import CoreBluetooth
import CryptoKit

// MARK: - BLE 外设服务端
//
// 职责：
//   1. 广播 7E400001 服务，供 NX721J 硬件级低功耗扫描发现；
//   2. 提供 7E400002 只读特征，动态返回 publishL2CAPChannel 分配到的 PSM（大端 2 字节）；
//   3. 接受 CBL2CAPChannel，交给 L2CAPConnection 在独立线程 RunLoop 上做 3 步 HELLO_AUTH 与加密收发。
final class BleServer: NSObject, CBPeripheralManagerDelegate, @unchecked Sendable {

    enum LinkState: Equatable {

        case stopped
        case waitingForBluetooth
        case advertising
        case handshaking(peerName: String)
        case connected(peerName: String)
        case failed(String)

        var menuTitle: String {
            switch self {
            case .stopped: return "已停止"
            case .waitingForBluetooth: return "等待蓝牙就绪…"
            case .advertising: return "广播中，等待手机靠近"
            case .handshaking(let name): return "握手中（\(name)）"
            case .connected(let name): return "已连接：\(name)"
            case .failed(let reason): return "异常：\(reason)"
            }
        }

        var isConnected: Bool {
            if case .connected = self { return true }
            return false
        }
    }

    // 状态回调均在非主线程触发，调用方自行切回主线程。
    var onStateChanged: (@Sendable (LinkState) -> Void)?
    var onTextReceived: (@Sendable (ClipInlineMessage) -> Void)?
    var onPeerAuthenticated: (@Sendable (_ deviceId: String, _ deviceName: String) -> Void)?

    private let masterKey: Data
    private let localDeviceId: String
    private let localDeviceName: String

    private let cbQueue = DispatchQueue(label: "com.nxlink.mac.corebluetooth")
    private let stateLock = NSLock()

    private var peripheralManager: CBPeripheralManager?
    private var gattService: CBMutableService?
    private var psmCharacteristic: CBMutableCharacteristic?
    private var currentPSM: CBL2CAPPSM = 0
    private var l2capPublished = false
    private var activeConnection: L2CAPConnection?
    private var stagedText: String?
    private var linkState: LinkState = .stopped

    init(masterKey: Data, localDeviceId: String, localDeviceName: String) {
        self.masterKey = masterKey
        self.localDeviceId = localDeviceId
        self.localDeviceName = localDeviceName
        super.init()
    }

    var state: LinkState {
        stateLock.lock()
        defer { stateLock.unlock() }
        return linkState
    }

    var psmValue: CBL2CAPPSM {
        stateLock.lock()
        defer { stateLock.unlock() }
        return currentPSM
    }

    // MARK: 生命周期

    func start() {
        cbQueue.async { [weak self] in
            guard let self else { return }
            guard self.peripheralManager == nil else { return }
            self.updateState(.waitingForBluetooth)
            NXLog.info("BLE", "正在创建 CBPeripheralManager（需要在 .app 包内运行，否则 TCC 会强杀）")
            let manager = CBPeripheralManager(
                delegate: self,
                queue: self.cbQueue,
                options: [CBPeripheralManagerOptionShowPowerAlertKey: false]
            )
            self.peripheralManager = manager
        }
    }

    func stop() {
        cbQueue.async { [weak self] in
            guard let self else { return }
            self.stateLock.lock()
            let connection = self.activeConnection
            self.activeConnection = nil
            self.stateLock.unlock()

            connection?.close(reason: "本机服务停止")
            self.peripheralManager?.stopAdvertising()
            if let service = self.gattService {
                self.peripheralManager?.remove(service)
            }
            if self.currentPSM != 0 {
                self.peripheralManager?.unpublishL2CAPChannel(self.currentPSM)
            }
            self.gattService = nil
            self.psmCharacteristic = nil
            self.peripheralManager = nil
            self.l2capPublished = false
            self.updateState(.stopped)
            NXLog.info("BLE", "蓝牙服务已停止")
        }
    }

    // MARK: 剪贴板外发

    /// 把本机文本通过 L2CAP 发给已认证对端。握手尚未完成时暂存最近一条，握手成功后补发。
    @discardableResult
    func sendText(_ text: String) -> Bool {
        let raw = Data(text.utf8)
        guard !raw.isEmpty else { return false }
        guard raw.count <= NXLinkProtocol.inlineTextLimit else {
            NXLog.warn("BLE", "文本 \(raw.count) 字节超过 \(NXLinkProtocol.inlineTextLimit) 内联上限，需 T4 高速流通道")
            return false
        }

        stateLock.lock()
        let connection = activeConnection
        stateLock.unlock()

        guard let connection, connection.isReady else {
            stateLock.lock()
            stagedText = text
            stateLock.unlock()
            NXLog.info("BLE", "手机未就绪，暂存最近一条文本等待握手完成")
            return false
        }
        return connection.sendClipInline(text: text)
    }

    // MARK: 状态

    private func updateState(_ newState: LinkState) {
        stateLock.lock()
        let changed = linkState != newState
        linkState = newState
        stateLock.unlock()
        guard changed else { return }
        NXLog.info("BLE", "状态 → \(newState.menuTitle)")
        onStateChanged?(newState)
    }

    private func advertiseIfPossible() {
        guard let manager = peripheralManager, manager.state == .poweredOn else { return }
        guard !manager.isAdvertising else { return }
        stateLock.lock()
        let psm = currentPSM
        stateLock.unlock()
        guard psm != 0 else {
            NXLog.warn("BLE", "PSM 尚未分配，暂不广播")
            return
        }
        // 注意：macOS 不支持 CBAdvertisementDataLocalNameKey（官方文档明确标注 unsupported），
        // 带上该键会导致整包广播失败，故只广播服务 UUID；设备名在 HELLO_AUTH 中交换。
        let advertisement: [String: Any] = [
            CBAdvertisementDataServiceUUIDsKey: [NXLinkProtocol.serviceUUID]
        ]
        manager.startAdvertising(advertisement)
        // macOS 15 实测：startAdvertising 之后 didStartAdvertising 回调可能永不触发，
        // 但 isAdvertising 会立即变 true。因此状态以 isAdvertising 为准，不挂死在回调上。
        NXLog.info("BLE", "开始广播 \(NXLinkProtocol.serviceUUIDString)（PSM=\(psm)，isAdvertising=\(manager.isAdvertising)）")
        if manager.isAdvertising {
            updateState(.advertising)
        } else {
            // 广播是异步生效的，且 macOS 15 上 didStartAdvertising 可能不回调，
            // 这里用有界退避轮询 isAdvertising 确认，避免状态卡死。
            confirmAdvertising(attempt: 0)
        }
    }

    private func confirmAdvertising(attempt: Int) {
        let delays: [TimeInterval] = [0.2, 0.5, 1.0, 2.0]
        guard attempt < delays.count else {
            NXLog.error("BLE", "广播在 4 秒内未生效，请检查蓝牙开关或是否被其他进程占用")
            updateState(.failed("广播未生效"))
            return
        }
        cbQueue.asyncAfter(deadline: .now() + delays[attempt]) { [weak self] in
            guard let self, let manager = self.peripheralManager else { return }
            if manager.isAdvertising {
                NXLog.info("BLE", "广播已确认生效（退避第 \(attempt + 1) 次探测）")
                self.updateState(.advertising)
                return
            }
            self.confirmAdvertising(attempt: attempt + 1)
        }
    }

    private func configureStack() {
        guard let manager = peripheralManager else { return }

        if gattService == nil {
            // 铁律：value 必须传 nil；PSM 在 didReceiveRead 回调里动态填。
            let characteristic = CBMutableCharacteristic(
                type: NXLinkProtocol.psmCharacteristicUUID,
                properties: [.read],
                value: nil,
                permissions: [.readable]
            )
            let service = CBMutableService(type: NXLinkProtocol.serviceUUID, primary: true)
            service.characteristics = [characteristic]
            gattService = service
            psmCharacteristic = characteristic
            NXLog.info("BLE", "注册 GATT 服务 \(NXLinkProtocol.serviceUUIDString)")
            manager.add(service)
        }

        if !l2capPublished {
            l2capPublished = true
            manager.publishL2CAPChannel(withEncryption: false)
            NXLog.info("BLE", "请求发布 L2CAP 通道（withEncryption: false，靠 HELLO_AUTH + AEAD 保证机密性）")
        }
    }

    // MARK: CBPeripheralManagerDelegate

    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        switch peripheral.state {
        case .poweredOn:
            NXLog.info("BLE", "蓝牙已就绪，装配 GATT 与 L2CAP")
            configureStack()
        case .poweredOff:
            NXLog.warn("BLE", "本机蓝牙已关闭")
            updateState(.waitingForBluetooth)
        case .unauthorized:
            NXLog.error("BLE", "蓝牙权限被拒绝：系统设置 → 隐私与安全性 → 蓝牙 → 允许 NXLinkMac")
            updateState(.failed("蓝牙权限被拒绝"))
        case .unsupported:
            NXLog.error("BLE", "本机不支持 BLE 外设模式")
            updateState(.failed("不支持 BLE 外设"))
        case .resetting:
            NXLog.warn("BLE", "蓝牙协议栈正在重置")
            updateState(.waitingForBluetooth)
        case .unknown:
            NXLog.warn("BLE", "蓝牙状态未知")
        @unknown default:
            NXLog.warn("BLE", "蓝牙状态未定义 raw=\(peripheral.state.rawValue)")
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        if let error {
            NXLog.error("BLE", "注册 GATT 服务失败：\(error.localizedDescription)")
            updateState(.failed("注册服务失败"))
            return
        }
        NXLog.info("BLE", "GATT 服务注册成功")
    }

    func peripheralManager(
        _ peripheral: CBPeripheralManager,
        didPublishL2CAPChannel PSM: CBL2CAPPSM,
        error: Error?
    ) {
        if let error {
            NXLog.error("BLE", "发布 L2CAP 通道失败：\(error.localizedDescription)")
            updateState(.failed("发布 L2CAP 失败"))
            return
        }
        stateLock.lock()
        currentPSM = PSM
        stateLock.unlock()
        NXLog.info("BLE", String(format: "L2CAP 通道已发布 PSM=%u（大端字节 0x%02X 0x%02X）",
                                PSM, UInt8(PSM >> 8), UInt8(PSM & 0xFF)))
        advertiseIfPossible()
    }

    func peripheralManager(
        _ peripheral: CBPeripheralManager,
        didUnpublishL2CAPChannel PSM: CBL2CAPPSM,
        error: Error?
    ) {
        stateLock.lock()
        currentPSM = 0
        stateLock.unlock()
        NXLog.warn("BLE", "L2CAP 通道已注销 PSM=\(PSM)")
    }

    func peripheralManager(
        _ peripheral: CBPeripheralManager,
        didReceiveRead request: CBATTRequest
    ) {
        guard request.characteristic.uuid == NXLinkProtocol.psmCharacteristicUUID else {
            peripheral.respond(to: request, withResult: .requestNotSupported)
            return
        }
        guard request.offset == 0 else {
            peripheral.respond(to: request, withResult: .invalidOffset)
            return
        }
        stateLock.lock()
        let psm = currentPSM
        stateLock.unlock()
        guard psm != 0 else {
            NXLog.warn("BLE", "手机读取 PSM 时通道尚未发布")
            peripheral.respond(to: request, withResult: .requestNotSupported)
            return
        }
        var bigEndian = UInt16(psm).bigEndian
        let value = withUnsafeBytes(of: &bigEndian) { Data($0) }
        request.value = value
        peripheral.respond(to: request, withResult: .success)
        NXLog.info("BLE", String(format: "已应答 PSM 读取：0x%02X 0x%02X（大端）",
                                value[value.startIndex], value[value.startIndex + 1]))
    }

    func peripheralManager(
        _ peripheral: CBPeripheralManager,
        didOpen channel: CBL2CAPChannel?,
        error: Error?
    ) {
        if let error {
            NXLog.error("BLE", "打开 L2CAP 通道失败：\(error.localizedDescription)")
            return
        }
        guard let channel else {
            NXLog.warn("BLE", "didOpen 回调未携带通道")
            return
        }
        NXLog.info("BLE", "L2CAP 通道已建立 peer=\(channel.peer.identifier.uuidString)")

        let connection = L2CAPConnection(
            channel: channel,
            masterKey: masterKey,
            localDeviceId: localDeviceId,
            localDeviceName: localDeviceName
        )
        adopt(connection)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didStartAdvertising error: Error?) {
        if let error {
            NXLog.error("BLE", "广播启动失败：\(error.localizedDescription)")
            updateState(.failed("广播失败"))
            return
        }
        updateState(.advertising)
    }

    // MARK: 连接收敛

    private func adopt(_ connection: L2CAPConnection) {
        stateLock.lock()
        let previous = activeConnection
        activeConnection = connection
        stateLock.unlock()

        previous?.close(reason: "被新的手机连接替换")

        connection.onPeerIdentified = { [weak self] name in
            self?.updateState(.handshaking(peerName: name))
        }

        connection.onTextReceived = { [weak self] message in
            self?.onTextReceived?(message)
        }

        connection.onHandshakeEstablished = { [weak self, weak connection] deviceId, deviceName in
            guard let self else { return }
            self.updateState(.connected(peerName: deviceName))
            self.onPeerAuthenticated?(deviceId, deviceName)

            self.stateLock.lock()
            let staged = self.stagedText
            self.stagedText = nil
            self.stateLock.unlock()
            if let staged, let connection {
                NXLog.info("BLE", "补发握手期间暂存的文本")
                _ = connection.sendClipInline(text: staged)
            }
        }

        connection.onClosed = { [weak self, weak connection] reason in
            guard let self else { return }
            self.stateLock.lock()
            if let connection, self.activeConnection === connection {
                self.activeConnection = nil
            }
            let current = self.linkState
            self.stateLock.unlock()
            NXLog.warn("BLE", "L2CAP 连接结束：\(reason)")
            if current.isConnected || self.isHandshaking(current) {
                self.updateState(.advertising)
            }
        }

        connection.start()
    }

    private func isHandshaking(_ state: LinkState) -> Bool {
        if case .handshaking = state { return true }
        return false
    }
}

// MARK: - 单条 L2CAP 连接
//
// 铁律：CBL2CAPChannel 及其 inputStream / outputStream 必须被强引用持有，
// 且 Stream 必须调度在常驻后台线程的 RunLoop 上，否则通道会在回调返回瞬间被 ARC 析构。
final class L2CAPConnection: NSObject, StreamDelegate, @unchecked Sendable {

    enum HandshakePhase: String {
        case awaitingStep1
        case awaitingStep3
        case ready
        case closed
    }

    let channel: CBL2CAPChannel

    var onPeerIdentified: (@Sendable (String) -> Void)?
    var onHandshakeEstablished: (@Sendable (_ deviceId: String, _ deviceName: String) -> Void)?
    var onTextReceived: (@Sendable (ClipInlineMessage) -> Void)?
    var onClosed: (@Sendable (String) -> Void)?

    private let masterKey: Data
    private let localDeviceId: String
    private let localDeviceName: String

    private let lock = NSLock()
    private let decoder = FrameStreamDecoder()

    private var phase: HandshakePhase = .awaitingStep1
    private var sessionKey: SymmetricKey?
    private var peerDeviceId: String = ""
    private var peerDeviceName: String = ""

    private var queuedOutbound: [Data] = []
    private var pendingChunk: Data?
    private var pendingChunkOffset: Int = 0

    private var closed = false
    private var closedNotified = false
    private var streamRunLoop: CFRunLoop?
    private var streamThread: Thread?
    private var heartbeatTimer: Timer?
    private var lastInboundAt = Date()

    init(channel: CBL2CAPChannel, masterKey: Data, localDeviceId: String, localDeviceName: String) {
        self.channel = channel
        self.masterKey = masterKey
        self.localDeviceId = localDeviceId
        self.localDeviceName = localDeviceName
        super.init()
    }

    deinit {
        channel.inputStream?.close()
        channel.outputStream?.close()
    }

    var isReady: Bool {
        lock.lock()
        defer { lock.unlock() }
        return phase == .ready && !closed
    }

    // MARK: 启动

    func start() {
        let thread = Thread { [weak self] in
            self?.runStreamLoop()
        }
        thread.name = "com.nxlink.mac.l2cap.stream"
        thread.qualityOfService = .userInitiated
        thread.stackSize = 1 << 20
        thread.start()
    }

    private func runStreamLoop() {
        lock.lock()
        let alreadyClosed = closed
        lock.unlock()
        guard !alreadyClosed else { return }

        guard let input = channel.inputStream, let output = channel.outputStream else {
            close(reason: "CBL2CAPChannel 未提供输入/输出流")
            return
        }

        let runLoop = RunLoop.current
        lock.lock()
        streamRunLoop = runLoop.getCFRunLoop()
        streamThread = Thread.current
        lastInboundAt = Date()
        lock.unlock()

        // 空的 Port 只用于让 RunLoop 在有事件前不退出。
        let keepAlive = Port()
        runLoop.add(keepAlive, forMode: .default)

        input.delegate = self
        output.delegate = self
        input.schedule(in: runLoop, forMode: .default)
        output.schedule(in: runLoop, forMode: .default)

        let timer = Timer(
            timeInterval: NXLinkProtocol.heartbeatInterval,
            target: self,
            selector: #selector(heartbeatTick),
            userInfo: nil,
            repeats: true
        )
        runLoop.add(timer, forMode: .default)

        lock.lock()
        heartbeatTimer = timer
        lock.unlock()

        input.open()
        output.open()

        NXLog.info("L2CAP", "流已调度到独立 RunLoop，等待 HELLO_AUTH step 1")

        runLoop.run()

        timer.invalidate()
        input.close()
        output.close()
        lock.lock()
        heartbeatTimer = nil
        streamRunLoop = nil
        lock.unlock()
        notifyClosedOnce(reason: "流线程退出")
    }

    // MARK: 发送

    func sendClipInline(text: String) -> Bool {
        do {
            let message = try ClipInlineMessage(text: text)
            return sendEncryptedFrame(.clipInline, plaintext: try message.encodedData())
        } catch {
            NXLog.error("CLIP", "构建 CLIP_INLINE 失败：\(error.localizedDescription)")
            return false
        }
    }

    @discardableResult
    private func sendEncryptedFrame(_ type: NXFrameType, plaintext: Data) -> Bool {
        lock.lock()
        let key = sessionKey
        let ready = phase == .ready && !closed
        lock.unlock()

        guard ready, let key else {
            NXLog.warn("L2CAP", "握手未完成，拒绝发送 \(type.displayName)")
            return false
        }
        do {
            let sealed = try CryptoEngine.seal(plaintext, using: key)
            guard sealed.count <= Int(NXLinkProtocol.maxPayloadLength) else {
                NXLog.error("L2CAP", "密文 \(sealed.count) 字节超过帧载荷上限")
                return false
            }
            let frame = try NXFrame(type: type, payload: sealed).encoded()
            enqueue(frame)
            return true
        } catch {
            close(reason: "封包失败：\(error.localizedDescription)")
            return false
        }
    }

    private func sendPing() {
        let message = PingPongMessage(ping: true)
        guard let data = try? message.encodedData() else { return }
        _ = sendEncryptedFrame(.pingPong, plaintext: data)
    }

    private func sendPong() {
        let message = PingPongMessage(ping: false)
        guard let data = try? message.encodedData() else { return }
        _ = sendEncryptedFrame(.pingPong, plaintext: data)
    }

    private func enqueue(_ frame: Data) {
        lock.lock()
        if closed {
            lock.unlock()
            return
        }
        if queuedOutbound.count > 512 {
            NXLog.warn("L2CAP", "发送队列积压 \(queuedOutbound.count) 帧，手机端可能已失联")
        }
        queuedOutbound.append(frame)
        lock.unlock()
        wakeStreamThread()
    }

    private func wakeStreamThread() {
        lock.lock()
        let thread = streamThread
        lock.unlock()
        if let thread, Thread.current === thread {
            flushOutbound()
            return
        }
        lock.lock()
        let runLoop = streamRunLoop
        lock.unlock()
        guard let runLoop else { return }
        CFRunLoopPerformBlock(runLoop, CFRunLoopMode.commonModes.rawValue as CFString) { [weak self] in
            self?.flushOutbound()
        }
        CFRunLoopWakeUp(runLoop)
    }

    /// 只在流线程上执行；CBL2CAPChannel 的 Stream 不做多线程并发写。
    private func flushOutbound() {
        guard let output = channel.outputStream else { return }

        while true {
            lock.lock()
            if pendingChunk == nil {
                if queuedOutbound.isEmpty {
                    lock.unlock()
                    return
                }
                pendingChunk = queuedOutbound.removeFirst()
                pendingChunkOffset = 0
            }
            guard let chunk = pendingChunk, !closed else {
                lock.unlock()
                return
            }
            let offset = pendingChunkOffset
            let total = chunk.count
            lock.unlock()

            guard output.hasSpaceAvailable else { return }

            let remaining = total - offset
            guard remaining > 0 else {
                lock.lock()
                pendingChunk = nil
                pendingChunkOffset = 0
                lock.unlock()
                continue
            }

            let written = chunk.withUnsafeBytes { raw -> Int in
                guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return -1 }
                return output.write(base.advanced(by: offset), maxLength: remaining)
            }

            if written < 0 {
                close(reason: "写入失败：\(output.streamError?.localizedDescription ?? "未知错误")")
                return
            }

            lock.lock()
            pendingChunkOffset += written
            if pendingChunkOffset >= total {
                pendingChunk = nil
                pendingChunkOffset = 0
            }
            let drained = pendingChunk == nil && queuedOutbound.isEmpty
            lock.unlock()

            if written == 0 || drained {
                return
            }
        }
    }

    // MARK: 接收

    func stream(_ aStream: Stream, handle eventCode: Stream.Event) {
        switch eventCode {
        case .openCompleted:
            NXLog.info("L2CAP", "流已打开（\(aStream === channel.inputStream ? "input" : "output")）")
            flushOutbound()
        case .hasBytesAvailable:
            readAvailable()
        case .hasSpaceAvailable:
            flushOutbound()
        case .errorOccurred:
            close(reason: "流错误：\(aStream.streamError?.localizedDescription ?? "未知")")
        case .endEncountered:
            close(reason: "对端关闭了 L2CAP 通道")
        default:
            break
        }
    }

    private func readAvailable() {
        guard let input = channel.inputStream else { return }
        let capacity = NXLinkProtocol.readBufferSize
        var buffer = [UInt8](repeating: 0, count: capacity)

        while input.hasBytesAvailable {
            let readCount = buffer.withUnsafeMutableBytes { raw -> Int in
                guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return -1 }
                return input.read(base, maxLength: capacity)
            }
            if readCount < 0 {
                close(reason: "读取失败：\(input.streamError?.localizedDescription ?? "未知")")
                return
            }
            if readCount == 0 { break }

            lock.lock()
            lastInboundAt = Date()
            lock.unlock()

            let chunk = Data(buffer[0 ..< readCount])
            do {
                for frame in try decoder.append(chunk) {
                    try handle(frame)
                }
            } catch {
                close(reason: "协议错误：\(error.localizedDescription)")
                return
            }
        }
    }

    private func handle(_ frame: NXFrame) throws {
        if frame.type == .helloAuth {
            try handleHello(payload: frame.payload)
            return
        }

        lock.lock()
        let key = sessionKey
        let ready = phase == .ready && !closed
        lock.unlock()

        guard ready, let key else {
            throw NXProtocolError.handshakeNotCompleted
        }
        let plaintext = try CryptoEngine.open(frame.payload, using: key)

        switch frame.type {
        case .clipInline:
            let message = try NXJSON.decode(ClipInlineMessage.self, from: plaintext)
            guard message.verifyIntegrity() else {
                NXLog.warn("CLIP", "收到文本 SHA-256 与声明不一致，丢弃 clipId=\(message.clipId)")
                return
            }
            NXLog.info("CLIP", "收到对端文本 \(message.textBytes.count) 字节")
            onTextReceived?(message)
        case .pingPong:
            let message = try NXJSON.decode(PingPongMessage.self, from: plaintext)
            if message.ping {
                sendPong()
            }
        case .transferOffer, .transferDecision, .streamChunk, .streamAck:
            NXLog.warn("L2CAP", "收到 \(frame.type.displayName)，T1 未启用高速流，忽略")
        case .helloAuth:
            break
        }
    }

    // MARK: 三步握手
    private func handleHello(payload: Data) throws {
        let hello = try NXJSON.decode(HelloAuthMessage.self, from: payload)

        lock.lock()
        let currentPhase = phase
        lock.unlock()

        switch (currentPhase, hello.step) {
        case (.awaitingStep1, 1):
            guard hello.role == .android else {
                throw NXProtocolError.invalidHandshakePayload(
                    "Mac 作为被动方期望 role=android，收到 \(hello.role.rawValue)"
                )
            }
            guard let nonceB64 = hello.nonceB64,
                  let androidNonce = Data(base64Encoded: nonceB64),
                  androidNonce.count == NXLinkProtocol.handshakeNonceByteCount else {
                throw NXProtocolError.invalidHandshakePayload("step 1 的 nonceB64 缺失或不是 16 字节")
            }

            let macNonce = try CryptoEngine.secureRandomBytes(count: NXLinkProtocol.handshakeNonceByteCount)
            let key = try CryptoEngine.deriveSessionKey(
                masterKey: masterKey,
                macNonce: macNonce,
                androidNonce: androidNonce
            )
            let authValue = CryptoEngine.authHmacBase64(sessionKey: key, peerDeviceId: hello.deviceId)

            lock.lock()
            phase = .awaitingStep3
            sessionKey = key
            peerDeviceId = hello.deviceId
            peerDeviceName = hello.deviceName
            lock.unlock()

            let reply = HelloAuthMessage(
                step: 2,
                role: .mac,
                deviceId: localDeviceId,
                deviceName: localDeviceName,
                nonceB64: macNonce.base64EncodedString(),
                authHmacB64: authValue
            )
            let replyFrame = try NXFrame(type: .helloAuth, payload: try reply.encodedData()).encoded()
            enqueue(replyFrame)

            NXLog.info("L2CAP", "已回送 step 2（macNonce=\(Self.shortHex(macNonce))）")
            onPeerIdentified?(hello.deviceName.isEmpty ? hello.deviceId : hello.deviceName)

        case (.awaitingStep3, 3):
            lock.lock()
            let key = sessionKey
            let storedPeerId = peerDeviceId
            let storedPeerName = peerDeviceName
            lock.unlock()

            guard let key else {
                throw NXProtocolError.handshakeNotCompleted
            }
            guard let received = hello.authHmacB64 else {
                throw NXProtocolError.invalidHandshakePayload("step 3 缺少 authHmacB64")
            }
            if !hello.deviceId.isEmpty, hello.deviceId != storedPeerId {
                throw NXProtocolError.authenticationFailed("step 3 的 deviceId 与 step 1 不一致")
            }

            let expected = CryptoEngine.authHmacBase64(sessionKey: key, peerDeviceId: localDeviceId)
            guard CryptoEngine.verify(authHmacBase64: expected, against: received) else {
                throw NXProtocolError.authenticationFailed("step 3 HMAC 校验失败（双端 masterKey 不一致？）")
            }

            lock.lock()
            phase = .ready
            lock.unlock()

            NXLog.info("L2CAP", "双向鉴别通过，会话密钥就绪，进入加密同步")
            sendPing()
            onHandshakeEstablished?(storedPeerId, storedPeerName.isEmpty ? storedPeerId : storedPeerName)

        default:
            let expected = currentPhase == .awaitingStep1 ? "step 1" : "step 3"
            throw NXProtocolError.unexpectedHandshakeStep(expected: expected, actual: hello.step)
        }
    }

    // MARK: 心跳

    @objc private func heartbeatTick() {
        lock.lock()
        let lastInbound = lastInboundAt
        let isClosed = closed
        lock.unlock()
        guard !isClosed else { return }

        let idle = Date().timeIntervalSince(lastInbound)
        if idle > NXLinkProtocol.heartbeatTimeout {
            close(reason: "心跳超时（\(Int(idle)) 秒未收到对端数据）")
            return
        }
        sendPing()
    }

    // MARK: 关闭

    func close(reason: String) {
        lock.lock()
        if closed {
            lock.unlock()
            return
        }
        closed = true
        phase = .closed
        queuedOutbound.removeAll()
        pendingChunk = nil
        pendingChunkOffset = 0
        let runLoop = streamRunLoop
        let timer = heartbeatTimer
        lock.unlock()

        NXLog.warn("L2CAP", "关闭连接：\(reason)")
        timer?.invalidate()
        channel.inputStream?.close()
        channel.outputStream?.close()
        if let runLoop {
            CFRunLoopStop(runLoop)
        }
        notifyClosedOnce(reason: reason)
    }

    private func notifyClosedOnce(reason: String) {
        lock.lock()
        if closedNotified {
            lock.unlock()
            return
        }
        closedNotified = true
        lock.unlock()
        onClosed?(reason)
    }

    private static func shortHex(_ data: Data) -> String {
        data.prefix(6).map { String(format: "%02x", Int($0)) }.joined() + "…"
    }
}
