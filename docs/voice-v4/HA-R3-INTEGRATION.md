# Android 宿主 Voice V4 r3 本地接线状态

## 同件输入

- 契约：`beamio-chat-sdk` `81afdb1b6f117f9e876129ad08151f1604f6821c`。按 §7 整体替换 `app/src/test/resources/voice-v4/`，`SHA256SUMS` SHA256 `760c1bb46d6206d0796bdd606365705cbf87e842c269b8803d2ba147f03b623c`。生成器 11 份向量、清单 17/17 通过。
- Android SDK A：`feat/call-v4-android-sdk` `9613e2cb4c814ee524dfeca2f3038263f5e28e7f`；`{CLAUDE_TEMP}/v4-samples/A/READY-r3` 已出现。样本清单 SHA256 `342a5b4fca48e192a6e6e8c111deb2e0e7693d77941ea5e49040e2453d142762`，9/9 项通过；`chat-debug.aar` SHA256 `13dfb0e631b36615dfaba308217e75a1739738f6bf7fa5ebc7f4388085cfb6d2`。宿主 QA 锁 `network.conet:chat:0.2.34-v4-ha-r3`，`chat_sdk_qa=true`，只作本地编译。
- PWA P：样本 `READY` 绑定同一 r3 契约，源码提交 `6babf53e51faa095415f3e50d24dc07cf7e6340d`；样本记录的是隔离 PWA controller／Worker 互通，未声明原生宿主交接通过。

本地复建 AAR 输入：

```sh
python3 scripts/prepare-voice-v4-local-sdk.py \
  --sample {CLAUDE_TEMP}/v4-samples/A \
  --output {CLAUDE_TEMP}/voice-v4-ha-r3-20261202/maven
```

脚本要求空的 `READY-r3` 标记、样本清单固定哈希、SDK 源提交、契约提交／清单、测试零失败，以及 AAR 固定哈希。回退至正式 `0.2.33` 时，从 `0242a55d8ef145c60f9d36e9d1edfd81b4467e82` 恢复 `app/chat-sdk.lock`，移除 `-PchatSdkLocalRepo`，重跑锁校验与单测；正式 AAR SHA256 `281d28e453930cbd2badba4d61aa8b52515edc78f4f71a26131828cfdc5a19d8`。

## 本轮代码与验证

- r3 对外解锁 phase 保持 `load|input`，宿主内部不对外发送 `awaiting_unlock`。Shown 或成功解锁 ACK 在当前阶段预算到期后不得重新放行；仍须按 §5 的等待项、同通恢复意图和 authorize 顺序接入 V4 主链。
- 移除主源码里的宿主自有 CVC2 解码与旧大窗口；AAR 的 `VoiceV4Cvc2Codec` 和 `VoiceV4Cvc2Header.SeenSequences` 直接经 4 方向、13 个变异 literal 和 64 位边界测试。运行主链接入时必须调用 SDK 解码，完成控制签名认证后才推进头接收窗。
- `startSystemCall` 的 V4 请求缺完整 offer、绑定不符或运行主链未就绪时，立即结束准备页并向 PWA 发送本通结束，不创建 Telecom 连接。入站仅标 `proto:3`、却缺 V3 公钥材料的报告在振铃前拒绝。
- 全量强制重跑 `:app:testReleaseUnitTest` **104 套／718 项、0 失败、0 错误、9 跳过**；`:app:compileReleaseKotlin` 通过。参数为 `-PchatSdkNativeKey=true`、本地 QA AAR、`--offline --rerun-tasks`。[原始日志](<{CLAUDE_TEMP}/voice-v4-ha-r3-20261202/gradle-full.log>) SHA256 `f39ce35da84be14bbd37ad35359613614aecf5e9e1bceb59b425cbc1c9909fa9`。没有构建安装包、装机或声明壳 QA 通过。

## 主链阻断与下一同件交接

PWA 提交 `6babf53e51faa095415f3e50d24dc07cf7e6340d` 的 `src/pages/chat/chat.tsx` 在 `dialerProto:4` 的 `startSystemCall` 里只传 `callId/sessionId/peerAddress` 等，没有完整签名 offer；`src/utils/voiceCallSession.ts` 的 `nativeIncomingSystemCallPayload` 则固定输出 `proto:3` 和 V3 `callerPgp/callerRoute`，无法向宿主传完整 V4 offer。宿主不能从加密后 POST 的 armor 推回已签名明文，也不能从展示字段或 `acceptShape` 代替 SDK 完整验证。缺口属于 PWA 包写入范围，HA 本单不得修改该仓库。

PWA 负责席须同件交接至少以下内容，HA 方可完成 V4 主链：主叫 `startSystemCall` 携已签名完整 offer；被叫入站报告携 `proto:4`、完整 offer 及稳定 `callId/sessionId/to/from`；接听、accept 与挂断的唯一 PWA 意图及完整已签名材料可由宿主关联；冷启动恢复同通接听意图的请求代际和 ACK 对应关系明确。双方还须共同验证首次 ready、四条 HTTP/SSE 通道、同 sid 重连、认证挂断即时终态、约 25 秒双条件失联及本端两个 sid 的定向 Forget。缺口未补前不得声明 `voiceCallV4` 能力、启动 V4 Telecom RINGING、进入壳 QA 或把本地单测写成跨端验收。

V3 历史分支仍在；V4 主链目前未切换。PWA 的发布与路由、现网 SI、冷启动、真实麦克风／摄像头和六方向跨端互测均未验。
