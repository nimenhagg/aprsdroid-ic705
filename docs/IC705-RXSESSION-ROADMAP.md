# IC‑705 RxSession 拆分路线图

## 基线与目标

2026 年 12 月 5 日检查了 `nimenhagg/aprsdroid-ic705` 的远端 `main`：`ad730dc`。此前审查的 `a8dbd87` 到该提交只有网站文档变化，IC‑705 实现与测试相同。`src/ic705/session/Ic705RxSession.kt` 基线为 **1,776 物理行**，含注释和空行。正式开工时从当时的 `main` 建独立分支，建议名 `refactor/ic705-rx-session`。先检查下面列出的竞态是否已修复，再在新基线复测。本文可放在该分支的 `docs/IC705-RXSESSION-ROADMAP.md`。

目标是让 Session 保留状态转移、socket 代次与动作编排。维护者应能直接定位关闭、CONTROL 握手与 RX 音频的状态所有者。总体代码量可能持平或小幅增加，行数用于评估边界的规模。

| 里程碑 | 主文件预计净减 | 主文件预计体量 |
|---|---:|---:|
| PR 1：竞态测试与修复 | 约 0 | 约 1,780 行 |
| PR 2：关闭流程 | 85–130 行 | 约 1,650–1,700 行 |
| PR 3：CONTROL 握手 | 再减 150–205 行 | 约 1,440–1,550 行 |
| PR 4：RX 音频 | 再减 85–135 行 | **约 1,300–1,460 行** |
| 可选：TX 音频发送 | 再减 80–120 行 | **约 1,190–1,380 行** |

估算以原方法范围为起点，扣回留在 Session 的接线和状态检查。关闭以 `close` 至 `finishReleaseBeforeClose`（约 126 行）为主体，另涉及字段。CONTROL 以 `handleControlSessionPacket` 至 `sendConnectionInfo`（约 178 行）和 ConnectionInfo 定时器（约 28 行）为主体。RX 以 `enqueueAudio`（约 50 行）、receiver 创建、生命周期字段、reset 和清队列为主体。TX 的 PCM 准入及发送合计约 142 行，准入和关 socket 的互斥留在 Session。行数区间是规划估算。

## PR 1：先验证迟到 Stop 与终态 close 的竞态

- 在 `Ic705RxSessionTest` 复用可控 executor 或阻塞点，固定普通 `stop()` 通过 `closed` 检查后暂停、`close()` 的 Stop 先进入 PTT 释放等待、普通 Stop 再入队的顺序。投入可判定的 CI‑V 释放应答，检查终态关闭回调和 worker 退出。基线代码 `Ic705RxSession.kt:239`、`:398`、`:480` 显示后到的 Stop 可能覆盖 `afterRelease`，实际结果以测试为准。
- 优先用 latch 或手动任务控制交错。定点修复：终态完成动作只登记一次，普通 Stop 可以影响待执行的转移，无法覆盖终态完成动作。
- 验收：`stop()` 之后仍能 `start()`；多次 `close(onClosed)` 每个已登记回调各执行一次；终态之后的 `stop()` 不影响清理；已完成时新登记的回调仍能得到通知。把测试和行为修复放在同一 PR，保持分支可运行。

## PR 2：集中关闭状态，保留所有权和执行顺序

| 所有者 | 职责 |
|---|---|
| Session / control executor | reducer 的事件与动作、socket 代次、CI‑V 回包分发、关 socket、普通 Stop 与底层恢复 |
| 内部关闭组件 | 请求合并、待释放转移、终态完成、回调登记。Session 接入现有 worker 停机与等待动作 |
| PTT 状态机 | PTT 能否发送音频，电台是否仍可能处于发射，OFF ACK / 必要的状态回读 |
| Backend Controller / `Ic705SessionGate` | 旧 backend 代次失效、decoder 清理、固定端口租约、获取新 Wi‑Fi 和重连 |

- 保留 `pttStartLock` 与开始 PTT 的互斥。等待释放期间让当前 socket 代次的 CI‑V 和 control executor 继续处理 ACK、回读及重试。沿用现有 25 ms 检查、3.5 秒上限及状态回调先于动作的顺序。当前代码的 socket 代次和 Controller 的会话代次各自保留。
- 本地清理完成以 socket 关闭、RX/TX worker 退出为准。未确认的 PTT 状态独立保留。Controller 在关闭回调后还要成功关闭 decoder、确认 PTT 不再可能断言，才能释放租约和安排自动重连。
- 保留 Controller 5 秒关闭期限。超时后若迟到的安全关闭最终释放租约，可以显式重启，原自动重试保持终止。
- 验收复用 `closeDuringTransmitKeepsCivAliveUntilRadioConfirmsRelease`、`closeWithoutPttReplyKeepsReleaseUnconfirmed`、`closeCallbackWaitsForBlockedPcmWriteAndQueuedAudioDoesNotRunAfterClose`、`recoveryWaitsForAsynchronousCloseBeforeArmingRetry`、`replacementCannotStartAfterPriorControllerFailsToConfirmPttRelease`、`lateSafeCloseAfterTimeoutAllowsExplicitRestart`。加上 PR 1 的交错用例。保留生产 Controller 负责整代重连的入口，以及 Session 自身 `autoReconnect` 模式的现有测试。

