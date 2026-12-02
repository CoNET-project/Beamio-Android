# HA → Astra：r2 CVC2 头向量说明与冻结正文冲突（只读裁定）

## 目标与权威边界

Android 宿主包 HA 在 `src/.worktrees/Android/call-v4-host`，分支 `feat/call-v4-android-host`，起点 `0242a55d8ef145c60f9d36e9d1edfd81b4467e82`。本单只改 HA、不改契约、SDK、PWA、SI，不推送或发布。权威 r2 为 `src/beamio-chat-sdk` 提交 `f7bbfedd020e968efba7cbdb3d0bbbf3bf68e399`；`CONTRACT-V4.md` SHA256 `236e0ab913c98806b0b5e7fb1f4e7fc176ad0639e47970a4247de735b7fa71fe`，`SHA256SUMS` SHA256 `e881275d4bbdeb0ed330e91d698bdd0f29ffbeca9ea85af1440e2124974c5621`。HA 已整体同步只读副本、17 项清单与 `generate.mjs --check` 通过。

## 已证事实

1. r2 契约 §3、§8 明确媒体头固定 24 字节，唯一媒体 seq 为偏移 4 的 u32 BE；发送方从 0 递增、下一号将达到 `0xffffffff` 时结束，不发送该号；控制签名 seq 独立从 1 递增。B 为 256 倍数、≤8960，带 u32 payloadLen 与零填充；MAC 为 `HMAC(wk,L‖B)[:16]`。
2. 同一权威目录的 `vectors/lifecycle/cvc2-header.json` 仍将 `scope` 写成「§126 proposed extra leading 4 bytes is unresolved; this vector does not assert a second field」，并给 `seq=4294967295` 一行 `headerHex=02000000ffffffff…`，该行 `expect` 为「reject: sender must end before this seq」。该 JSON 在 r2 清单内且生成器检查通过。`vectors/lifecycle/cvc2-bytes.json` 则按 r2 完整字节布局生成。
3. HA 原 `VoiceCvc2V4` 是 r1 候选：24 字节头后直接载荷、MAC 仅 B、9000 总长、允许 header `0xffffffff`。本单已先补测试再按 r2 正文改为 payloadLen/零填充、MAC 绑定 L、B≤8960、发送最大 `0xfffffffe`；测试将该负例行作为应拒绝处理。定向组件测试 9/9 通过。

## 问题与初判

请只读取证判断：`cvc2-header.json` 的过时 `scope` 与保留的拒绝用例，是需要接口席重冻的规范缺口，还是可按 r2 正文加负例解释继续 HA 组件开发？是否有任何读法会要求第二个媒体 seq 或实际发送 `0xffffffff`？请给出不改权威文件时的跨包验收口径与最小回写建议。

HA 初判：正文 §3/§8 与新完整字节向量支配旧 `scope` 的描述；拒绝用例本身与正文一致，不能把 `headerHex` 当可发送正例。HA 应测试拒绝最大序号、只读报告文本过时，交接口席统一修订说明并重算权威清单；在此之前不能自行改契约，也不能因描述含「unresolved」额外加第二序号。此处不涉及现网 SI 升级或生产状态。

## Astra 只读裁定（2026-12-02）

不阻断 HA 组件开发与验收。`generate.mjs` 第 183 行生成了过时的 `scope`，第 188 行的 `0xffffffff` 则明确是拒绝用例。按 r2 §3/§8 与 `cvc2-bytes.json` 验收唯一头 seq、payloadLen、MAC 与长度；发送完 `0xfffffffe` 后不得发保留值或回绕，接收保留值不得推进窗口。接口席可只勘误 `scope`，保留正反例字节，重新生成清单并通知五包同步；HA 不私改权威副本。Astra 未重跑 HA 测试，通话结束、跨端互通仍待本席实测。
