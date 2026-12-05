import AppKit
import Darwin
import Foundation

// MARK: - 自检入口
//
// 在创建 NSApplication 之前执行，不触碰 AppKit / CoreBluetooth，可在无蓝牙授权的终端里跑。
if CommandLine.arguments.contains("--self-test") {
    let passed = NXProtocolSelfTest.run()
    exit(passed ? 0 : 1)
}

// MARK: - 菜单栏 App 委托
@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {

    private enum DefaultsKey {
        static let masterKeyBase64 = "com.nxlink.mac.masterKeyBase64"
        static let deviceId = "com.nxlink.mac.deviceId"
        static let paused = "com.nxlink.mac.paused"
    }

    private let defaults = UserDefaults.standard
    private let clipboard = MacClipboard()

    private var server: BleServer?
    private var statusItem: NSStatusItem?
    private var statusMenuItem: NSMenuItem?
    private var peerMenuItem: NSMenuItem?
    private var pauseMenuItem: NSMenuItem?

    private var masterKeyBase64 = ""
    private var localDeviceId = ""
    private var localDeviceName = "Mac"
    private var paused = false

    // MARK: 启动

    func applicationDidFinishLaunching(_ notification: Notification) {
        if Bundle.main.bundleIdentifier == nil {
            NXLog.warn("APP", "当前进程不在 .app 包内，CoreBluetooth 会被 TCC 强杀；请用 ./build_app.sh --run 启动")
        }

        let isFirstLaunch = defaults.string(forKey: DefaultsKey.masterKeyBase64) == nil
        loadIdentity()
        buildStatusItem()
        startServer()
        wireClipboard()

        if isFirstLaunch {
            showFirstRunKeyAlert()
        }
    }

    func applicationWillTerminate(_ notification: Notification) {
        clipboard.stop()
        server?.stop()
        NXLog.info("APP", "NXLink 退出")
    }

    // MARK: 身份与密钥

    private func loadIdentity() {
        if let stored = defaults.string(forKey: DefaultsKey.deviceId), !stored.isEmpty {
            localDeviceId = stored
        } else {
            let generated = UUID().uuidString.lowercased()
            defaults.set(generated, forKey: DefaultsKey.deviceId)
            localDeviceId = generated
        }

        localDeviceName = Host.current().localizedName
            ?? ProcessInfo.processInfo.hostName

        if let stored = defaults.string(forKey: DefaultsKey.masterKeyBase64),
           (try? CryptoEngine.masterKey(fromBase64: stored)) != nil {
            masterKeyBase64 = stored
            NXLog.info("KEY", "已加载本机 MasterKey（Base64 \(stored.count) 字符）")
        } else {
            do {
                let key = try CryptoEngine.generateMasterKey()
                let base64 = try CryptoEngine.masterKeyBase64(from: key)
                masterKeyBase64 = base64
                defaults.set(base64, forKey: DefaultsKey.masterKeyBase64)
                clipboard.copySilently(base64)
                NXLog.info("KEY", "首次生成 32 字节 MasterKey 并已复制到剪贴板：")
                NXLog.info("KEY", base64)
            } catch {
                NXLog.error("KEY", "生成 MasterKey 失败：\(error.localizedDescription)")
                presentFatalAlert("无法生成配对密钥", detail: error.localizedDescription)
                return
            }
        }

        paused = defaults.bool(forKey: DefaultsKey.paused)
        NXLog.info("APP", "本机 deviceId=\(localDeviceId)")
        NXLog.info("APP", "本机 deviceName=\(localDeviceName)")
    }

    // MARK: 菜单栏

    private func buildStatusItem() {
        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        if let button = item.button {
            button.image = Self.makeStatusIcon(connected: false)
            button.image?.isTemplate = true
            button.toolTip = "NXLink · 启动中"
        }

        let menu = NSMenu()

        let status = NSMenuItem(title: "状态：启动中…", action: nil, keyEquivalent: "")
        status.isEnabled = false
        menu.addItem(status)
        statusMenuItem = status

        let peer = NSMenuItem(title: "对端：—", action: nil, keyEquivalent: "")
        peer.isEnabled = false
        menu.addItem(peer)
        peerMenuItem = peer

        menu.addItem(.separator())

        let copyKeyItem = NSMenuItem(
            title: "复制 MasterKey（Base64）",
            action: #selector(copyMasterKey),
            keyEquivalent: "k"
        )
        copyKeyItem.target = self
        menu.addItem(copyKeyItem)

        let showKeyItem = NSMenuItem(
            title: "显示 MasterKey…",
            action: #selector(showMasterKey),
            keyEquivalent: ""
        )
        showKeyItem.target = self
        menu.addItem(showKeyItem)

        menu.addItem(.separator())

        let pauseItem = NSMenuItem(
            title: "暂停剪贴板同步",
            action: #selector(togglePause),
            keyEquivalent: "p"
        )
        pauseItem.target = self
        pauseItem.state = paused ? .on : .off
        menu.addItem(pauseItem)
        pauseMenuItem = pauseItem

        menu.addItem(.separator())

        let quitItem = NSMenuItem(title: "退出 NXLink", action: #selector(quit), keyEquivalent: "q")
        quitItem.target = self
        menu.addItem(quitItem)

        item.menu = menu
        statusItem = item
    }

    private static func makeStatusIcon(connected: Bool) -> NSImage? {
        let candidates = connected
            ? ["link.circle.fill", "link", "antenna.radiowaves.left.and.right"]
            : ["link.circle", "antenna.radiowaves.left.and.right.slash", "antenna.radiowaves.left.and.right"]
        for name in candidates {
            if let image = NSImage(systemSymbolName: name, accessibilityDescription: "NXLink") {
                image.isTemplate = true
                return image
            }
        }
        return nil
    }

    // MARK: 服务装配

    private func startServer() {
        guard let key = try? CryptoEngine.masterKey(fromBase64: masterKeyBase64) else {
            NXLog.error("KEY", "MasterKey 解码失败，BLE 服务不启动")
            presentFatalAlert("配对密钥损坏", detail: "请删除 UserDefaults 中的 com.nxlink.mac.masterKeyBase64 后重启以重新生成。")
            return
        }

        let server = BleServer(
            masterKey: key,
            localDeviceId: localDeviceId,
            localDeviceName: localDeviceName
        )
        self.server = server

        server.onStateChanged = { [weak self] state in
            Task { @MainActor in
                self?.render(state)
            }
        }

        let clipboardRef = clipboard
        server.onTextReceived = { [weak clipboardRef] message in
            clipboardRef?.applyRemoteText(message.text)
        }

        server.onPeerAuthenticated = { [weak self] deviceId, deviceName in
            Task { @MainActor in
                self?.peerMenuItem?.title = "对端：\(deviceName)（\(deviceId.prefix(8))…）"
            }
        }

        server.start()
    }

    private func wireClipboard() {
        if let server {
            let serverRef = server
            clipboard.onLocalTextChange = { [weak serverRef] text in
                serverRef?.sendText(text)
            }
        }
        clipboard.setSuspended(paused)
        clipboard.start()
    }

    private func render(_ state: BleServer.LinkState) {
        statusMenuItem?.title = "状态：\(state.menuTitle)"
        statusItem?.button?.image = Self.makeStatusIcon(connected: state.isConnected)
        statusItem?.button?.toolTip = "NXLink · \(state.menuTitle)"
        if case .stopped = state {
            peerMenuItem?.title = "对端：—"
        }
    }

    // MARK: 菜单动作

    @objc private func copyMasterKey() {
        guard !masterKeyBase64.isEmpty else { return }
        clipboard.copySilently(masterKeyBase64)
        NXLog.info("KEY", "MasterKey 已复制到剪贴板（不会外发到手机）")
    }

    @objc private func showMasterKey() {
        NSApp.activate(ignoringOtherApps: true)
        let alert = NSAlert()
        alert.messageText = "MasterKey（Base64）"
        alert.informativeText = masterKeyBase64
        alert.alertStyle = .informational
        alert.addButton(withTitle: "复制并关闭")
        alert.addButton(withTitle: "关闭")
        if alert.runModal() == .alertFirstButtonReturn {
            copyMasterKey()
        }
    }

    @objc private func togglePause() {
        paused.toggle()
        defaults.set(paused, forKey: DefaultsKey.paused)
        pauseMenuItem?.state = paused ? .on : .off
        clipboard.setSuspended(paused)
        NXLog.info("APP", paused ? "已暂停剪贴板外发" : "已恢复剪贴板外发")
    }

    @objc private func quit() {
        NSApp.terminate(nil)
    }

    // MARK: 弹窗

    private func showFirstRunKeyAlert() {
        guard !masterKeyBase64.isEmpty else { return }
        NSApp.activate(ignoringOtherApps: true)
        let alert = NSAlert()
        alert.messageText = "NXLink 已生成配对密钥"
        alert.informativeText = """
        32 字节 MasterKey（Base64）已复制到剪贴板，并写入本机配置：

        \(masterKeyBase64)

        在 NX721J 端粘贴同一串密钥即可完成配对。密钥不会通过蓝牙下发。
        """
        alert.alertStyle = .informational
        alert.addButton(withTitle: "好")
        alert.runModal()
    }

    private func presentFatalAlert(_ title: String, detail: String) {
        NSApp.activate(ignoringOtherApps: true)
        let alert = NSAlert()
        alert.messageText = title
        alert.informativeText = detail
        alert.alertStyle = .critical
        alert.addButton(withTitle: "好")
        alert.runModal()
    }
}

// MARK: - 入口

// LSUIElement 的空闲进程会被 App Nap / 自动终止挂起，导致 BLE 广播与剪贴板轮询停摆。
// 持有常驻活动令牌，保证菜单栏守护进程持续工作（同时允许系统正常睡眠）。
let daemonActivity = ProcessInfo.processInfo.beginActivity(
    options: [
        .userInitiatedAllowingIdleSystemSleep,
        .automaticTerminationDisabled,
        .suddenTerminationDisabled
    ],
    reason: "NXLink 需要常驻 BLE 广播并轮询系统剪贴板"
)

let application = NSApplication.shared
let appDelegate = AppDelegate()
application.delegate = appDelegate
application.setActivationPolicy(.accessory)
NXLog.info("APP", "NXLink v1 · macOS 菜单栏守护进程启动（LSUIElement / accessory）")
application.run()
