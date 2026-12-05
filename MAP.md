# NXLink · 手机与 Mac 近场同步

一句话：手机上复制，电脑上直接粘贴；电脑上复制，回手机粘贴。不经过网络，只在两台设备之间走蓝牙加密通道。

## 现在是什么状态

- Mac 端：已经并进 **Lainux**（菜单栏那个小黄怪兽），不再单独占一个图标。
- 手机端：`NXLinkAndroid` 已装到 NX721J，前台可用，双向文字同步已实测通过。
- 后台同步（手机锁屏/切应用时也能同步）还没做，等 T3 接 Shizuku。

## 入口

- 桌面端代码：`/Users/mac/Projects/macOS本机工具箱/lainux/src/Sources/Lainux/NXLink/`
- 手机端代码：`/Users/mac/Projects/NXLink/NXLinkAndroid/`
- 历史版本：`legacy/NXLinkMac_已并入Lainux/`（早期独立菜单栏 App，已停用）

## 文档

- [产品需求](00_文档/20261205_PRD_NXLink近场同步_v1.0_Review.md)
- [关键决策](00_文档/20261205_DISC_NXLink关键决策_v1.0_Review.md)
- [参考项目](00_文档/20261205_RES_NXLink开源参考_v1.0_Review.md)
- [堵点与边界](00_文档/20261205_DOC_NXLink堵点与边界_v1.0_Review.md)
- [阶段报告](00_文档/20261205_DOC_NXLink阶段报告_v1.0_Review.md)
- [T1 交付说明](20261205_DOC_NXLink-T1-macOS近场剪贴板交付说明_v1.0_Review.md)
- [T2 交付说明](20261205_DOC_NXLink-T2-Android近场剪贴板交付说明_v1.0_Review.md)

## 五分钟能验的事

1. 手机和电脑靠近，手机打开 NXLink，点「开启同步」。
2. 状态变成「已连上，就在旁边」。
3. 手机复制一句话 → 电脑粘贴。
4. 电脑复制一句话 → 手机粘贴。
