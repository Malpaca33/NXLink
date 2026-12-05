# NXLink 开源参考项目调研

调研目的：在动手前确认有没有能直接复用的轮子，避免重复造。
调研时间：2026-12-05。

## 一、对比表

| 项目 | 平台 | 传输方式 | 后台剪贴板怎么解决 | 许可 | 活跃度 | 能借鉴什么 |
|---|---|---|---|---|---|---|
| [adb-ble](https://github.com/ShubhamJ010/adb-ble) | Android + macOS | 蓝牙 GATT + L2CAP，图片走局域网 HTTP | Shizuku 拿系统剪贴板服务 | 无 License | 2026-11 起，仍在更新 | 后台读取的完整做法、熄屏门控、12 秒保活、断线补发、分享面板入口 |
| [ClipCascade](https://github.com/Sathvik-Rao/ClipCascade) | 全平台 | 自建服务器 + 端到端加密 | 客户端常驻 | GPL-3.0 | 2.0k 星，活跃 | 配对与加密设计、双端历史、图片文件 |
| [Clipsync](https://github.com/WinShell-Bhanu/Clipsync) | Android + macOS | 云 + 局域网双模 | 前台服务 | MIT | 195 星 | 局域网发现、传输进度界面；MIT 可借代码 |
| [rquickshare](https://github.com/Martichou/rquickshare) | Linux / macOS | 谷歌 Quick Share 协议 | 不涉及 | GPL-3.0 | 3.7k 星 | 系统分享面板直达的协议实现，T5 参考 |
| [NearDrop](https://github.com/grishka/NearDrop) | macOS | Quick Share 接收端 | 不涉及 | 开源 | 活跃 | 接收端的兼容处理 |
| [KDE Connect](https://kdeconnect.kde.org) | 全平台 | 局域网 | 常驻服务 | GPL | 成熟 | 剪贴板插件的用户习惯设计 |
| [LocalSend](https://localsend.org) | 全平台 | 局域网 | 不涉及剪贴板 | MIT | 活跃 | 设备发现与传输体验 |

## 二、结论

1. **没有现成方案完全满足需求**。要么依赖服务器（ClipCascade），要么只做局域网（KDE Connect / LocalSend），要么是个人新项目、无许可、不能直接用代码（adb-ble）。
2. **最值得抄的是 adb-ble 的三件事**：Shizuku 读取后台剪贴板的完整链路、手机熄屏时暂不推送的策略、断线后的保活与补发节奏。它没有 License，所以只能学思路，不能拷代码。
3. **Clipsync 是 MIT**，局域网发现和传输界面可以合法借鉴，但它的云模式不符合"数据不出门"的定位。
4. **rquickshare / NearDrop 是 T5 的现成参考**，如果以后要做"分享面板直达"，不用从零研究 Quick Share 协议。

## 三、我们和它们不一样的地方

- 不依赖服务器，也不要求同一 Wi-Fi：蓝牙是主通道。
- 同城/异地都能用：虚拟内网（Tailscale）作为第二通道，300ms 竞速。
- 桌面端不是独立 App，直接长在 Lainux 里，用户只面对一个图标。
- 界面全中文人话，不暴露技术字段。

## 四、许可提醒

- adb-ble：无 License，默认保留所有权利，**不能复制代码**。
- ClipCascade / rquickshare / KDE Connect：GPL 系，复制代码会传染，**只借鉴思路**。
- Clipsync / LocalSend：MIT，可复制，但要保留版权声明。
