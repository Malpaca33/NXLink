import AppKit
import Foundation

// MARK: - Mac 剪贴板桥
//
// 设计要点：
//   1. NSPasteboard 没有变更通知，只能用 350ms 定时器轮询 changeCount。
//   2. 防死循环铁律（T0 2.5）：远端写入前先落 lastAppliedSha256，随后再写系统剪贴板；
//      本地轮询命中同一 SHA-256 时静默丢弃，绝不回发。
//   3. 所有 NSPasteboard 读写都在主线程完成，避免 AppKit 跨线程访问崩溃。
final class MacClipboard: NSObject, @unchecked Sendable {

    /// 本地剪贴板出现新的文本内容（已通过防回环判定）时回调。
    var onLocalTextChange: (@Sendable (String) -> Void)?

    private let pasteboard = NSPasteboard.general
    private let stateLock = NSLock()

    private var lastChangeCount: Int = -1
    private var lastAppliedSha256: String = ""
    private var lastSentSha256: String = ""
    private var timer: Timer?
    private var running = false
    private var suspended = false

    var isSuspended: Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        return suspended
    }

    // MARK: 生命周期

    func start() {
        runOnMain { [weak self] in
            self?.startOnMain()
        }
    }

    func stop() {
        runOnMain { [weak self] in
            guard let self else { return }
            self.timer?.invalidate()
            self.timer = nil
            self.stateLock.lock()
            self.running = false
            self.stateLock.unlock()
            NXLog.info("CLIP", "剪贴板轮询已停止")
        }
    }

    func setSuspended(_ value: Bool) {
        stateLock.lock()
        suspended = value
        stateLock.unlock()

        if value {
            // 暂停瞬间对齐 changeCount，恢复时不会把暂停期间的内容当成新变更补发。
            runOnMain { [weak self] in
                guard let self else { return }
                self.stateLock.lock()
                self.lastChangeCount = self.pasteboard.changeCount
                self.stateLock.unlock()
            }
        }
        NXLog.info("CLIP", value ? "剪贴板自动同步已暂停" : "剪贴板自动同步已恢复")
    }

    // MARK: 远端 → 本机

    /// 对端文本写入本机剪贴板。顺序严格遵循 T0：先落 lastAppliedSha256，再写系统 API。
    func applyRemoteText(_ text: String) {
        let raw = Data(text.utf8)
        guard !raw.isEmpty else { return }
        guard raw.count <= NXLinkProtocol.inlineTextLimit else {
            NXLog.warn("CLIP", "对端文本 \(raw.count) 字节超过内联上限，拒绝写入")
            return
        }
        let sha = CryptoEngine.sha256Hex(raw)

        runOnMain { [weak self] in
            guard let self else { return }

            self.stateLock.lock()
            self.lastAppliedSha256 = sha
            self.stateLock.unlock()

            self.pasteboard.clearContents()
            let wrote = self.pasteboard.setString(text, forType: .string)

            self.stateLock.lock()
            self.lastChangeCount = self.pasteboard.changeCount
            self.stateLock.unlock()

            if wrote {
                NXLog.info("CLIP", "已写入本机剪贴板 \(raw.count) 字节（sha=\(String(sha.prefix(12)))…）")
            } else {
                NXLog.error("CLIP", "写入 NSPasteboard 失败")
            }
        }
    }

    /// 把本机内容写进剪贴板但不触发外发（例如复制 MasterKey）。
    func copySilently(_ text: String) {
        applyRemoteText(text)
    }

    // MARK: 内部实现

    private func startOnMain() {
        dispatchPrecondition(condition: .onQueue(.main))
        stateLock.lock()
        if running {
            stateLock.unlock()
            return
        }
        running = true
        lastChangeCount = pasteboard.changeCount
        stateLock.unlock()

        let timer = Timer(
            timeInterval: NXLinkProtocol.clipPollInterval,
            target: self,
            selector: #selector(timerFired),
            userInfo: nil,
            repeats: true
        )
        // .common 模式保证菜单追踪、窗口拖拽期间轮询不被挂起。
        RunLoop.main.add(timer, forMode: .common)
        self.timer = timer

        NXLog.info("CLIP", "剪贴板轮询已启动，间隔 \(Int(NXLinkProtocol.clipPollInterval * 1000))ms")
    }

    @objc private func timerFired() {
        pollOnMain()
    }

    private func pollOnMain() {
        dispatchPrecondition(condition: .onQueue(.main))

        stateLock.lock()
        let running = self.running
        stateLock.unlock()
        guard running else { return }

        let changeCount = pasteboard.changeCount

        stateLock.lock()
        let previousChangeCount = lastChangeCount
        lastChangeCount = changeCount
        let isSuspended = suspended
        stateLock.unlock()

        guard changeCount != previousChangeCount else { return }
        guard !isSuspended else { return }

        guard let text = pasteboard.string(forType: .string) else {
            // 图片 / 文件类剪贴板交给 T4 的高速流通道，本工单不处理。
            return
        }
        let raw = Data(text.utf8)
        guard !raw.isEmpty else { return }

        let sha = CryptoEngine.sha256Hex(raw)

        stateLock.lock()
        let appliedSha = lastAppliedSha256
        let sentSha = lastSentSha256
        stateLock.unlock()

        if sha == appliedSha {
            NXLog.info("CLIP", "命中 lastAppliedSha256 防回环锁，丢弃本地变更")
            return
        }
        if sha == sentSha {
            // 同一内容重复复制，无需二次外发。
            return
        }
        guard raw.count <= NXLinkProtocol.inlineTextLimit else {
            NXLog.warn("CLIP", "本地文本 \(raw.count) 字节超过 \(NXLinkProtocol.inlineTextLimit) 内联上限，需 T4 高速流")
            return
        }

        stateLock.lock()
        lastSentSha256 = sha
        stateLock.unlock()

        NXLog.info("CLIP", "本地剪贴板变更 \(raw.count) 字节（sha=\(String(sha.prefix(12)))…）→ 待外发")
        onLocalTextChange?(text)
    }

    private func runOnMain(_ block: @escaping @Sendable () -> Void) {
        if Thread.isMainThread {
            block()
        } else {
            DispatchQueue.main.async(execute: block)
        }
    }
}