## PR 3：收拢 CONTROL 握手

- 复用 `Ic705ControlWireState`、现有 codec 和 retry policy。按所有权搬入登录、token、ConnectionInfo、status 的相关报文处理。返回现有事件或执行窄接口，保留线上的发送与事件顺序。Session 继续触发 reducer、管理 socket 和按代次取消定时器，通用 ping、发现和重传暂留原位。
- 验收：复用 CONTROL 相关用例，重点核对 token 更新与 reset、重授权、忙公告、零端口 status、ConnectionInfo settle/retry 的替换与取消、报文序列。保留 WFVIEW 和诊断配置的协议行为。

## PR 4：集中 RX 音频生命周期

- 在 `Ic705RxAudioReceiver` 外收拢队列、当前 receiver、首帧和 reset 的协调。保留 socket 代次校验、关机屏障与 RX 写入原子性，在 control executor 上继续发布现有事件。先画出 `audioLifecycleLock` 覆盖范围，再迁移字段。只改这一条链路。
- 验收：旧代 socket/任务失效，AUDIO 局部恢复重建 receiver，阻塞 PCM 写期间 close 回调不会提前，队列满时仍丢最老帧，断流 reset 的次数和原因符合原行为。

## 阶段二：TX、watchdog 与 UDP 通道所有权

| 所有者 | 职责 |
|---|---|
| `Ic705SessionTransmitAudio` | TX pacing、drain、cooldown，并持有准入时的 AUDIO 运行时 |
| `Ic705SessionStreamWatchdog` | 角色化超时、局部恢复尝试和 TX 后 AUDIO 宽限 |
| `Ic705SessionChannels` | 当前 UDP 运行时、端点 ID、序列、发送、重传缓存和 ping |
| `Ic705SessionChannelLifecycle` | CONTROL / CI-V / AUDIO 发现、READY、定时重探测、ping 和 tracked idle |
| `Ic705SessionDatagrams` | 控制线程上的报文校验、通道活动记录、协议分派和拒收诊断 |
| `Ic705RxSession` | reducer 动作、socket 代次与关停准入、RX PCM 入队、定时器和 TX 准入 |

- 每个 runtime 持有本代 socket 和重传缓存。发送失败时先删除缓存条目，再允许并发 retransmit 查询。旧 runtime 退役后拒绝新发送。
- 等待 PTT OFF ACK 或回读时，当前 CI-V 仍可收发。放弃等待的时限与后续 backend 接管限制沿用关停流程。
- 回归覆盖旧代定时器和报文、旧 AUDIO runtime 发送与重传、发射中 stop 等待放开 PTT，以及局部恢复动作次序。
- 诊断 profile 的 AUDIO 局部恢复仍有既有缺口。恢复会清除 PCM receiver，随后来自原端点的 `I_AM_HERE` 会被重复发现检查跳过。单独修复时需验证 receiver 能重建，并保持该 profile 的 READY 发送规则。

## 每个 PR 的检查

- 跑仓库主 CI 同等的 `verifyArchitecture`、`testArm64OpenglDebugUnitTest`、Debug/Release Lint 和 ARM64 Debug/Release 构建。核对相同提交的 CI 结果。变动 IC‑705 独立编写文件时，按仓库规则维护 `LICENSING.md` 的计数。
- 生命周期、恢复或 TX 的改动，按仓库真机要求用已有 IC‑705 bench 用例复核正常发送与中途停止。另覆盖发射中断链后的两条结果：能确认 OFF 才允许旧代清理后的接管，无法确认时阻止接管。使用项目现有的低功率、假负载验证流程，记录机型、固件、Android 设备和结果。
- 推进标准是每个 PR 的范围可审阅、可单独回滚，并能从代码直接指出谁禁止新 TX、谁报告本地清理完成、谁批准下一代接管。

## 代码入口

- `src/main/kotlin/org/aprsdroid/app/ic705/session/Ic705RxSession.kt`
- `src/main/kotlin/org/aprsdroid/app/ic705/session/Ic705PttStateMachine.kt`
- `src/main/kotlin/org/aprsdroid/app/ic705/session/Ic705RxSessionEngine.kt`
- `src/main/kotlin/org/aprsdroid/app/ic705/backend/Ic705WifiBackendController.kt`
- `src/main/kotlin/org/aprsdroid/app/ic705/backend/Ic705SessionGate.kt`
- `src/test/kotlin/org/aprsdroid/app/ic705/session/Ic705RxSessionTest.kt`
- `src/test/kotlin/org/aprsdroid/app/ic705/backend/Ic705WifiBackendControllerTest.kt`
- `src/androidTest/kotlin/org/aprsdroid/app/Ic705BackendHardwareSmokeTest.kt`
