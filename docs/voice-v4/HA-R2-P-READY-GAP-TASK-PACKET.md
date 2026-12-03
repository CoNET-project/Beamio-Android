# Voice V4 HA：P READY 与本单权威冲突（只读裁定请求）

## 目标和授权

本单只允许 Android 宿主工作树 `src/.worktrees/Android/call-v4-host` 写入；不改 P、SDK、SI 或生产。用户指定唯一权威为 `beamio-chat-sdk` `f7bbfedd020e968efba7cbdb3d0bbbf3bf68e399` 的 r2，`CONTRACT-V4.md` SHA256 `236e0ab913c98806b0b5e7fb1f4e7fc176ad0639e47970a4247de735b7fa71fe`、清单 SHA256 `e881275d4bbdeb0ed330e91d698bdd0f29ffbeca9ea85af1440e2124974c5621`；只用 `beamio.ca`；不擅自改契约。若 A/P READY 均适用则切 V4 主链，否则只交 r2 组件。约 90 分钟轮询上限为 2026-12-03 00:38 UTC。

## 当前证据

- A `READY` 已有，AAR SHA256 `b62b67d84650f907201253d4663dc5ed837efeaa3d37a65083f478dd3ffb4d1f`，SDK `df28e88c9a5da5a381f3f92c11a9009c414c9d29`，宿主 QA 锁本地测试 717/0/9，编译通过。
- P `READY` 于约 00:34 UTC 出现，样本清单 8/8 通过，P 提交 `6babf53e51faa095415f3e50d24dc07cf7e6340d`。但其标明的契约来源为新的 r3 `81afdb1b6f117f9e876129ad08151f1604f6821c`，清单 SHA256 `760c1bb46d6206d0796bdd606365705cbf87e842c269b8803d2ba147f03b623c`，与本单固定 r2 不一致。
- P `vendor/conet-chat-sdk/src/worker/voice-v4-session.ts:129,156` 使用 `postUrl(entry.domain)`；`vendor/conet-chat-sdk/src/nodes.ts:15` 构造 `https://<domain>.conet.network/post`。P 自述同一事实。本单限定只用 `beamio.ca`，无可核验的入口身份到 beamio.ca 路由映射。
- P `src/pages/chat/chat.tsx:3408-3420` 的 `startSystemCall` 只携带 callId、sessionId 等，没有完整 offer；当前 HA `MainActivity.kt:1346` 要求完整 offer 经 SDK 验证后才可进入 proto4，故 P 交接无法直接驱动宿主。

## 初判与请裁定的问题

初判：P 的 READY 证明其 r3 隔离样本有效，但不是本单 r2/beamio.ca 主链接入的适用交接。宿主应保留 r2 组件提交和安全关闭的 proto4 入口；不切 Telecom/四通道、不放松 offer 验证、不替 P 猜测域名或自行升级权威。请只读判断此初判是否正确，并列出最小跨包决策/交接条件。无需修改文件、授权或生产。

## Astra 只读裁定

初判成立。三项独立交接条件：P 提供绑定同一 r2 提交、清单和实际制品的适配回执，或项目方先变更本单基线并让各包同版复验；接口席提供可核验的节点身份到获准 `beamio.ca` 入口映射，P 对首次连接、重试和迁移做实际制品验证；P 向宿主传递已签名完整 offer，双方用同件测试合法输入建通及缺失、错配输入在 Telecom/媒体启动前终止。此前 HA 只交 r2 组件，不开放 V4 主链。
