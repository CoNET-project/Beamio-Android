# Android 宿主 Voice V4 r2 本地接线状态

## 绑定输入

- 权威契约：`beamio-chat-sdk` `feat/voice-v4-contract` 提交 `f7bbfedd020e968efba7cbdb3d0bbbf3bf68e399`。`CONTRACT-V4.md` SHA256 `236e0ab913c98806b0b5e7fb1f4e7fc176ad0639e47970a4247de735b7fa71fe`，`SHA256SUMS` SHA256 `e881275d4bbdeb0ed330e91d698bdd0f29ffbeca9ea85af1440e2124974c5621`。宿主 `app/src/test/resources/voice-v4/` 已整体替换并验证 17/17 清单和 11 生成向量。
- Android SDK 包 A：`src/.worktrees/chat-sdk-android/call-v4-sdk` 提交 `df28e88c9a5da5a381f3f92c11a9009c414c9d29`，交接 `{CLAUDE_TEMP}/v4-samples/A/READY`。候选 `chat-debug.aar` SHA256 `b62b67d84650f907201253d4663dc5ed837efeaa3d37a65083f478dd3ffb4d1f`，样本 `SHA256SUMS` 全项通过。仅本地候选，未发布。
- PWA 包 P：`{CLAUDE_TEMP}/v4-samples/P/READY` 于 2026-12-03 00:34 UTC 出现，样本清单 8/8 通过；但它绑定 r3 契约清单 `760c1bb46d6206d0796bdd606365705cbf87e842c269b8803d2ba147f03b623c`，使用非本单获准的 `https://<entry>.conet.network/post`，且 `startSystemCall` 未传完整 offer。故该 READY 不适用于本单固定 r2/仅 `beamio.ca` 的 HA 主链。宿主 proto 4 入口只执行 SDK offer 验证并失败关闭，绝不建立 Telecom RINGING。旧 PWA ZIP 仍为 `0.53.75`，不用于 V4 QA。

## 本地 AAR 锁与复现

`app/chat-sdk.lock` 现为 QA 专用 `network.conet:chat:0.2.34-v4-ha-r2`，绑定上述 AAR 哈希和 SDK 源提交，`chat_sdk_qa=true` 阻止 Store 打包。Maven 目录只作为本机编译输入，不推送：

```sh
python3 scripts/prepare-voice-v4-local-sdk.py \
  --sample {CLAUDE_TEMP}/v4-samples/A \
  --output {CLAUDE_TEMP}/voice-v4-ha-r2-20261202/maven
./gradlew :app:testReleaseUnitTest :app:compileReleaseKotlin \
  -PchatSdkNativeKey=true \
  -PchatSdkLocalRepo={CLAUDE_TEMP}/voice-v4-ha-r2-20261202/maven \
  --offline
```

命令运行时仍需本机 Java、Android SDK、已登记的 PWA 冻结记录环境变量与测试用 `google-services.json`。本轮没有生成 APK、没有装机。回退至正式 `0.2.33` 时，从父提交 `0242a55d8ef145c60f9d36e9d1edfd81b4467e82` 恢复 `app/chat-sdk.lock`，移除 `-PchatSdkLocalRepo`，重新跑锁校验与单测。原正式 AAR SHA256 `281d28e453930cbd2badba4d61aa8b52515edc78f4f71a26131828cfdc5a19d8`。

## 已验证的宿主增量

- 删除宿主 offer/accept/pay/PGP auth 的第二套权威验证实现；`VoiceV4Admission` 直接调用 SDK `VoiceV4Wire.verifyOffer` 与 `verifyAccept`，完整 accept 必须带同通保留 offer。15 组两两标识碰撞均重签 offer、accept 与四份 auth 后验证拒绝。
- `VoiceV4HangupGate` 仅检查本通接收 sid 与媒体头范围，签名、账户、会话、时间窗和控制序号交给 SDK `VoiceV4EndFrameGate`；媒体头 seq 与控制签名 seq 独立。
- 本地 CVC2 组件按 r2 使用 `MAC=HMAC(wk,L‖B)[:16]`、`payloadLen`、零填充、256 字节 B 桶、`B≤8960`，拒绝保留序号 `0xffffffff`。受信页面桥成功结果为 `result:{channel}`／`result:{}`。
- 包 A 锁下全量 `testReleaseUnitTest` 为 **717 项、0 失败、9 跳过**，`compileReleaseKotlin` 通过。第一轮为 **738 项、0 失败、9 跳过**；移除旧权威验证器专属测试后项目数下降，新增 SDK 验证和 CVC2 回归均通过。

## 待完成与边界

`startSystemCall`、信令、四通道、Telecom 主链尚未切到 V4。认证挂断后的媒体/Telecom/页面即时终态、本通本端 sid 清理、约 25 秒双条件失联、HTTP/SSE 路由与重连、冷启动及跨端互测仍未验证。PWA 正式发布读回前不出双壳 QA 包。WebSocket 受影响运行路径和依赖审计仍须按契约门禁执行。

P READY 的三项交接缺口及 Astra 只读裁定见 [HA-R2-P-READY-GAP-TASK-PACKET.md](HA-R2-P-READY-GAP-TASK-PACKET.md)。A/P 样本各自校验通过，不能替代同一契约和获准域名下的跨包联调。

权威头向量 `scope` 遗留“未决”文字，Astra 只读裁定不阻断按 r2 正文实施；见 [HA-R2-GAP-TASK-PACKET.md](HA-R2-GAP-TASK-PACKET.md)。接口席须统一勘误并重算权威清单，宿主不私改副本。
