# Voice V4 Android 宿主 HA：跨包接线 Task Packet（2026-12-02）

> 历史 r1 阶段记录；r2 当前状态与 SDK 本地锁见 [HA-R2-INTEGRATION.md](HA-R2-INTEGRATION.md)。

## 目标与现状

起点 `778462bd5727d74ce372d35e11aa2a9f800f7974`，新工作树 `.worktrees/Android/call-v4-host`，分支 `feat/call-v4-android-host`。冻结契约来自 `beamio-chat-sdk/spec/voice-v4/CONTRACT-V4.md` @ `7ba4d8f8913a1b3962e7fa879a9af63888e735aa`，副本 `app/src/test/resources/voice-v4/` 的 `SHA256SUMS` 哈希为 `a1d91ac34647cf9c8240858d316490e0b17f8a5417a0f7de934436607c1c1807`。本包只本地改动和测试；SDK 锁仍为 `0.2.33`，AAR SHA256 `281d28e453930cbd2badba4d61aa8b52515edc78f4f71a26131828cfdc5a19d8`。

当前已实现并以 JVM 向量运行：严格 V4 offer、accept 与四份 pay 的签名及闭集校验；`BeamioShell` 受信主帧的 `Prepare/Forget` → SDK 四入口适配；同 sid 重复拒绝、超时迟到清理；独立 24 字节大端 CVC2 编解码；绑定 EOA、call/session、方向、sid、`at` 和递增 seq 的挂断门禁。`at` 暂为过去 60 秒、未来 5 秒，集中在 `VoiceV4HangupGate`；这是待实测参数，不等同 25 秒失联兜底。CVC2 仅采用明文头偏移 4–7 的序号，未加第二序号。以上是宿主基础组件，**尚未接入实际 V4 端到端收发**。

## 最小证据与阻点

1. `BeamioNativeVoiceSignaling.kt` 的 `attachOutgoingDialer` 硬写 proto 3；`observeChatEvent` 仅把 proto 3 accept 送入 `dialerDidReceiveAcceptV3`；`sendAccept` 只调用 `sendAcceptV3`。`MainActivity.startSystemCall` 仅接受 `dialerProto=3`。当前 PWA 0.53.75 仍拨 proto 3。Android V4 不可据纯验证器宣称可通话。
2. `BeamioNativeVoiceChannel.kt` 的通道与媒体均取 `ActiveCall.v3`，`BeamioVoiceV3.Own` 持有 `tkHex`，`listenCommand` 自行用私钥签名；现有 `BeamioVoiceChannelV2.kt` 用 28 字节小端明文头及 `HMAC(wk, locator‖blob)`。冻结 V4 要求 SDK 私钥不出、四通道各自 sid、24 字节大端头及 `HMAC(wk, AES block)`。旧媒体路径不能改名复用。
3. 新的 `BeamioShell` 桥回包暂为 `ack.result={ok:true,channel}`；PWA 当前只登记动作名，实际 V4 调用与解包尚待五包联调。`TempSig/DecryptInner` 只在宿主原生路径调用，不经页面桥。
4. 冻结契约 §8 的 `at` 容差与 §126「blob 最前 4 字节」仍待协议负责人按同一实际制品收口。当前选择单一头内序号，不宣称解决跨端布局冲突。冻结副本只读，任何更新须接口席重出向量和 SHA。
5. Astra 只读复核指出 `Forget` 必须按本通已绑定 sid 清理；未形成 V4 会话前，不能在 Telecom 终态使用全局 `forgetAll`。适配器超时后须在旧 Prepare 结束及清理前锁住同 sid，媒体接收重放窗口须按最高序号推进，而非到达顺序淘汰。此两项已作为基础组件修正，仍待真实通话联验。

## 给 Astra 的决策问题与初判

请基于上述源码边界给出**最小可安全接线**的 Android 宿主结构：如何把当前 `ActiveCall.v3` 与 `BeamioNativeVoiceChannel` 的旧私钥/28 字节协议替换为 SDK 持钥的四通道 V4，如何在 callback 先经聊天、四份 pay 验毕后注册中继，如何在 Telecom 终态与账户切换中只清除本端 sid，且不产生遗留 RINGING。请指出 `BeamioShell` 回包应由 PWA 解析成何种精确形状，并列跨包联调顺序。初判：应以新 `VoiceV4Call` 会话模型和独立 `VoiceNativeChannelV4` 取代 V3 路径，避免把 `tkHex` 或旧 CVC2 语义混入新通道；PWA 发布和 SDK 重锁之前可完成本机组件测试，但不能声称通话联验或启用 `voiceCallV4`。所有 HTTP/SSE entry 逐帧随机且排除双方 mailbox；连接后控制不走聊天邮箱。经认证挂断立即结束，双向约 25 秒失联才兜底。不得更改冻结契约或其他包。

## 验收与下一步

本机候选 `testReleaseUnitTest -PchatSdkNativeKey=true` 与起点对照均 0 失败。后续须完成运行接线、旧线硬拒绝、四通道媒体/控制及 Telecom 状态机测试，再重跑全量单测、编译、WebSocket 受影响路径审计，并在 PWA 正式发布后按冻结清单做真机与跨端验收。当前 Task Packet 不作为 HA 完成或发布回执。
