<div align="center">

<img src="img/ic_launcher.svg" alt="APRSdroid Mod" width="112" height="112" />

# APRSdroid Mod

基于 APRSdroid 的社区客户端，支持 Icom IC-705 WLAN 直连和 Hamlib USB 电台。

[下载 APK](https://github.com/nimenhagg/aprsdroid-ic705/releases/latest) · [项目网站](https://nimenhagg.github.io/aprsdroid-ic705/) · [更新日志](CHANGELOG.md) · [English](#english)

**最新稳定版 / Latest release: `Mod-v2.8.0`**

</div>

## 下载与安装

需要 Android 9 或更新版本（API 28+）。在 Release 页面找到 **Assets**，按设备的 Android ABI 选包。[GitHub Releases](https://github.com/nimenhagg/aprsdroid-ic705/releases/latest)

| APK 文件后缀 | 适用设备 |
| --- | --- |
| `arm64-v8a-opengl.apk` | 大多数 Android 手机和平板 |
| `armeabi-v7a-opengl.apk` | 支持 32 位 ARM 应用的设备 |
| `x86-opengl.apk` / `x86_64-opengl.apk` | 对应架构的模拟器或 Intel/AMD 设备 |

同一发布页提供 `SHA256SUMS.txt`。稳定版应用 ID 为 `me.nimenhagg.aprsdroidic705mod`。覆盖安装要求 APK 签名一致。若需要先卸载旧包，请先备份设置和需要保留的诊断日志。

## 选择连接方式

| 连接方式 | 用途 |
| --- | --- |
| **IC-705 Wi-Fi** | 通过 WLAN 收发 AFSK1200，通过 CI-V 控制 PTT。提供 IC-705、IC-9700、IC-7610、IC-905 预置和自定义 CI-V 地址。IC-705 可同步工作频率，并可优先用电台 GPS 发送位置。 |
| **USB 电台 (Hamlib)** | 通过 USB 串口控制电台，并选择 USB 音频输入和输出。型号目录来自 Hamlib，实际兼容性取决于 CAT、PTT 和音频硬件。 |
| **APRS-IS** | 通过互联网收发 APRS。填写呼号、APRS-IS Passcode 和服务器。 |
| **音频 AFSK 与外置 TNC** | Graywolf 负责本地 AFSK1200 接收，覆盖 8、11.025 和 12 kHz 输入。也可使用蓝牙或 USB TNC、LAN TCP，以及 KISS、TNC2、Kenwood 接口。 |

### IC-705 WLAN 快速设置

1. 在电台的 **MENU → SET → WLAN & Internet → WLAN** 中启用 WLAN。使用电台热点，或让手机和电台接入同一局域网。
2. 在电台上配置 Network User / Pass。用户名和密码各最多 16 个 ASCII 字符。记下电台 IP 和 UDP 控制端口，默认端口为 `50001`。
3. 应用内选择 **IC-705 Wi-Fi**，填写 IP、端口和凭据，并选择型号。IC-705 的默认 CI-V 地址是 `A4`。如果在电台上改过地址，填写电台的实际值。
4. 在 **IC-705 诊断**中检查连接和 RX 音频。Android 提示电台 Wi-Fi 无互联网时选择保持连接。Android 17 需要为连接电台授予本地网络权限。

### USB 电台快速设置

1. 用支持数据传输的 USB OTG 线连接电台或 USB 串口及声卡，按提示授予 USB 访问权限。
2. 应用内选择 **USB 电台 (Hamlib)**，选择电台型号，核对波特率和适用的 CI-V 地址。
3. 分别选择 USB 音频输入、输出，按电台的调制电平调整发射音量。首次测试可用低功率或合适的假负载，并在电台上确认 PTT 释放。

## 台站、地图与诊断

- **台站和报文**支持呼号搜索、消息、报文监视，以及 DAO 位置、PHG/RNG、气象、遥测和第三方封装显示。对常见中文编码和部分 Latin-1 误解码提供兼容处理。
- **地图**支持高德、OpenStreetMap、自定义栅格和 Google 普通或卫星底图。离线区域下载仅用于允许该用法的自定义瓦片源，标准 OpenStreetMap 瓦片只走交互缓存。
- **连接失败或漏收时**，先检查网络、端口、凭据和 RX 音频。连接电台热点后若公网访问中断，检查蜂窝数据和 Android 的网络选择。若电台仍在发射，先从电台端解除 PTT，再停止应用服务。
- **分享诊断日志**可导出 ZIP，包含诊断报告和持久事件。提交问题时请附 APK 版本、设备及电台型号、连接方式和故障时间，并检查附件是否含私密信息。[问题反馈](https://github.com/nimenhagg/aprsdroid-ic705/issues)

应用默认在启动时检查更新一次，可在 **设置 → 支持与关于**关闭自动检查或手动检查。更新提示会引导到 GitHub Release 页面。

## 开发文档

| 文档 | 内容 |
| --- | --- |
| [构建与验证](docs/BUILDING.md) | 工具链、APK 构建、原生库和发布校验 |
| [架构](docs/ARCHITECTURE.md) | 电台会话、音频、地图、导航和数据流 |
| [维护规范](AGENT.md) | 工程约束与发布要求 |
| [路线图](ROADMAP.md) | 后续开发与硬件验证 |
| [许可证](LICENSING.md) · [来源记录](PROVENANCE.md) | 逐文件授权和实现参考 |

## English

APRSdroid Mod is a community fork of APRSdroid for Android 9 and newer. It adds direct Icom WLAN APRS, USB radio control through Hamlib, a Compose interface, and exportable diagnostics. ARM64 is the usual choice for phones. ARMv7 requires 32-bit ARM app support. The release also provides x86 and x86_64 APKs for matching devices and emulators. [Download the stable release](https://github.com/nimenhagg/aprsdroid-ic705/releases/latest)

**Icom WLAN.** Put the phone and radio on the same LAN or use the radio's access point. In the app, select **IC-705 Wi-Fi** and enter the radio's IP, UDP control port (default `50001`), and network credentials. Select the model and confirm the CI-V address (default `A4` for the IC-705). Check the connection and RX audio in **IC-705 diagnostics**.

**USB radio.** Connect over USB OTG and grant USB access. Select **USB Radio (Hamlib)**, choose your model, and set the USB audio input and output. Verify CAT, PTT, and audio on your hardware before relying on a model preset.

APRS-IS and external TNC modes remain available. The app includes station, map, message, and packet views. Offline map regions use a custom tile source that permits downloads. See the [build and verification guide](docs/BUILDING.md) for contributor instructions.

## 交流、致谢与许可 / Community, credits and license

- 交流渠道 / Community · QQ 群 `1124716537` · [Telegram @APRSdroid_Mod](https://t.me/APRSdroid_Mod)
- 基础项目 / Upstream · [APRSdroid by Georg Lukas and contributors](https://github.com/ge0rg/aprsdroid)
- 接收与电台控制 / AFSK receive and radio control · [Graywolf](https://github.com/chrissnell/graywolf) (based on Dire Wolf demodulator work by John Langner WB2OSZ) · [Hamlib](https://github.com/Hamlib/Hamlib)
- 协议与互操作性参考 / Protocol and interoperability references · [FT8CN](https://github.com/N0BOY/FT8CN) · [wfview](https://wfview.org/) · [来源记录 / Provenance](PROVENANCE.md)
- 地图 / Maps · [MapLibre Native](https://maplibre.org/maplibre-native/) · [© OpenStreetMap contributors](https://www.openstreetmap.org/copyright)
- 项目整体采用 GPL-2.0-only。部分独立编写的电台连接与诊断文件另有 GPL-2.0-or-later 授权。The project is GPL-2.0-only with an additional grant for the listed files. [LICENSE](LICENSE) · [Licensing and attribution](LICENSING.md)

项目采用 AI 辅助开发，由维护者负责审查、测试与发布。AI-assisted development is used in this repository. Maintainers remain responsible for review, testing and releases.
