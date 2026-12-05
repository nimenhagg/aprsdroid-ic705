# APRSdroid Mod 开发路线

已交付功能和版本历史见 [CHANGELOG.md](CHANGELOG.md)。现有会话、音频和构建约束见 [架构文档](docs/ARCHITECTURE.md)。

## IC-705 WLAN 核心

继续收敛协议编解码、UDP 传输、会话恢复、PTT 和 PCM 分包的边界。将 APRS 报文转换留在适配层，将 Android 网络选择和生命周期交给平台适配层。复用前按文件核对授权范围及来源。[许可证](LICENSING.md) · [来源记录](PROVENANCE.md)

## 电台兼容性

- **Icom WLAN**逐型号验证握手、CI-V、RX 音频、PTT ON/OFF、TX 音频和 Wi-Fi 断线重连。将型号能力保留在型号表及运行时探测中。
- **Hamlib USB**补充 USB 权限、拔插和重新连接的回归覆盖。用实际设备验证串口参数、USB Audio 路由、音频排空和 PTT 释放。
- 硬件验证记录应写明电台型号、固件、Android 设备、连接方式与测试结果，以便复测。

## 应用与诊断

继续验证 Compose 导航、predictive back、通知权限和 Live Updates 在真机上的行为。完善诊断中的网络、会话和 PTT 时间线，补充恢复与关闭竞态的回归覆盖。

## 构建与发布

关注 R8、资源裁剪和 MapLibre 原生库大小。比较同一 ABI 的 APK，核对渲染与电台行为、原生库对齐、签名和 SHA-256。[构建与验证](docs/BUILDING.md)
