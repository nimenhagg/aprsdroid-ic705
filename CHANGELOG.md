## [Mod-v2.8.1] - 2026-12-05

### 修复

- **IC-705 WLAN**：将 RX 音频处理与 TX 启动解耦，音频队列满时丢弃最旧的数据。改进会话替换及 PTT OFF 确认和重试，电台确认失败时由看门狗分批重试。
- **地图与报文**：收到新报文后刷新可见的台站标记，台站和日志页面按数据库变更刷新。从原始报文恢复部分被错误解码的位置注释、对象注释和消息正文。
- **消息**：修复重发延时的边界值，服务停止时取消待处理的发送工作。旋转屏幕时保留消息和日志状态。

### 改进

- 将电台后端、定位设置、台站详情、对话和其他 Compose 页面迁移到 ViewModel，统一页面布局和返回导航。用 Flow 更新地图、台站和消息界面，将部分数据库读写与待发消息扫描移至后台，并以事务执行数据库迁移。
- 统一 IC-705 CONTROL、CI-V 和 AUDIO 通道的状态管理，拆分每条通道的看门狗判断。将 APRS 编码移入适配层，由 WLAN 会话接收 PCM。
- Canary 调试包可以与稳定版并装，各自检查对应发布渠道。

### 构建与文档

- 将 Android 工具链升级至 Gradle 9.8.1、AGP 9.4.1、Kotlin 2.5.0、SDK 37.2、Build Tools 37.0.0 和 NDK r30，并更新 Compose BOM、AndroidX、OkHttp、Google Maps、CommonMark、测试依赖及 GitHub Actions。
- 升级 Graywolf 至 0.14.14、Rust 至 1.100.1、JNI 至 0.22.4、MapLibre 至 13.8.0，并用 NDK r30 重编 Hamlib 4.7.2。
- 新增 Compose、数据库迁移、IC-705 会话和 PTT 的回归测试，并在 CI 中校验架构约束。
- 重写 README 和构建指南，校对发布资产、更新检查、离线地图与电台兼容性说明。
- Android `versionCode` 为 `2026120501`。

