// swift-tools-version: 6.0
//
// NXLinkMac —— macOS 侧菜单栏守护进程（工单 T1）
// 纯 Swift Package Manager 工程，零第三方依赖：CoreBluetooth / AppKit / CryptoKit / Security。
// Swift 6 语言模式 + 严格并发检查；所有跨线程共享状态以 NSLock 显式守护。
//
import PackageDescription

let package = Package(
    name: "NXLinkMac",
    platforms: [
        .macOS(.v14)
    ],
    products: [
        .executable(name: "NXLinkMac", targets: ["NXLinkMac"])
    ],
    targets: [
        .executableTarget(
            name: "NXLinkMac",
            path: "Sources/NXLinkMac",
            swiftSettings: [
                .swiftLanguageMode(.v6)
            ],
            linkerSettings: [
                .linkedFramework("AppKit"),
                .linkedFramework("CoreBluetooth"),
                .linkedFramework("CryptoKit"),
                .linkedFramework("Security")
            ]
        )
    ]
)