[与 Mod-v2.8.0 的完整比较](https://github.com/nimenhagg/aprsdroid-ic705/compare/Mod-v2.8.0...Mod-v2.8.1)

## [Mod-v2.8.0] - 2026-11-01

### Added

- **Release 静默/免打扰更新记号检测**：
  - 在发布 GitHub Release 时，若在正文（Body）或标题（Title）中加入静默标记（不区分大小写），客户端启动时的自动更新检测将不再弹出更新提示对话框：
    - 显式标记：`[skip-update-prompt]`、`[no-prompt]`、`[skip-prompt]`、`[no-update-prompt]`、`[silent-update]`、`[silent]`、`[不提示更新]`、`[静默更新]`、`[忽略更新提示]`
    - HTML 隐藏注释（推荐，页面排版完全隐形）：`<!-- aprsdroid:skip-prompt -->`、`<!-- aprsdroid:silent -->`、`<!-- aprsdroid:no-prompt -->`、`<!-- skip-update -->`
  - 用户在应用内手动进入设置点击「检查更新」时，仍可正常获取版本信息并弹窗，仅抑制应用启动时的自动弹窗打扰。
- **设置项新增「自动检查更新」开关**：
  - 在「设置」->「支持与关于」卡片中添加「自动检查更新」Switch 开关（默认开启）。
  - 关闭后，应用启动时不会发起任何 GitHub Release API 网络请求。
  - 完整适配配置文件的导出/导入 Schema 白名单与中英双语国际化。
- **更新提示对话框 Markdown 样式解析与渲染**：
  - 采用 CommonMark 解析器，将 GitHub Release Notes 中的 Markdown 标题、加粗、斜体、列表、代码块及链接渲染为原生富文本样式，大幅提升可读性。

### Performance

- **高吞吐量 APRS 报文性能飞跃（彻底消除大过滤范围下的界面卡顿与 ANR）**：
  - **SQLite WAL 读写高并发架构**：数据库连接升级至 WAL（Write-Ahead Logging）模式，实现后台写入与前台并发读取互不阻塞，彻底解决大表扫描持有共享读锁导致主线程写事务挂死 `waitForConnection` 的致命卡顿。
  - **数据库存储升级 (DB_VERSION 5 -> 6)**：
    - `posts` 表新增 `call` (TEXT) 独立呼号列，实现 `upgradeToV6` 平滑安全迁移：根据历史报文的发送方呼号安全回填；
    - 建立 `(call, timestamp DESC)` 联合索引及 `(timestamp DESC)` 时间戳索引，消除原先通过 3 个 `message LIKE ?` 模糊匹配对数万条历史报文进行全表扫描的严重瓶颈，单次台站报文查询耗时由 60~120ms 直降至 0.2~0.5ms。
  - **台站详情页 (`StationActivity`) 协程并发与节流重构**：
    - 废弃裸单线程池无界队列，基于 Kotlin 协程与 `Channel.CONFLATED` 实现查询与 UI 刷新任务的节流与状态折叠；
    - 在 10~15 报文/秒的高吞吐突发流量下，将原本堆积成百上千次的无效冗余数据库查询与列表全量刷新折叠为最后一次最新状态更新，主线程 CPU 占用大幅降低，滑动极度丝滑。
  - **前台服务通知栏 IPC 节流保护**：
    - 对 `notification_live_updates` 实时状态通知实施 1000ms 最小触发间隔限流，杜绝每秒十余次跨进程 Binder IPC 轰炸 Android 系统 `system_server` 导致的系统级界面掉帧。

### Changed

- **关于（About）界面全面更新与免责声明完善**：
  - 项目名称由旧版标题修正统一为 `APRSdroid Mod`，精炼提炼整个项目的四大核心支柱（电台直连与硬件联动、现代 APRS 协议规格、智能无乱码编码与纯净体验、现代 UI 与多源地图）；
  - 明确增加“本软件是自由软件，不提供任何担保”法定免责声明，并致谢 Georg Lukas 原创 APRSdroid 项目及开源贡献者。
- **版本基线升级为 `Mod-v2.8.0`**（`versionCode 2026110101`），同步更新全部工程文档、架构规范与官方网站。

## [Mod-v2.7.1] - 2026-10-24

### Fixed

- **Mic-E 接收兼容性**：
  - 修复 Mic-E 报文在摘要解析中被误归类为普通位置报文的问题。
  - 识别并清理常见及旧版 APRSdroid 的 Mic-E 设备后缀，避免协议后缀污染台站备注。
- **APRS TOCALL 标识**：发送时使用已注册的 `APDRMO` TOCALL。
- **Android NDK / Graywolf 构建稳定性**：
  - 修复 NDK 通过 `sdkmanager` 安装时，在 `pipefail` 模式下因管道 SIGPIPE 提前失败的问题。
  - 修复 Graywolf CI 中 `yes | sdkmanager` 触发 SIGPIPE、导致构建误报失败的问题。

## [Mod-v2.7.0] - 2026-10-07

### Added

- **数据库存储结构平滑升级 (DB_VERSION 4 -> 5)**：
  - `stations` 表新增 `phg` (TEXT) 与 `rng` (REAL) 独立列，不再依赖从备注中即时正则提取。
  - 实现 `upgradeToV5` 迁移体系：执行 `ALTER TABLE stations ADD COLUMN` 并自动扫描存量电台记录，无损提取历史备注中的 PHG/RNG 数据回填至新列。
  - 迁移过程自动净化已有旧备注，保证老用户无缝透明平滑升级，数据零丢失。
  - 数据模型 `StationItem` 向后兼容旧游标与回退提取逻辑，杜绝任何字段错位与空指针。
- **协议字段清洗与备注净化**：
  - 新增 `AprsCommentCleaner`，深度剥离混入台站备注中的协议残留：
    - DAO 高精度扩展（`!w..!` / `!_..!`）
    - PHG（`PHGxxxx`）与 RNG（`RNGxxxx`）
    - 海拔扩展（`/A=xxxxxx`）
    - 频率与子音（`...MHz` 等）
    - 气象数据串（`c...s...t...`）
  - 自动清理因剥离协议碎片遗留的多余标点与斜杠，纯协议备注归一化为纯净状态。
  - 站点详情页、列表卡片、底部抽屉、枢纽页面与地图标记弹窗全链路应用备注净化，恢复清爽的人类可读备注。
- **APRS 101 第 13 章 遥测数据深度解析（Telemetry）**：
  - 新增 `AprsTelemetry`，支持解析 `T#seq,a1,a2,a3,a4,a5,digital[,comment]` 标准遥测报文。
  - 提取遥测序列号、5 路模拟量通道浮点/整数值、8 位布尔数字量标记与说明备注。
  - 支持遥测参数定义与校准方程解析（`PARM.`、`UNIT.`、`EQNS.`、`BITS.`），支持中英双语可读指标渲染与报文卡片直观呈现。
- **APRS 101 第 14 章 第三方封装报文递归解包（Third-Party `}`）**：
  - 新增 `AprsThirdParty`，支持递归解包以 `}` 开头的 APRS 第三方封装数据包。
  - 自动穿透多跳网关中继（如 APRS-IS 网关 `TCPIP*`），追踪完整中继链路，准确提取底层真实 Originator 呼号、目标、路径及有效载荷。
  - 报文历史卡片专属展示中继网关链路标签（`中继网关: GW1 -> GW2`）。

### Changed

- **文档排版与 Markdown 渲染优化**：
  - 全面消除各处半角波浪号误识别为 Markdown 删除线的渲染缺陷，规范中文全角波浪号与英文连字符。
  - 升级版本为 `Mod-v2.7.0`（`versionCode 2026100701`），同步更新官方网站与各级工程文档。

## [Mod-v2.6.0] - 2026-10-05

### Added

- **现代 APRS 协议全面实现**：
  - **APRS 1.2 DAO 亚米级高精度位置扩展**：实现 APRS 1.2 规范 DAO 扩展（`AprsDao.kt`），支持 Base91 `!w..!` 与微度编码 `!_..!`。经纬度网格分辨率由传统的约 18.5 米跨越至厘米/分米级（约 11 cm），发送信标时自动计算并追加 DAO 尾缀，接收时无缝融入经纬度浮点数计算，消除位置截断误差。
  - **APRS 101 第 9 章 PHG 数据扩展**：完整支持功率/天线有效高度/增益/指向性扩展（`AprsPhg.kt`）。位置设置中新增 PHG 独立配置对话框（`PhgDialogCompose.kt`），支持 0～81W 发射功率、10～5120ft 天线有效高度、0～9dB 增益与 8 向 45° 主波束指向性设置；发送信标时自动附加 PHG 扩展，台站列表卡片、气象/无线电信息与台站详情页直观渲染 PHG 标签（如 `PHG5130`、25W / 20ft / 3dB / Omni）。
  - **APRS 101 第 10 章 RNG 覆盖报文与 PHG 射频覆盖半径推算**：支持解析直接射频覆盖半径报文 `RNGxxxx`（英里转公里）；依据 APRS 101 第 10 章物理经验公式通过 PHG 参数精确推算直频有效覆盖半径（$R \approx \sqrt{2 \times H_{AAT}} \times \sqrt{\frac{P}{10} \times 10^{\frac{G}{10}}}$），在台站详情及历史报文中呈现直观覆盖参考。
  - **APRS 101 第 12 章 WX 气象报文全规格解析**：新增 `AprsWeather.kt`，完整支持完整气象站及含位置气象报文。精准解析风向、风速、阵风、温度（°F / °C 自动双单位换算）、湿度、气压（hPa / mbar）及 1h/24h/午夜至今降雨量，并在台站卡片与详情页展示专属气象徽章与数据卡片。
  - **APRS 1.01 第 15 章 Queries 协议指令自动应答**：自动响应对本台的 APRS 查询指令（`?PING?` 联通测试、`?APRST` 回环测试、`?VER?` 客户端版本查询），内置防刷流控与同一呼号限速冷却机制，杜绝无线电与 APRS-IS 上的查询风暴与死循环。
- **智能自适应多编码字符集解码器（彻底消除乱码）**：
  - 新增 `AprsCharsetDecoder.kt`：内置严格 UTF-8 状态机探测与 GB2312 / GBK / GB18030 多字节中文字符双向评分模型。
  - 针对从 APRS-IS 或历史网络库中接收到的经 Latin-1 (ISO-8859-1) 错误解码后产生的“乱码字符流”实现逆向字节提取与自适应修复算法。
  - 彻底解决中国及亚太地区 HAM 广泛使用的中文台站备注、中文天气播报和设备信息的乱码问题。
- **ICOM IC-705 CI-V 深度硬件联动**：
  - **工作频率（Operating Frequency）自动同步**：新增 `Ic705CivParser.kt`，全功能解析 IC-705 CI-V 遥控帧；电台旋钮调谐时自动解析 BCD 频率字节至 Hz 并在后台状态中实时格式化展示（如 `144.640 MHz`）。
  - **机载 GPS 经纬度/高度/航向/速度联动**：解析 IC-705 机载 GPS NMEA 数据（`$GPRMC`、`$GPGGA`、`$GNRMC` 等），支持在连接设置中开启“优先使用电台 GPS”，在户外移动或通联时直接使用电台高精度定位，免除手机 GPS 耗电与后台定位漂移。
  - **动态连接设置项**：连接设置选择 `IC-705 Wi-Fi` 后，动态展开“同步电台工作频率”与“优先使用电台 GPS”专属联动开关。

### Changed

- **版本更新为 `Mod-v2.6.0`**（`versionCode 2026100501`）。
- **许可清单更新**：独立编写的电台连接与协议模块新增 `Ic705CivParser.kt` 及配套测试，GPL-2.0-or-later 文件清单更新为 84 个，同步更新 `LICENSING.md` 与 `README.md`。

### Fixed

- **KISS 协议严谨转义与完整帧封包**：
  - 修复 KISS 模式在发送与接收 AX.25 数据帧时的转义缺陷：严格遵循 KISS 规范对 `FEND (0xC0)` 与 `FESC (0xDB)` 字节分别转义为 `FESC TFEND` 与 `FESC TFESC`，并修复解帧时的边界与流异常安全保护。
- **网络流与后台会话资源泄漏及并发安全修复**：
  - `TcpUploader`：使用 `use` 作用域确保密钥库 `FileInputStream` 安全关闭，消除文件描述符泄漏；对 `update()` 与 `shutdown()` 增加 `synchronized` 监视器同步，防止多线程向已关闭的 Socket 写入数据。
  - `UdpUploader`：套接字声明为 `@Volatile`，在 `stop()` 时安全关闭并置空，并在服务重连时按需安全重建，避免悬空套接字与内存泄漏。
  - `AfskInWrapper`：对 `start()` 增加 `@Synchronized` 互斥保护与线程生命周期状态校验，防止并发调用导致 `IllegalThreadStateException`。
  - `Ic705RxSession`：完善会话注销与执行器终止时序，新增 `txExecutor` 安全等待与取消机制（`awaitExecutorsTermination`），确保双执行器并发关闭，防止线程泄漏与挂起。

## [Mod-v2.5.0] - 2026-10-03

### Added

- **MapLibre 离线地图区域下载/管理**：
  - 恢复 MapLibre Native `OfflineManager` 支撑的区域下载；离线数据存储在 MapLibre 的应用数据目录，不把地图瓦片打进 APK。
  - 地图溢出菜单新增 “Offline maps” 入口，管理界面可查看下载进度、已完成瓦片与资源大小，并删除区域。
  - 每个离线区域持久化一份小型栅格 style，供现有程序化 MapLibre 渲染器复用已下载的瓦片资源。
  - `MapOfflineActivity` 以 `exported="false"` 注册，仅应用内导航可达。
- **更新对话框显示设备架构与更新日志**：检查到新版本时，除当前版本外还展示设备 ABI（ARM64 / ARMv7 / x86 / x86_64）与对应 Release 的更新说明。
- **README 增加社区入口**：APRSdroid Mod QQ 测试群与 Telegram 群组链接。

### Changed

- **版本更新为 `Mod-v2.5.0`**（`versionCode 2026100301`）。
- **构建链**：Gradle `9.7.0`（含 distribution checksum 修正）、Kotlin / Compose Compiler `2.4.20`；AGP 维持 `9.3.1`。
- **原生构建脚本补齐 x86 / x86_64**：Graywolf JNI 与 Hamlib Android 交叉编译新增 `i686-linux-android` 与 `x86_64-linux-android` target，使已声明的 `x86Multi` / `x8664Multi` flavor 可以真正构建。正式 Release 仍以 ARM64 / ARMv7 OpenGL 为主，本地 AFSK RX 的正式支持 ABI 不变。
- **Release 流程改为单一顺序构建 job**：签名、16 KiB 对齐、ABI 与 SHA-256 校验在同一 job 内按 ABI 顺序完成，不再并行发布；Release 资产聚焦 APK 与 `SHA256SUMS.txt`。
- 移除已过时的 `AI_CONTEXT.md`；`AGENT.md` 是唯一规范正文（此前该文件仅作兼容入口）。
- 移除 Android 8 及以下的兼容资源；整理 AndroidX import；前台服务关闭流程与 `Parcelable` extra 读取现代化。

### Fixed

- **呼号长度校验统一，修复静默发错呼号**：
  - 设置对话框此前允许最多 7 个字符的呼号，而 AX.25 地址字段只能容纳 6 个。超长呼号在两条发送路径上表现不一致：AFSK 路径抛出 `ArrayIndexOutOfBoundsException`，IC-705 与 USB 电台路径**静默截断**并把错误呼号发到空中。
  - 新增 `Ax25Limits` 作为六字符上限与 330 字节帧上限的单一来源；`Ax25PacketEncoder` 在进入第三方库之前校验源、目标与 digipeater 地址（SSID 不计入上限）。
  - 三个发送后端（IC-705、USB 电台、AFSK）改为返回可读错误而非让异常穿透；设置对话框上限改为 6 字符；`.aprs` 配置导入拒绝超长或内嵌 SSID 的呼号。
  - `Ax25PacketConsumer` 增加 330 字节帧长边界，不再依赖第三方库自身限制（`javAX25` 该层保护由 `assert` 实现，在 Android 上是空操作）。
- **修复 MapLibre 离线地图无法编译**：转义字符串中的撇号（AAPT 会因此拒绝整个资源文件）；修正 `OfflineRegion` 回调的可空参数签名；把 `LaunchedEffect` 移入组合作用域（此前写在 `setContent` 之外，永不注册，进度不会刷新）；补 `@OptIn(ExperimentalMaterial3Api::class)`。
- 下载大小改用 `Locale.US` 格式化，避免在逗号小数点的语言环境下显示错误。
- 修复更新对话框的 import 问题，并为 Release 说明缺失时提供回退文案。

### Security

- **FileProvider 路径收窄**：`cache-path` 由整个 `cache/` 收窄为 `diagnostic_logs/`，与 `DiagnosticReportBuilder` 实际写入目录一致。
- **配置导入确认框标注敏感键**：导入 `.aprs` 前会列出 `callsign`、`passcode`、`tcp.server`、`ic705.password` 等会改变连接目标或凭据的键，避免与仅调整显示选项的配置混淆。
- **文档化 APRS-IS TLS 兼容模式的边界**：`NaiveTrustManager` 保留为既有兼容行为（尚无真实 `ssl.aprs2.net:24580` 握手结果可证明严格 CA/hostname 校验可用），并在代码中记录其影响范围与移除前提。

### 说明

- 离线区域预取**仅对用户配置的 Custom tile source 开放**。标准 OpenStreetMap `tile.openstreetmap.org` 仍只使用正常交互缓存，不做批量预取；高德等其它图源不在首版范围内，避免在未验证供应商条款前假定允许批量下载。
- 呼号校验与离线地图下载均需真机验证（真实 RF 与自定义瓦片源），CI 绿不代表已完成验收。

## [Mod-v2.4.1] - 2026-10-01

### Added

- **电台连接功能附加 GPL-2.0-or-later 授权**：
  - 由本项目作者独立编写、上游 APRSdroid 无对应实现的 82 个文件（`src/ic705/**`、`src/radio/**`、`src/hamlib/**`、`src/diagnostic/**`、两个新后端、IC-705 诊断界面及其单元测试）统一添加 `SPDX-License-Identifier: GPL-2.0-or-later`，供其他项目按 “GPLv2 或更高版本” 引用。
  - 新增 [LICENSING.md](LICENSING.md)：附加授权范围、逐文件判定标准与证据（与上游最后提交 `65fb5fa` 比对）、以及禁止在派生文件上混标的边界。
  - 新增 [PROVENANCE.md](PROVENANCE.md)：参考来源（Icom RS-BA1/OEM 协议资料与自有抓包、Kappanhang、rigplane、FT8CN、Hamlib、Graywolf、wfview 行为对照）、AI 辅助协作方式与相似度核查结果。

### Changed

- **项目整体许可不变**：`LICENSE` 仍为 GPL-2.0-only（上游决定）；README 致谢与许可段落说明附加授权与整体分发关系。
- `AGENT.md` 增加“逐文件许可”不变量：仅独立编写文件可标 v2+，上游派生文件禁止混标。
- 版本更新为 `Mod-v2.4.1`（`versionCode 2026092602`）。

## [Mod-v2.4.0] - 2026-09-26

### Added
- **WLAN 多电台预置与自定义 CI-V 地址**：
  - 连接设置选择 `IC-705 Wi-Fi` 时，新增常用 WLAN 电台预设：`IC-705`（`0xA4`）、`IC-9700`（`0xA2`）、`IC-7610`（`0x98`）、`IC-905`（`0xAC`）及自定义型号（`CUSTOM`）。
  - 动态 CI-V 地址配置：切换预置型号自动同步默认 CI-V 十六进制地址，同时支持自由修改与两字符十六进制输入校验；会话通信彻底解耦硬编码地址。
- **Hamlib USB 电台支持**：
  - 正式集成 Hamlib 4.7.2 核心，新增 `USB 电台 (Hamlib)` 连接后端。
  - 内置 400+ 款常见短波/超短波电台（Icom、Yaesu、Kenwood、Elecraft、Xiegu 等），支持按品牌字母连续分组与实时快速搜索。
  - Android USB CAT 环回桥接（`LocalLoopbackCatBridge` + `UsbSerialByteStream`），免 root 与免 libusb 实现 Android USB 串口与 Hamlib 通信。
  - 通用 `RadioAudioBackend`：支持独立选择 USB 音频输入声卡、输出声卡以及发射音量调节滑块。
- **PTT 时序与音频排空保护**：
  - 引入通用 `RadioPttSequence` 状态机（PTT ON → TX Audio → 物理排空 → PTT OFF）。
  - 依据音频缓冲采样率和已写入样本精确推算声卡物理排空延时，彻底解决发射结束时偶发空载波卡死挂起问题。
- **Android 14+ / 17 平台现代化**：
  - 前台服务支持 Android 14+ `connectedDevice` 类型声明，适配高版本后台运行限制。
  - 接入 Android 12+ 现代化蓝牙通信音频路由 API（`setCommunicationDevice`）。
  - IC-705 Wi-Fi 状态改用非阻塞 NetworkCallback 事件追踪，消除回调内同步网络查询延迟。

### Fixed
- **修复 USB 电台型号选择菜单打开时 StackOverflowError 崩溃**：修复从 Hamlib 目录构建非预置电台 Profile 时的递归循环调用，并在 Compose 列表增强 Key 唯一性。

### Changed

- **安装包体积深度优化**：
  - Hamlib 原生交叉编译启用 `-Os`、`-ffunction-sections`、`-fdata-sections`、`-Wl,--gc-sections` 优化并剥离符号。
  - 启用 R8/ProGuard dead-code 剪裁与优化，安装包体积由约 98 MB 缩减至约 44 MB，瘦身超过 50%。
- 版本更新为 `Mod-v2.4.0`（`versionCode 2026092601`）。

## [Mod-v2.2.4] - 2026-09-13

### Added
- 主页台站列表新增呼号/备注搜索：忽略呼号大小写，过滤后保持距离排序与显示期限，支持清空和关闭搜索；匹配在 300 条结果限制之前完成。

### Fixed
- 修复 APRS-IS 密集收包时地图与整个主界面卡顿：地图使用内容相等的快照和稳定图标缓存，位图生成与 GeoJSON 序列化移出主线程，Google Marker 按呼号增量更新。
- 台站、地图和报文查询采用单查询与合并待处理请求；隐藏页面不再随每条报文全量查询，地图页只额外读取本台位置。
- 刷新协程交由 Activity 的 ViewModelStore 管理；过滤条件切换时丢弃过时查询结果，切换地图样式时隔离旧样式回调。

### Changed
- 版本更新为 `Mod-v2.2.4`（`versionCode 2026091301`）；同步中英文 README、维护规范和界面架构说明。

## [Mod-v2.2.3] - 2026-09-13

### Added
- 新增 APRS 1.1 Reply-ACK：支持 `{MM}AA` / `{MM}`，入站 piggyback ACK 可直接确认待发消息，普通 ACK 会保留并回显完整线号；重试发送时动态携带最新待回 ACK。
- Reply-ACK 新消息号限制在 1–99 循环，并跳过仍待确认的编号；升级前数据库中的旧长消息号保持原样发送，避免破坏兼容性。

### Fixed
- 修复 IC-705 PTT ON ACK 延迟时可能被误当成 PTT OFF ACK、导致软件假报 RX 的竞态；有歧义的释放现在会读取 CI-V PTT 状态，仍为 TX 时继续请求 PTT OFF。
- 修复 TNC2/TCP 对端 EOF 被转换为空字符串后可能持续空转的问题；EOF 现在进入现有 I/O 重连路径。
- 修复 javAPRSlib 将 `acknowledged{12`、`rejected ...{12` 等普通正文误判为 ACK/REJ 的问题；消息入口按 APRS 控制格式重新严格解析。
- 修复消息去重永久生效的问题：无编号重复消息不再被永久吞掉；编号消息的重复抑制限制在当前重试窗口内。
- 修复 `CALL` 与 `CALL-0` 在消息目标、ACK 匹配、会话历史与数据库查询中身份不一致的问题。
- 修复最后一次消息重试发送后，队列重扫可能丢失最终超时唤醒、使消息长期停留在待确认状态的问题。
- 配置导入改为后台流式读取并在读取过程中执行 256 KiB 上限；外部 URI 导入在写入前必须由用户确认。
- 配置导入使用显式 key→类型 schema，补齐当前后端/定位/地图设置与旧版 Boolean 类型，支持 `StringSet` 往返；运行时/未知键安全跳过，导出端只写可安全回导的设置。
- IC-705/AX.25 射频发送遇到无法无损编码的文本时明确拒绝，不再静默替换为 `?`；APRS-IS 文本路径保持不变。

### Changed
- 版本更新为 `Mod-v2.2.3`（`versionCode 2026091300`）。

> 注：本版本仍未改变 APRS-IS 既有 LoTW/实验性 TLS trust 行为。发布前使用 GitHub-hosted Ubuntu 实测：`ssl.aprs2.net` 可解析到 `44.25.16.4`，同一 runner 可连接 `china.aprs2.net:14580`，但 `ssl.aprs2.net:24580` 与直连 `44.25.16.4:24580` 均在 TLS 握手前超时，因此没有取得可用于证明系统 CA + hostname verification 兼容性的服务器证书结果；在可成功完成真实 24580 握手前不贸然替换 legacy trust 行为。

## [Mod-v2.2.2] - 2026-09-12

### Fixed
- 修复 SSID 设为 0 时文本呼号错误显示为 `CALL-0` 的回归；APRS 文本/UI 现在按惯例将 SSID 0 显示为裸呼号，同时新增空值、0 与非 0 SSID 的回归测试。
- 诊断日志导出的异常 message / stack trace 现在会继续脱敏 password、passcode、secret、token 与精确经纬度，避免这些值绕过原有按字段名脱敏逻辑。

### Changed
- 正式 Release 的 ARM64 APK 文件名移除 `Recommended_` 前缀，与 ARMv7 使用统一命名规则。
- 新增全仓库 PR/main CI：执行 Graywolf synthetic 基线、ARM64 JNI、JVM 单测、阻断式 Debug/Release Lint、ARM64 Debug/Release 构建与 APK 内 Graywolf 校验。
- Release pipeline 收紧权限与供应链边界：普通验证默认只读；签名/地图密钥只在 tagged release 构建注入；GitHub Actions 固定到不可变 commit；MapLibre 13.5.1 原生源码校验固定 upstream commit。
- R8 mapping 作为 tagged GitHub Release 的永久资产发布；Gradle 依赖仓库收敛为 Google Maven 与 Maven Central。
- 版本更新为 `Mod-v2.2.2`（`versionCode 2026091200`）。

> 注：本版本未改变 APRS-IS 既有 LoTW/实验性 TLS 兼容模式。主流 Tier2 14580 入口仍为明文 TCP；在无法实时验证 `ssl.aprs2.net:24580` 的严格 CA/hostname 握手前，不贸然替换 legacy trust 行为。

## [Mod-v2.2.1] - 2026-08-30

### Added
- Live Updates / promoted ongoing notification 增加按后端模式与当前动作变化的短状态：IC-705、APRS-IS、AFSK、KISS、Kenwood、TNC2 等可分别显示连接、待机/在线/监听、接收、发射、重连与错误；位置信标发送单独显示“发送信标”。
- 新增透明背景、纯单色 APRS 通知小图标，适配 Android SystemUI 的状态栏与 Live Updates 胶囊着色规则。
- Live Updates 状态文案新增英文、简体中文、繁体中文（台湾/香港）、日语、韩语、德语、法语、西班牙语、巴西葡萄牙语和俄语资源；其它语言回退默认英文。

### Fixed
- 瞬时接收/发射/信标状态使用 generation/token 防止延迟回落覆盖后续的重连或错误状态。
- 单次定位的“等待定位”状态与现有 15 秒定位监听超时对齐，约 16 秒无结果时自动回到当前后端待机/在线状态，避免状态长期卡住。

### Changed
- 版本更新为 `Mod-v2.2.1`（`versionCode 2026082905`）。

> 注：Android 是否实际提升 promoted ongoing notification、胶囊背景颜色与最终文字截断仍由 SystemUI 决定；本版本不把软件侧 TX 状态描述成 IC-705 硬件 PTT ACK 的精确实时反馈。

## [Mod-v2.2.0] - 2026-08-30

### Added
- Android 16+ 的通知设置新增“状态栏实时动态”开关。启用后，正在运行的 APRS 前台服务可请求 promoted ongoing notification，并以短文本 `APRS` 参与系统 Live Updates / status chip 展示；普通 APRS 消息通知仍保持普通通知，不会被提升。
- 当系统尚未允许 promoted notifications 时，开启开关会先显示说明对话框并跳转 Android 对应系统设置；返回应用后只有在系统实际允许时才写入启用状态，不额外保留独立“权限状态”设置项。

### Changed
- 完成 `AprsService` 后端职责的增量拆分：偏好读取、backend 生命周期、即时定位、packet send、packet persistence/parsing、post follow-up 与 runtime state 分别收敛到窄接口/coordinator；保留原有 SharedPreferences、SQLite schema、Service 兼容入口、APRS 行为与 IC-705/Graywolf/PTT 关键路径。
- Live Updates 仅在 Android 16+、App 内开关开启且系统允许 promoted notifications 时请求；系统权限被撤销后重新进入通知设置会同步关闭 App 内开关，运行中的前台通知会复用原 notification ID 即时刷新。
- 版本更新为 `Mod-v2.2.0`（`versionCode 2026082904`）。

> 注：Live Updates / status chip 是否被 SystemUI 实际提升仍由 Android 系统决定；CI 可验证 API、资源、Lint 与 APK 构建，但不能替代 Android 16/17 真机状态栏展示验收。

## [Mod-v2.1.0] - 2026-08-29

### Added
- 本地 PCM AFSK1200 接收核心迁移到 Graywolf `graywolf-demod 0.14.13`：IC-705 WLAN 12 kHz、普通 AudioRecord 11.025 kHz 与 Bluetooth SCO 8 kHz 统一经过 Rust JNI 多解调器接收链路；Graywolf native 不可用时明确失败，不再静默回退旧 Java demodulator。
- 新增 Graywolf 专项 CI 与可重复 synthetic AX.25/Bell 202 回环：覆盖 8 kHz、11.025 kHz、12 kHz、非 packet 边界碎片输入，以及固定噪声、DC offset、削波和 1200/2200 幅度失衡的轻度受损信道基线。
- 设置页新增“开源致谢与应用链接”，列出 APRSdroid、Graywolf、Dire Wolf、MapLibre、OkHttp、AndroidX 与 APRSLocus 等项目/相关应用；普通 HTTP/HTTPS 外链统一优先使用 AndroidX Browser Custom Tabs，并保留系统浏览器 fallback。

### Fixed
- IC-705 session 恢复改为角色化 liveness：CONTROL 继续作为整套 session 的权威存活信号；CI-V/AUDIO 超时先做 stream-local rediscovery，连续失败再升级完整 reconnect；TX 期间 AUDIO RX 静默和 PTT OFF 后恢复宽限期不再误触发整 session teardown。
- 补充 recovery/link-state 自动化测试与独立 CI，覆盖 CONTROL 超时、CI-V/AUDIO 局部恢复、TX/grace 行为和恢复升级条件。

### Changed
- 生产接收路径移除旧 `Afsk1200Demodulator` 与已不可达的 multimon Java/JNI RX 代码；旧 `jsoundmodem` / `Afsk1200Modulator` 仅保留用于稳定的 TX AFSK PCM 生成及 host-JVM 测试辅助。
- Graywolf ARM64/ARMv7 JNI 改为从固定 upstream commit `34cd0111b7a40e7d91607699b7b4dd188574970a` 源码构建到 `build/generated/rustJniLibs`；提交 `Cargo.lock` 并对测试/Android native 构建使用 `--locked`，Release 同时校验 JNI exports、16 KiB 对齐、APK 内 native SHA-256，并附带 pinned Graywolf 对应源码归档。
- `AGENT.md` 成为唯一当前工程维护规范正文，`AI_CONTEXT.md` 只保留兼容入口。
- 版本更新为 `Mod-v2.1.0`（`versionCode 2026082903`）。

> 注：synthetic 回环用于保证可重复 DSP/打包基线，不能替代真实 IC-705、真实射频弱信号与低功率/假负载 TX 验证。

## [Mod-v2.0.4] - 2026-08-28

### Fixed
- 修复四个底栏一级页面切换仍对整页执行横向位移、在台站等重页面上造成掉帧的问题；顶层 `NavHost` 现在不再做整页 enter/exit/pop 转场，只保留 Material 3 底栏自身的选中动效，并恢复 `findStartDestination()` 的保存/恢复路径以保持“台站”根页常驻。
- 修复聊天返回时 Android predictive back、Navigation Compose pop motion 与应用自定义 Activity motion 叠加的问题；聊天重新作为 `MessageActivity` 二级页面，由 Android 系统窗口与 BackDispatcher 统一负责前进/返回动画，顶部返回按钮也走同一 BackDispatcher。
- 修复通知设置与连接/定位等其它设置子页动效模型不一致的问题；通知设置改为轻量 `NotificationSettingsActivity`，页面创建和频道入口都不执行或等待 NotificationChannel 创建。
- 修复消息通知点击需要先唤醒 `HubActivity`、再由 Compose `LaunchedEffect` 二次启动聊天的问题；通知 PendingIntent 现在一次建立 `HubActivity(消息) → MessageActivity` Activity 栈，返回直接落到消息主页。

### Changed
- 删除全局 `android:windowAnimationStyle` 和四个 `m3_activity_*` 自定义窗口动画资源；聊天、台站详情、通知设置、连接/定位设置等普通二级 Activity 使用 Android 平台默认 Activity motion 与 predictive back。
- 打开单个 NotificationChannel 详情仍会跨应用进入 Android 系统 Settings；应用侧不再等待频道创建，但系统 Settings 冷启动或厂商系统自身掉帧不属于 APRSdroid 可完全消除的范围。
- 版本更新为 `Mod-v2.0.4`（`versionCode 2026082902`）。

## [Mod-v2.0.3] - 2026-08-28

### Fixed
- 修复从地图、消息或报文等任意底栏页面返回“台站”时，由于 `stations` 同时是 NavGraph 起始目的地而走特殊 pop 路径，导致转场生命周期与其它一级页面不一致并出现卡顿；一级导航现在统一 pop 到 NavGraph entry，再按目标 route 恢复状态，四个底栏目的地使用同一 navigate/restore 路径。
- 修复一级页面切换时对整页执行 alpha 混合增加合成开销的问题；底栏切换改为 140/120 ms 的小幅纯横向位移，避免台站 LazyColumn 与 APRS symbol Canvas 在动画期间承担额外整页透明度合成。
- 修复聊天返回消息主页或其它来源一级页时动效与项目其它二级页面不一致的问题；聊天前进/返回统一使用现有 Material Activity motion 的 280/240 ms、25% 前景位移与 12% 背景位移语义。

### Changed
- 版本更新为 `Mod-v2.0.3`（`versionCode 2026082901`）。

## [Mod-v2.0.2] - 2026-08-28

### Fixed
- 通知设置不再使用与其它设置页不一致的嵌套 `NavHost` 整页 slide；改为复用项目现有 Activity motion 参数的覆盖层转场，进入时前景从右侧 25% 滑入并淡入、底层主设置轻移至左侧并降至 75% 不透明度，返回方向相反。
- 修复通知设置仍有可感知停顿的问题：NotificationChannel 改为进程级一次确保，Application 在后台预热，前台服务和消息通知在真正发送前保留同步兜底；进入通知页或点击频道设置时不再等待 `createNotificationChannel()`。
- 从 Android 系统频道设置返回通知页时不再刷新被覆盖的整张主设置页，避免无意义的偏好读取和地图可用性检查造成掉帧。

### Changed
- 主设置中的可用地图模式列表在 Compose 生命周期内只计算一次，避免通知子页切换触发重复 Google Play Services 可用性检查。
- 版本更新为 `Mod-v2.0.2`（`versionCode 2026082900`）。

## [Mod-v2.0.1] - 2026-08-28

### Added
- 新增“紧凑列表”显示模式，可在“设置 → 地图与显示”中切换，也可从台站/报文页菜单快速切换；该模式只收紧留白和图标尺寸，不覆盖 Android 系统字体缩放。

### Fixed
- 修复主界面迁移到 Navigation Compose 后默认 cross-fade 导致一级页面出现明显整页淡入淡出的问题；一级页改为短促、方向明确的 Material 风格切换，聊天继续保留二级前进/返回层级动画。
- 修复进入“通知设置”仍会短暂卡顿的问题：通知设置并入 `PrefsAct` 内部 Compose 导航，删除独立 `NotificationPrefs` Activity，并将 NotificationChannel 确保过程移到后台线程，避免首帧前同步 Binder 调用。

### Changed
- 台站列表和报文列表默认密度收紧约 10–15%；缩小台站 symbol、卡片 padding 和卡间距，并降低报文卡片 padding/间距。
- 系统字体放大时优先减少非核心留白；台站备注在较大 fontScale 下限制为一行，正文仍遵循系统字体比例。
- 版本更新为 `Mod-v2.0.1`（`versionCode 2026082899`）。

## [Mod-v2.0.0] - 2026-08-28

### Added
- 新增统一的 Material 3 顶层导航壳，底部固定为“台站 / 地图 / 消息 / 报文”四个一级目的地，并使用 Navigation Compose 保存和恢复各一级页面状态。
- 地图加入主 `NavHost`：高德、OpenStreetMap、自定义瓦片继续由 MapLibre Native 渲染，Google 普通/卫星图继续由 Google Maps SDK 渲染，图源切换不再通过顶层 Activity 跳转。
- 点对点聊天加入主导航栈；聊天页作为二级页面自动隐藏底部导航。

### Fixed
- 修复从台站、消息列表、地图台站卡进入聊天后的返回语义：返回会回到实际来源页面，而不是退出应用或跳到错误的一级页。
- 消息通知改为通过 `HubActivity` 构造“消息列表 → 聊天”导航栈；冷启动或已有实例收到通知时，返回均落到消息列表。
- 主导航中的台站、地图、消息和报文页面移除与底部导航重复的返回箭头、跨页按钮和临时菜单入口；报文页不再叠加第二层“发送位置 / 开始停止跟踪”底栏。

### Changed
- 台站页顶栏固定显示“台站”，完整呼号与 APRS 运行状态移入状态卡；跟踪启停放入状态卡，单次发送位置改为 Extended FAB。
- `HubActivity` 作为四个一级页面和应用内聊天的统一宿主；旧 `MapAct` / `GoogleMapAct`、`MessageActivity` 等仍保留给坐标选择器、外部入口或兼容路径，不要求整个应用删除所有 Activity。
- 嵌入式 MapLibre / Google `MapView` 生命周期由 Compose destination 跟随宿主 Lifecycle 管理，离开地图时保存相机位置并释放对应 View 生命周期。
- 版本更新为 `Mod-v2.0.0`（`versionCode 2026082898`）。

## [Mod-v1.9.7] - 2026-08-28

### Fixed
- 通知设置中的“消息通知”和“状态通知”入口不再在每次点击前重复创建系统通知频道；频道在页面创建时统一确保存在，点击后直接进入 Android 系统频道设置，减少不必要的主线程 Binder 调用。

### Changed
- 完成 Compose / Material 3 设置体系的遗留收尾：移除地图 About、APRS-IS passcode 等 `ComponentDialog + ComposeView` 兼容壳，以及 AndroidX Preference / AppCompat 的直接依赖、旧 Preference XML/主题和失去入口的旧通知配置。
- Android 8.1+ 通知行为统一以 `NotificationChannel` 为设置源，删除旧的 per-notification LED、振动、铃声读取与调用参数。
- IC-705 session 将音频乱序/sequence、scheduled task 注册、timing、connection-info timer/retry 等低风险纯逻辑拆为独立 policy/组件并补充 JVM 单测；PTT、TX pacing、鉴权 wire 行为和 CI-V 安全语义保持不变。
- 清理未使用的 lifecycle ViewModel Compose 依赖、旧通知资源、Preference 主题和 Ant/API 19 时代的 `project.properties`。
- 版本更新为 `Mod-v1.9.7`（`versionCode 2026082897`）。

## [Mod-v1.9.6] - 2026-08-27

### Fixed
- 修复位置设置页在 SmartBeaconing™ 为当前位置来源时，右侧值标签使用完整说明导致左侧标题和摘要被极端压缩换行的问题；设置页当前值改用短标签，选择对话框仍保留详细说明。
- 修正 Release Notes 生成逻辑：显式传入的 tag 优先于工作流环境变量，并按 `Mod-vX.Y.Z` 正确生成标题，避免再次出现 `main` 或重复 `Mod` 的发布说明标题。

### Changed
- 版本更新为 `Mod-v1.9.6`（`versionCode 2026082796`）。

## [Mod-v1.9.5] - 2026-08-27

### Fixed
- 修复“默认地图图源”设置项误直接打开地图的问题；现在会在设置页原地选择并保存默认图源，下次打开 APRS 地图时生效。
- 恢复主设置页的通知设置入口，并改为直接管理 Android 8.1+ 系统通知频道，避免继续暴露在受支持系统上无效的旧式单通知 LED/振动/铃声开关。
- 修复 APRS-IS 验证码未设置时仍显示“已设置”的状态判断。
- APRS SSID 选择恢复完整 0–15，并让长选项对话框可滚动；SSID 0 明确表示不附加后缀。
- 周期 GPS 设置页移除当前 `PeriodicGPS` 实现并未消费的距离、GPS 启用策略和网络定位开关，避免保存无实际效果的配置。
- APRS Objects 开关改为按目标布尔值写入，避免状态切换与 Compose UI 不一致。

### Changed
- 全面重写主设置、定位、SmartBeaconing、APRS-IS、IC-705、AFSK、TNC 与通知页面的中英文文案，移除中英混排、过时术语和含糊的旧翻译。
- 统一位置来源、SSID、中继路径、连接方式、GPS 策略、位置隐私、更新检查等设置的标题、摘要与选项表述。
- 清理呼号/APRS-IS 验证码对话框与 APRS 符号选择器文案，并将现代 Compose 设置流程中的硬编码界面文字迁移到可本地化资源。
- 版本更新为 `Mod-v1.9.5`（`versionCode 2026082795`）。

## [Mod-v1.9.4] - 2026-08-27

### Added
- 台站详情的历史 APRS 报文改为结构化解析视图，展示源/目标、路径、位置、速度/航向、海拔、频率、消息/备注等信息；每条记录提供正常尺寸的“显示原始数据”按钮按需展开 TNC2 原文。
- 主设置页增加“是否发送电量信息？”开关，仅 APRS-IS 生效；开启后在长度允许时向位置信标附加完整 `BAT:xx%` 字段，空间不足时整项省略，不发送截断字段。
- 首页台站单击/长按操作可互换，默认保持单击发消息、长按查看详情。
- 自动识别 destination 为 `APFMO*` 的 FMO 台站，并在台站卡片中以 `FMO` 标签在前、语音频率标签在后的顺序显示。

### Changed
- 应用名称统一为 `APRSdroid Mod`，修正历史默认状态中的 `APRSDroid Mod` 大小写；旧默认值会自动迁移。
- 版本/tag 命名改为 `Mod-vX.Y.Z`；本版本为 `Mod-v1.9.4`（`versionCode 2026082794`）。更新检查继续兼容历史 `vX.Y.Z-ic705` tag。
- 最低系统版本调整为 Android 8.1 / API 27。

## [v1.9.3-ic705] - 2026-08-26

### Added
- 增加持久化结构化诊断日志：关键 App、Android Network、IC-705 session/recovery、PTT 与崩溃事件同时写入 Logcat 和轮转 JSONL，并可从设置页导出诊断 ZIP。
- 设置页增加手动 GitHub Releases 更新检查；仅在用户点击时联网，不在启动或后台周期检查，也不自动下载或安装。

### Fixed
- 修复 IC-705 TX、session teardown 与 UDP send/close 的竞态；TX 在进入 draining/recovery 后停止音频发送，tracked packet 实际发送失败时不再留下伪重传记录。
- 收紧 PTT timer/watchdog 生命周期，旧 session generation 不再遗留 zombie callback；PTT OFF 仍坚持以电台 ACK 作为实际释放确认。
- CONTROL、CI-V、AUDIO 改为角色化 liveness：CI-V/AUDIO 超时优先执行 stream-local recovery，连续失败后才升级完整 reconnect；TX 期间 AUDIO RX 静默及 PTT OFF 后恢复宽限期不再误触发重连。

### Changed
- 正式 ARM64/ARMv7 OpenGL Release 保留官方 MapLibre Android 13.5.1 AAR 的 API、资源和依赖，但以同版本源码重新构建 `libmaplibre.so`，使用 CMake `MinSizeRel` + IPO/LTO，并在 APK 打包后重新执行 16 KiB `zipalign`、签名和 SHA-256 一致性校验。
- ARM64 `libmaplibre.so` 的同条件 strip 对比由 `10,843,520` B 降至 `6,707,856` B（减少 `38.14%`）；推荐 ARM64 OpenGL APK 由 `17,837,278` B 降至 `13,417,695` B（减少 `24.78%`）。
- APRS 符号表资源由 PNG 转为 WebP，并启用 Gradle configuration cache 以减少后续构建开销。
- 版本更新为 `1.9.3-ic705`（`versionCode 2026082693`）。

## [v1.9.2-ic705] - 2026-08-26

### Fixed
- IC-705 PTT 关闭在未收到电台 ACK 时不再回退为 `RX_IDLE`；状态保持为待释放并由绝对看门狗继续重试，避免把“本地发送成功但电台未确认”误判为 PTT 已释放。
- 修复数据库从历史 v1/v2 直接升级到当前 v4 时跳过中间迁移的问题。
- 配置文件导入增加允许键、类型、大小和字符串长度校验，并阻止 `service_running`、`firstrun` 等运行状态项被外部配置覆盖。
- 配置导入日志不再输出配置值明文。
- 将 `play-publish-credentials.json` 加入 `.gitignore`，降低 Play 发布凭据误提交风险。

### Changed
- 版本更新为 `1.9.2-ic705`（`versionCode 2026082692`）。

## [v1.9.1-ic705] - 2026-08-25

### 🔧 稳定性修复：IC-705 Wi-Fi TX 异常防御与 Socket 健壮性
* **[严重] IC-705 发射线程崩溃修复**：
  - 修复 IC-705 Wi-Fi 发射信标/短消息音频流（`startTxAudioStreaming`）过程中，若发生网络重连、Socket 关闭或通道解构时，`NoSuchElementException`、`IllegalStateException`、`SocketException` 逃逸至 `ic705-tx` 线程导致应用崩溃的问题。
  - 在 `Ic705RxSession` 中重构 `sendTracked`、`sendUntracked` 以及 TX 音频推流循环：
    - 增加严格的空安全查找与 `channel.isOpen` 检查。
    - 捕获传输层 I/O 与运行期异常，遇到网络异常时安全中止推流并自动调用 `pttStateMachine.forceRelease()` 安全释放电台 PTT，彻底杜绝崩溃和无线电卡 PTT 风险。
* **版本元数据**：
  - 更新版本为 `1.9.1-ic705`（`versionCode 2026082591`）。

## [v1.9.0-ic705] - 2026-08-25

### 🚀 100% Jetpack Compose 全量现代化重构与体验升级
* **100% Jetpack Compose 架构达成**：
  - 彻底清空并移除 `res/layout` 目录下的所有历史 XML 布局文件（0 个 XML layout 遗留）。
  - 全部页面（Hub、日志、消息列表、点对点会话、电台详情、地图控制悬浮层、主设置、连接设置、定位设置、通知设置、IC-705 诊断监控）均转换为纯 Compose + Material 3 实现。
  - 引入现代响应式架构：ViewModel + Repository + StateFlow + `collectAsStateWithLifecycle()`。
* **IC-705 Wi-Fi 实时诊断界面全面优化**：
  - 诊断控制按钮完整中文汉化（“开始诊断”、“停止诊断”），采用 48dp 药丸胶囊排版与单行自适应，彻底消除排版拥挤与文字截断。
  - 实时状态角标、2x2 关键解码指标（PCM 采样点数、已解码 AX.25 帧数、音频重置次数）与等宽字体事件日志卡片。
* **设置体验与 APRS 中继路径预设**：
  - 系统统一命名为“设置”，呼号（纯 3～7 位字符）与 SSID（-0 ～ -15）清晰隔离。
  - 主设置页去除了多余重复的 Wi-Fi 诊断入口。
  - APRS 路径预设一条也不自带，支持用户自定义输入、一键保存为预设 Chip、点击填入与叉号实时删除。
  - 将位置隐私设置（坐标模糊度、发送速度方位、发送海拔）平铺整合在“定位设置”最下方。
* **版本元数据**：
  - 更新版本为 `1.9.0-ic705`（`versionCode 2026082590`）。

## [v1.8.6-ic705] - 2026-08-25

### 🔧 七项 Bug 修复：游标逻辑、日志标签、资源泄露、重复发送、距离计算、配置残留与线程泄露
* **[严重] 地图电台 BottomSheet 弹窗失效修复**：
  - 修复 `StationBottomSheetHelper.show` 中 `cursor.moveToFirst()` 预消费与 `StationItem.fromCursor` 内部 `moveToNext()` 冲突，导致单行查询结果被跳过、BottomSheet 永远无法弹出的 100% 必现 Bug。
  - 补充 `Station.COLUMNS_MAP` 中缺失的 `TS` 列，修复电台时间戳始终显示为 1970 年的问题。
* **[中等] 发射信标日志标签错误修复**：
  - `AprsService.sendPacket()` 改用 `TYPE_TX` 替代 `TYPE_POST` 写入数据库，修复日志页面所有自己发出的位置信标全部显示绿色 "RX" 接收徽章的问题。
  - 扩展 `addPost` 中 `parsePacket` 守卫条件覆盖 `TYPE_TX`，确保发射包仍被解析入 stations 表。
  - 扩展 `getExportPosts` 导出查询过滤条件（`type in (0, 3)` → `type in (0, 3, 4)`），确保 TX 包被纳入日志导出。
* **[中等] 日志导出空结果 Cursor 泄露修复**：
  - `UIHelper.LogExporter` 在 `c.count == 0` 分支补充 `c.close()`，修复空导出时 SQLite Cursor 句柄泄露。
* **[中等] 消息 Activity 重建重复发送修复**：
  - `MessageActivity.onCreate` 添加 `savedInstanceState == null` 守卫，防止屏幕旋转、暗黑模式切换或进程恢复时重复向空中无线电/APRS-IS 发射报文。
* **[轻微] 未定位时 Null Island 虚假距离修复**：
  - `HubStationScreen`、`StationDetailScreen`、`StationBottomSheet` 三处距离计算添加 `hasMyPosition` 守卫，当设备未获得 GPS 定位时显示 `"—"` 替代从 (0°, 0°) 计算出的荒谬万公里距离。
* **[轻微] 呼号 SSID 去除后旧值残留修复**：
  - `PasscodeDialog.saveFirstRun` 当用户输入不含 `-` 的纯呼号时，执行 `remove("ssid")` 清除 SharedPreferences 中残留的旧 SSID。
* **[轻微] TCP 后端 Executor 线程泄露修复**：
  - `TcpUploader.stop()` 补充 `executor.shutdown()`，防止服务反复停止/启动时 `SingleThreadExecutor` 线程资源累积泄露。
* 版本元数据更新为 `1.8.6-ic705`（`versionCode 2026082586`）。

## [v1.8.5-ic705] - 2026-08-25

### Changed
- IC-705 Wi-Fi 诊断页重构为 Compose Material 3 实现（`Ic705RxDiagnosticScreen`），包含双通道连接参数、实时数据仪表盘和内存事件流。
- 停用 V1 (JAR) 签名，改用 Android V2、V3、V4 签名。
- 版本元数据更新为 1.8.5-ic705。

## [v1.8.4-ic705] - 2026-08-25

### Fixed
- PTT OFF 连续发送失败后增加安全释放尝试与重试机制。
- 修复配置导出无法打开目标文档时误报成功的问题，并指定 UTF-8 编码。
- 统一 MapLibre 依赖与 OSM 请求的版本常量。
- Google 图源可用性改为检查 Google Play 服务的实际状态。
- 清理 Compose 页面与 IC-705 诊断页硬编码中文，默认提供英文资源，保留简体中文资源。

### Changed
- 更新 Lint Gradle DSL 写法。
- 同步 README 与工程交接文档策略。
- 版本元数据更新为 1.8.4-ic705。

## [v1.8.3-ic705] - 2026-08-25

### Changed
- `androidx.appcompat:appcompat` 升级至 1.8.0。
- `com.google.android.material:material` 升级至 1.14.0。
- `com.squareup.okhttp3:okhttp` 升级至 5.3.0。
- 调整 Google 地图构建逻辑：无 Key 时隐藏 Google 图源，无 Google Play 服务时回退 MapLibre。
- 版本元数据更新为 1.8.3-ic705。

## [v1.8.2-ic705] - 2026-08-25

### Changed
- 偏好设置弹窗迁移至 Material 3 风格。
- 发布产物调整为仅保留 OpenGL 渲染管线版本（arm64-v8a 和 armeabi-v7a）。
- 移除顶栏调试图标，支持长按顶栏标题生成系统诊断报告。
- GitHub CI 与本地 Release 构建启用 V1、V2、V3、V4 签名。
- 版本元数据更新为 1.8.2-ic705。

### Fixed
- 修复部分定制 ROM 前台定位服务使用多色图标导致的 `BadNotificationException`，改用单色矢量图标。
- 修复全新安装无数据时打开地图排序触发 `SQLiteException` 的问题。

## [v1.8.1-ic705] - 2026-08-25

### Fixed
- 修复冷启动时 OkHttpClient 初始化触发 MapLibre 上下文校验导致的崩溃。
- 增加 CI-V PTT OFF 的 ACK 握手确认与定时重试机制。
- 适配 Android 14+ 广播注册规范，使用 `RECEIVER_NOT_EXPORTED`。
- 规范化 USB TNC 权限请求与设备插拔监听，适配 Android 12+ 约束。
- 版本更新为 1.8.1-ic705。

## [v1.8.0-ic705] - 2026-08-24

### Changed
- Release 产物重组为独立规格。
- 启用 R8 代码优化/混淆和资源裁剪。
- OpenStreetMap 请求统一 User-Agent，并显示版权信息。
- Google 图源配置改为仅从 CI Secret 注入，移除源码内置 Key。
- 发布流水线增加验签和 ABI 检查。
- 版本元数据更新为 1.8.0-ic705。

## [v1.7.1-ic705] - 2026-08-24

### Changed
- 地图引擎由 Mapsforge 0.3.0 迁移至 MapLibre Native 13.5.1。
- 优先使用 Vulkan 渲染，不支持则回退 OpenGL。
- APRS 符号、标签等地图元素迁移至 GeoJSON/SymbolLayer 实现。
- Google 图源切换路由优化，不再由 Google SDK 代绘其他瓦片。
- 版本更新为 1.7.1-ic705。

### Removed
- 删除旧 Mapsforge 聚合 JAR 及专用瓦片下载器。

## [v1.6.3-ic705] - 2026-08-24

### Changed
- 地图坐标、通知铃声选择和权限申请迁移至 AndroidX Activity Result launcher。
- 日志与配置导出改用应用专属 Documents 目录并使用 FileProvider 分享。
- 修复 1001 条 Android Lint 警告，补全语言复数分支与拼写。
- IC-705 诊断、数字中继预设和关于界面的默认文案改为英文，清理硬编码中文。
- 版本元数据更新为 1.6.3-ic705。

### Removed
- 删除外部存储读写权限声明。
- 删除 86 个无用资源标识及其翻译。

## [v1.6.2-ic705] - 2026-08-24

### Changed
- HTTP POST 后端从 Apache `DefaultHttpClient` 迁移到 `HttpURLConnection`，增加超时与规范化请求头。
- 配置导入改用 Activity Result `OpenDocument`。
- 版本元数据更新为 1.6.2-ic705。

### Removed
- 删除旧版 Okio 依赖。

## [v1.6.1-ic705] - 2026-08-24

### Removed
- 删除 5 个 RecyclerView 源文件和 13 个旧 View/XML 布局。
- 移除未使用的 `PacketDroid` Git 子模块。
- 清理已失效的 ProGuard 规则与无用导包。
- 删除 IC-705 Wi-Fi 网络选择器中的旧 API 分支及 `requestLegacyExternalStorage` 属性。
- 版本元数据更新为 1.6.1-ic705。

## [v1.6.0-ic705] - 2026-08-24

### Changed
- 提升 `compileSdk` / `targetSdk` 至 API 37。
- 为局域网连接增加 `ACCESS_LOCAL_NETWORK` 权限声明及运行时授权。
- 构建链升级：Gradle 9.5.0, AGP 9.3.2, Kotlin 2.2.10, Compose 2026.08.00。
- 拆分 Java/Kotlin 源集，更新测试组件与 Gradle DSL。
- README 重写为中英双语，并扩充 AI_CONTEXT.md。
- 版本元数据更新为 1.6.0-ic705。

### Fixed
- 修复 Kotlin 2.2 相关的 Intent 空安全及冗余 Service 生命周期入口。

## [v1.5.15-ic705] - 2026-08-24

### Added
- 发布流水线新增单元测试、Lint 与版本标签校验。

### Fixed
- 修复 Lint 报告的权限、主题及文档 URI 权限问题。
- 增加 PTT OFF 发送失败的看门狗重试逻辑。

### Changed
- 移除旧版 Okio 依赖，更新 JUnit 4，修正文档说明。
- 版本元数据更新为 1.5.15-ic705。

## [v1.5.12-ic705] - 2026-08-24

### Added
- 地图点击电台时弹出 Material 3 BottomSheet，显示相关信息并提供快捷入口。
- 关于对话框改为 Compose Material 3 实现。

### Changed
- 地图页顶栏标题统一为 "APRS 地图"。

## [v1.5.11-ic705] - 2026-08-24

### Changed
- 报文日志页（`LogActivity`）重构为 Compose 界面，支持分类颜色、实时搜索、快速过滤。
- 地图界面缩放控件与定位按钮重构为 Material 3 悬浮按钮。
- 短消息传输状态文案优化。

### Removed
- 移除旧版 `ZoomButtonsController` 缩放条。

## [v1.5.10-ic705] - 2026-08-24

### Fixed
- 修复从地图或日志页按返回键直接退出应用的问题，恢复导航栈。
- 修正主界面顶部菜单弹出的锚点位置。

## [v1.5.9-ic705] - 2026-08-24

### Changed
- 主界面台站列表（`HubActivity`）重构为 Compose 界面。
- 消息会话总览页（`ConversationsActivity`）重构为 Compose 界面。

## [v1.5.8-ic705] - 2026-08-24

### Changed
- 引入 Jetpack Compose 与 Material 3 框架，支持动态取色。
- 短消息聊天页（`MessageActivity`）重构为 Compose 界面，更新布局并支持长按操作。
- GitHub Actions 配置更新 Node.js 版本以消除警告。

## [v1.5.7-ic705] - 2026-08-24

### Changed
- 地图偏好设置实现动态联动，根据所选图源显示或隐藏相应配置项。
- 精简自定义瓦片默认值。

## [v1.5.6-ic705] - 2026-08-24

### Fixed
- 修复短消息发送后列表未即时刷新的问题。
- 修复卡片背景溢出遮挡圆角的问题。

### Changed
- 短消息聊天界面升级发送状态显示。
- 更新 APRS 矢量图标。

## [v1.5.5-ic705] - 2026-08-24

### Changed
- （无详细记录：即时位置信标触发修复 & V1+V2+V3 签名 & 原生地图脱壳）

## [v1.5.4-ic705] - 2026-08-24

### Added
- 新增多瓦片地图源支持，包含高德、OpenStreetMap、谷歌地图及自定义瓦片。

### Changed
- 适配 Android 12+ 动态取色。
- 设置 `android:allowBackup="false"`。
- 统一诊断页配置存储。

### Removed
- 替换旧版 `AlertDialog` 为 `MaterialAlertDialogBuilder`。
- 替换旧图标为 Vector 矢量图标。

## [v1.5.3-ic705] - 2026-08-23

### Fixed
- 修复诊断页硬编码 48kHz 导致无法解码的问题，修正为 12kHz。
- 增加 PTT 发射看门狗，超时自动释放。
- 修复并发数据竞争。
- 修复 CI 脚本路径泄露，更新 README 协作者名单。

### Removed
- 清理死代码与过时注释。

## [v1.5.2-ic705] - 2026-08-23

### Changed
- 将应用内 Dialog 替换为 `MaterialAlertDialogBuilder`。
- 规范并清理权限声明，适配 Android 12+ 蓝牙权限要求。
- 更新 README 协同模型名单。

## [v1.5.1-ic705] - 2026-08-23

### Fixed
- 修复顶栏在 AppCompat 下隐藏的问题，改用 `MaterialToolbar`。

### Changed
- 关于对话框重构为 Material 3 布局。

## [v1.5.0-ic705] - 2026-08-23

### Changed
- 使用 `RecyclerView` 和 `ListAdapter` 替换旧版 `ListActivity` 和 `SimpleCursorAdapter`。
- 引入强类型数据模型解耦 UI 与 Cursor。
- `HubActivity`、`LogActivity`、`ConversationsActivity`、`MessageActivity`、`StationActivity` 升级至 `RecyclerView`，接入进度指示器。

## [v1.4.3-ic705] - 2026-08-23

### Removed
- 删除 Scala 兼容类 `MyAsyncTask.java` 和废弃的 `scalroid` 插件。
- 移除冗余的系统版本兼容分支代码及废弃回调。
- 移除冗余的硬编码路径。

## [v1.4.2-ic705] - 2026-08-23

### Changed
- 将诊断入口移至「连接偏好设置」专属条目。
- 诊断界面重构为 Material 3，自动读取电台配置并更新数据看板样式。

## [v1.4.1-ic705] - 2026-08-23

### Added
- 增加消息与会话的删除功能，支持单条删除和全部清空。

### Removed
- 移除顶部的实验性 Wi-Fi 诊断入口。

## [v1.4.0-ic705] - 2026-08-23

### Changed
- 适配 Target API 36 (Android 16)。
- 升级至 Gradle 8.8, AGP 8.4.2, Kotlin 1.9.24。
- 将 `android.preference` 迁移至 `androidx.preference`，并接入 `MaterialToolbar`。
- 重构 Activity 切换动画为 Material 3 共享轴平滑动效。
- 默认注释字段更新为 `APRSDroid Mod`。
- 关闭混淆（`-dontobfuscate`）。

## [v1.3.4-ic705] - 2026-08-23

### Changed
- 新建独立 Activity 处理通知与隐私设置。
- 适配 Dialog 的 `WindowInsetsController`，防止崩溃。

## [v1.3.3-ic705] - 2026-08-23

### Fixed
- 修复首选项点击时 summary 无限累加的 Bug。

### Changed
- 统一首选项图标的 Material 3 浅青色圆角底板。
- 开启 Gradle 并行编译与增量编译。

## [v1.3.2-ic705] - 2026-08-23

### Added
- 在设置中新增 Google 地图自定义 API Key 输入项。

### Fixed
- 修复地图加载时误调 `finish()` 的循环关闭 Bug。
- 修复首选项中 null 字符串拼接的问题。

### Changed
- 替换旧图标为 Material 3 矢量图标。
- 优化偏好设置分组标题样式并补充缺失图标。

## [v1.3.1-ic705] - 2026-08-23

### Fixed
- 将 `AprsService` 属性改为懒加载，解决空指针崩溃。
- 修复连接首选项与定位偏好的 XML 装载与变更监听。
- 修复诊断入口路由。
- 补齐 Google 地图的生命周期回调代理。

## [v1.3.0-ic705] - 2026-08-23

### Changed
- 移除 Scala 代码，转写为 Kotlin 1.9+。
- 移除 `scalroid` 插件与 Scala 依赖，切换至 Gradle 8 构建体系。

## [v1.2.8-ic705] - 2026-08-23

### Fixed
- 补全 Android 14 前台服务所需的 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` 属性声明以修复崩溃。
- 修复前台服务权限按位组合问题。
- 内部广播注册改为 `RECEIVER_NOT_EXPORTED`。
- 修复退出服务时通知栏残留问题。

## [v1.2.7-ic705] - 2026-08-23

### Fixed
- 优化网络选择器以防止热点断连竞态。
- 修复多语言包中占位符格式错误。

## [v1.2.6-ic705] - 2026-08-23

### Fixed
- 增加广播注销异常保护。
- 优化 CI 流水线签名流程，防止私钥解析异常。

## [v1.2.5-ic705] - 2026-08-23

### Added
- 新增 AI_CONTEXT.md，整理项目架构与开发规范，并更新 README。

## [v1.2.4-ic705] - 2026-08-23

### Changed
- 回滚试验性诊断页面，恢复原先的呼号排版。
- 绑定 Git 提交者身份。
- 版本元数据更新为 1.2.4-ic705。

# 更新日志 (Changelog)

所有针对 APRSdroid IC-705 (Wi-Fi Mod) 的重要更新和版本迭代记录均归档于此。

---

## [v1.2.0-ic705] - 2026-08-23

### Changed
- 呼号和报文字体更新为高对比度配色（大洋青与深色等宽字体）。
- 频率和距离配色调整。
- 修复台站详情页布局并更新底部按键样式。

## [v1.1.0-ic705] - 2026-08-23

### Changed
- 界面配色与排版适配 Material 3 动态取色。
- 设置图标统一为 40dp 胶囊底板。
- 支持 Android 13+ 动态桌面图标。
- 适配 Material 3 边距、卡片及圆角效果。
- Target SDK 升级至 API 36/37，Min SDK 提升至 24。
- 移除多余的兼容代码并新增全自动化 CI/CD Release 流水线。

### Fixed
- 修复单发位置逻辑，点击单发可立即发送已知位置。
- 允许智能信标单发越过限频限制。

---

## [v1.0.0-ic705] - 2026-08-20

### Added
- 支持通过 Wi-Fi UDP 局域网协议连接 IC-705。
- 内置 AFSK 调制解调器（12kHz 采样率）。
- 支持 CI-V PTT 自动控制。
- 支持独立的 Wi-Fi 路由设置。
- 增加应用常驻通知的一键退出按钮。
