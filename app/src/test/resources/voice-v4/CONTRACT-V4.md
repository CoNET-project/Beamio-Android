# Beamio voice V4 冻结契约（五包共同基线）

修订：r16（2026-12-10）：互解判据按字长分层。r15（2026-12-10）：按复核修复新发现 N1–N4——删除旧 `negotiateCodecs()`；`negotiateCodecsExtended` 只认锁定 `audioCodecs[]`／`videoCodecs[]`＋整型 `video:2|3`（忽略 legacy `audio`／`videoVersion`，不读数组 `video` 作编码清单）；`validateMediaControl` 登记单点错误码 `forbidden_video_version_key`／`forbidden_audio_key`／`forbidden_video_array`／`forbidden_codec_frame_ms`／`forbidden_codec_bitrate_max`／`bad_fmtp`／`bad_audio_codecs_item`／`bad_video_codecs_item`／`call_id_not_32_hex`；BOPU 向量拆分 `opusProduction:{valid,invalid}`，容器层与生产层均标 `layer`；Opus 超限 **整包丢弃且 `countIncrement=1`**（不论包内超限帧数）；合并 `opus-pktlen-200` 重复边界用例。r14（2026-12-10）：按独立复核修复阻断 1–4 与建议 1–4——锁定 `voice_media_caps_v1` 线格式（顶层整型 `video: 2|3`＋数组 `audioCodecs[]`／`videoCodecs[]`＋顶层可选 Opus／视频上限字段；去掉 `videoVersion` 与 audio 对象内 frameMs／bitrateMaxBps）；`validateMediaControl` 实写 caps 校验并先检 `callId` 32hex；媒体控制负例补 `context`／顶层默认 `peerFrom`／`now`／`active`；BV01 超限负例改为 `buildBv01` 干净单点；§3A.1 分层 BOPU 容器（`pktLen` 1–1275、整包 ≤1500）与 Opus 生产准入（每包 ≤200，超限丢弃并计数）；`reassembleBv01` `headerKey` 含 `captureMs`、完成帧移出 order；`firstKeyframeRequired` 由参考函数计算；4 片关键帧首片 Annex B 前缀；`knownCmakeGap` 准确措辞并补 library 元数据。r13（2026-12-10）：§3A.1 测试信号生成规则；`opus-params.json` `buildArithmetic`；§3A.7；`opus-boundary.json`。r12（2026-12-10）：按独立复核修复阻断 1–8 与建议 1–3。r11（2026-12-10）：Opus CBR／`max_data_bytes=200`／`opus-boundary.json`。r10（2026-12-10）：撤回 D1／D2／D4／D5／D6。**r8（历史缺口补记）**：r7→r9 之间曾规划单独修订头，但未落盘独立 r8 文本；媒体编码正文以 r9 起算，r12 起正式登记该缺口。r9：新增 §3A（BOPU／BV01／`kind=2`；Peter 题 A「四项一起批准」、题 B「三端都用 libopus」，另加 c9）。r7：B6 中继告知／§5A（P1′／R3／P13／F7）。r6：中继告知；r5 其余条文不变。

状态：**r5 原生桥接补录（宿主签完整 offer、内层解密回交、双桥分派和冷启动接听恢复）；本机 SI 原函数隔离互通已验，尚未代表五包实现、现网同件互验或发布通过**。本文件为 PWA、iOS SDK、Android SDK、iOS 壳、Android 壳的同一份契约。规范来源为 `PROTOCOL-incoming-call-unlock-overlay-proposal-addendum-29-draft-v214-2026-11-21.md`（以下以 `§` 指其累计条款）、`conet-chat-voice-protocol.mdc`（下称「语音规则」）、`beamio-conet-chat-protocol.mdc`（下称「聊天规则」），以及项目方 `DECISION-owner-v4-hangup-immediate-end-2026-12-02.md`（下称「挂断裁定」）。后条替代前条；本文件明确列出已知替代关系。所有线格式的类型校验在签名校验之前执行，任何验证失败均不产生振铃、接通、状态变更或可区分的上行回执。〔§40、§52、§61、§108.7、§137、§142、§148、§157〕

## 1. 线格式与闭集

`offer` 顶层必需键且仅可有：`{type:"voice_call_offer_v1",proto:4,callId,sessionId,from,to,codec,createdAt,expiresAt,timestamp,cv,cV,sig}`。`accept` 顶层必需键且仅可有：`{type:"voice_call_accept_v1",proto:4,callId,sessionId,from,to,createdAt,expiresAt,ev,eV,sig}`（r7：不带任何 pay，见下）。`timestamp === createdAt` 仅适用于 offer。`accept` 无 `codec`、`timestamp`。`callId`、顶层 `sessionId`、每个 `channel.sid` 均是各自独立的 32 位小写 hex；`callId` 是来电标识，顶层 `sessionId` 绑定本通，四个 `channel.sid` 是四个中继定位符，不能以同一个顶层 `sessionId` 填四次。`from`、`to`、`temp`、`auth.from` 为 `0x` 加 40 位小写 hex。`createdAt`、`expiresAt`、`timestamp`、`auth.validUntil` 是 JSON 安全整数毫秒，不接受字符串、浮点、负数或布尔值。〔§83.1、§85.1–85.3、§105.2、§108.2–108.6、§140–144、§157.1、§173〕

（r7）offer 的 `cv`、`cV` 与 accept 的 `ev`、`eV` 四个通道对象，闭集相同，各自必填 `relayArmor`：`{sid,key,wk,temp,tempPgpFpr,tempPgpArmor?,auth,relayArmor}`（r6 的 `relay` 标签键取消，带它即闭集不合格）；`auth` 的键闭集恰为 `{from,validUntil,sig}`。`tempPgpArmor` 出现时，`tempPgpFpr` 为从该 OpenPGP v4 公钥计算出的 40 位小写 hex 指纹；无用户侧临时 PGP 时 `tempPgpFpr:""` 且省略 armor。`key`、`wk` 的生成方各取 32 个随机原始字节，编码为 RFC 4648 标准 base64，带 `=` 补齐；核验方拒绝 hex、URL 安全变体、无补齐、非 canonical 编码，但不额外假定解码长度。`sig` 为 `0x` 开头的 EIP-191 hex 签名。私钥、`tk`、`callerPgp`、`callerRoute`、`callerTag`、`callerSignature` 和任意未知键一律拒绝。〔§94、§96.1、§107.4、§108.2、§128–130、§140–144〕

**pay 不进信令（r7，P1′）**：offer 与 accept 都不带任何 pay，也不带 `payer`；accept 的键闭集里没有 `cv_pay`、`cV_pay`、`ev_pay`、`eV_pay`，带其中任何一个即闭集不合格。pay 只出现在各方本人的 `voice_listen` 命令内，由收听方本人在本地签署：`cv/cV` 由主叫、`ev/eV` 由被叫；闭集 `{role,temp,notAfter,maxBytes,maxSeconds,sig,payer}`，`role` 为该通道的 `cv/cV/ev/eV`，`temp` 为该通道的 `temp`，`payer` 为收听方本人账户 EOA，取值与签名文本见 §2 第 4 条与 §3。`notAfter` 是 Unix **秒**，其余时间字段是毫秒；`maxBytes`、`maxSeconds` 为非负 JSON 安全整数。节点只核 payer 的签名与有效期，不比对 payer 是哪一方，节点不改。〔B6 页 §2 末「P1′ 新结构」；Peter 2026-12-10 P1′ 作答〕

**中继告知字段（r7）**：offer 的 `cv`、`cV` 与 accept 的 `ev`、`eV` 四个通道对象各自必填 `relayArmor`，即发出方本人该通道接收中继的 OpenPGP 公钥（armor 原文，不传 IP、不传节点标识）；通道摘要行末加 ` relayArmorSha256:<hex>`（见 §2）。`voice_channel_ready_v3` 正文必填 `voiceRelay`、`videoRelay`，表示发送方本人音频、视频接收通道的中继，值为由已告知 `relayArmor` 推导出的加密子钥 keyID（大写 hex，即基础设施节点表的 `domain`），须匹配 `^[A-Z0-9](?:[A-Z0-9-]{0,61}[A-Z0-9])?$`；收方核对它与对方已告知公钥推导出的 keyID 一致，不一致按告知无效处理。`relayArmor` 的格式校验（三端同一规则）：能解析为 OpenPGP **公钥**、只有一个主钥、不含 `PRIVATE KEY` 块、有加密子钥、不超过 8192 字节，且不等于通话双方任一方的信箱节点公钥。上述字段只许出现在本段所列位置；聊天外层、mailbox 命令、`voice_listen`、推送、`/post` 明文一律不带。签名覆盖与闭集见 §2；收方解析与失败处理见 协议页《Beamio Chat Voice V4 B6 中继告知》§3。〔B6 页 §1 R3-P1 注〕

**中继公钥检查与失败处理分界（r7，R3-P2、A1-1、A1-2、B6 §3）**：对方告知的中继公钥须是**链上登记的 CoNET 基础设施节点的 PGP 公钥**才可写入 handle；判据以本地缓存的基础设施节点表为准（CoNET L1 224422，GuardianNodesInfoV6 `getAllNodes`，每行 `domain` 等于该节点加密子钥 keyID；表的来源、可信条件与刷新见 B6 §3 实施细则①–⑥），未命中先按需刷新一次，最多等 8 秒后重判。SDK 验证来电（offer）与接听（accept）的返回结果新增一个「中继公钥检查失败」失败值（A1-2），向量里以占位 `<relay_key_check_failed>` 书写，名称由 SDK 实施单提议、总 PM 审后登记。两类失败处理的严格分界如下：
- **被叫侧次序（A1-1，B6 §3）**：验签 → 忙判定 → 钥匙判定（不符照旧静默）→ 中继公钥检查 → 失败即 `declined`。忙判定为真时按现行回 `busy`，不回 `declined`；钥匙判定不符时照旧静默，不回 `declined`。
- **走 A1-1（被叫）／F7（主叫）并返回 A1-2 失败值 `<relay_key_check_failed>`**：外层与内层闭集完整且验签通过（已验签 offer 或已验签 accept），但 `cv/cV` 或 `ev/eV` 中任一 `relayArmor` 属于**格式不合格**（非 OpenPGP 公钥、含私钥块、多把主钥、无加密子钥、超 8192 字节——不可能是链上基础设施节点公钥；或等于通话双方任一方的信箱节点公钥——禁作本通中继）或**未通过基础设施节点表公钥检查**（按需刷新 ≤ 8 秒后仍不在表内）。被叫侧（收到 offer 响铃前）不响铃，以既有 `voice_call_reject_v1` reason `"declined"` 自动拒接（A1-1，按 `callId` 去重只发一次、不推送，本机写已有状态记录，不新增 reason）；主叫侧（收到 accept 后）走 F7（本端 `connection_lost`、如已建立则 unlisten 己方通道，并向对方主信箱尽力发一条明文九键 `voice_end_v1`（proto 4，NoPush），不发首条 ready）。
- **静默丢弃（B6 §3，不响铃、不回 `declined`、不走 F7、不返回 `<relay_key_check_failed>`）**：offer 或 accept 存在**缺字段**（如缺少 `relayArmor`）、**多键**（闭集不合格，含未知键、多余字段、旧版 `relay` 标签键或已废 `*_pay`）或**验签不过**（外层签名、通道 `auth.sig`、offer `sig` 或 accept `sig` 失败）。〔B6 页 §3〕

**节点表 encodedKey 解码（D564；B6 §3 规则 15；三端逐字相同）**：GuardianNodesInfoV6 `getAllNodes` 每行的 `PGP`（encodedKey）按下述规则解码为 OpenPGP armor 文本，再过行级公钥格式与 keyID＝domain 校验。①去掉全部空白字符（空格、制表、回车、换行）；②若长度模 4 余 1，丢掉最后 1 个字符；③按 RFC 4648 标准字母表严格解码（允许尾部 `=` 补齐；非 canonical 编码拒收）；④其余任何非法情况（含中间夹非法字符、URL-safe `-`/`_`、长度模 4 余 1 以外的长度错）一律拒收这一行；⑤拒收只丢这一行，不作废整张表；⑥解码所得公钥照样须过 5 项格式细则（OpenPGP 公钥、单主钥、有加密子钥、无私钥块、armor ≤ 8192 字节），且加密子钥 keyID 等于 domain。共用向量见 `vectors/wire/infra-node-table.json` 的 `encodedKeyDecode`（正例：链上 domain `BB64E2DB230F4EA3` 原样；负例：中间插入非法字符；两行表只保留合法行；空白接受；URL-safe 拒收）。〔B6 页 §3 实施细则下「节点表 encodedKey 解码规则」〕

连接前控制类型仅 `voice_call_ringing_v1`、`voice_call_reject_v1`、`voice_call_timeout_v1`、`voice_end_v1`，顶层共用必需键 `{type,proto:4,callId,sessionId,from,to,createdAt,expiresAt,timestamp}`；reject 另需 `reason:"declined"|"busy"`，timeout 另需 `reason:"timeout"`。无 `proto`、`proto:3`、未知字段或类型错误均静默拒绝。`voice_end_v1` 的这个聊天信令形态用于接通前取消（通话协议 §5A），**连接后正常挂断仍只认第 5 节的认证通道控制帧**。**F7 例外（B6 §6，Peter 2026-12-09 裁定，通话协议 §5A F7 注）**：接通后，本通对方因本端中继 handle 失去而发来的九键 `voice_end_v1`（`type`、`proto:4`、`callId`、`sessionId`、`from`、`to`、`createdAt`、`expiresAt`、`timestamp`，与接通前取消同一格式，不带 `reason` 等其他键）也受理并结束通话，但须同时满足四个条件：外层签名恢复出的发送人是本通对方；`callId`、`sessionId` 与本通一致；`to` 是本机；在时间窗内（`createdAt ≤ now+300s` 且 `now ≤ expiresAt`，F7 帧自身 `expiresAt = createdAt + 15 分钟`，接通态保留项不随 offer 的 `expiresAt` 失效，见通话协议 §5A F7 实施说明）；任一条不满足照旧静默丢弃。`ringing`、`reject`、`timeout` 在 active 之后仍拒绝。〔§143.5–143.8、§144.1、§148.3、§157.1；§145 的可选 proto 已作废〕

单条聊天语音控制信令序列化后 UTF-8 字节数不得超过 16,384。邮箱守卫只允许六个登记的线上 `type`，按 `(type,proto)` 的最终闭集判断；`voice_message_v1` 是聊天语音留言，按其 manifest 规则精确放行，不作为通话帧。`voice_offer_store`、`voice_offer_fetch`、`voice_uplink`、`voice_frame_v1/v2`、`voice_listen`、`voice_channel_ready_v3`、`voice_media_caps_v1`、`voice_video_enable_v1`、`voice_video_disable_v1`、`voice_video_pli_v1` 均不得进入签名聊天邮箱。SDK 的通用 `mailboxCommand`/`ownMailboxCommand` 对 `voice*` 命令零放行，非法请求返回 `not_supported`，不投递且不降级。〔§106、§122、§124、§131、§137、§144、§157.3–157.5、§162、§169、§171；D575 阻断-3〕

## 2. 逐字节 canonical 与签名

全部 canonical 为 **UTF-8、LF `\n` 连接、无 CR、无 BOM、无末尾 LF**，数值为十进制整数，不得用本地化数字或科学计数。签名是对 canonical UTF-8 字节执行 Ethereum EIP-191 `personal_sign`（`\x19Ethereum Signed Message:\n<byteLength>` 前缀由签名算法添加）；恢复地址小写后与指定账户逐字符比对。摘要为 SHA-256 小写 hex，**只在 canonical 出现，不作为线字段**。〔§33.1、§79.3、§94.2、§96.1、§108.1–108.7、§140〕

1. **通道账户授权 `voice_pgp_auth_v1`**：逐行 `CoNET voice_pgp_auth_v1`、`callId:<id>`、`sessionId:<id>`、`channel:<role>`、`temp:<addr>`、`tempPgpFpr:<fingerprint or empty>`、`from:<owner EOA>`、`validUntil:<ms>`。签名者为该通道使用方账户：`cv/cV` 主叫，`ev/eV` 被叫。`auth` 内不重复指纹。`now ≤ validUntil ≤ offer.expiresAt`。旧 `voice_call_auth_v1` 已由 §96.1 取代。〔§85.1、§94.2、§96.1、§108.2、§128–129〕
2. **通道摘要**：每条一行 `role:<role> sid:<sid> key:<key> wk:<wk> temp:<temp> tempPgpFpr:<fpr> armorSha256:<hex-or-empty>`；armor 摘要取其**原样 UTF-8**（含 armor 原有换行）的 SHA-256。offer 行顺序 `[cv,cV]`，accept `[ev,eV]`，两行 LF 连接再 SHA-256。（r7）：四个通道行（`cv`、`cV`、`ev`、`eV`）一致，行末均加 ` relayArmorSha256:<hex>`（一个空格；取 `relayArmor` 原样 UTF-8 文本的 SHA-256，小写 hex）；r6 的 ` relay:<标识>` 后缀取消。〔§108.3；B6 页 §2 末「P1′ 新结构」〕
3. **offer**：逐行为 `CoNET voice_call_offer_v4`、`callId:`、`sessionId:`、`from:`、`to:`、`createdAt:`、`expiresAt:`、`timestamp:`、`codec:`、`chansDigest:`，冒号后即字段值，顺序固定。签名者主叫 `from`，签名写 `offer.sig`。被叫核验 `to` 为本账户、`timestamp===createdAt`、重算摘要、两个 auth、两个 armor 指纹及有效期。〔§108.4、§108.7〕
4. **pay（r7，只在 `voice_listen` 内）**：逐行为 `conet.voice.sse.pay.v3`、`temp=<addr>`、`notAfter=<Unix秒>`、`maxBytes=<decimal>`、`maxSeconds=<decimal>`；签名者为收听方本人账户（`cv/cV` 主叫，`ev/eV` 被叫），`temp` 为该通道临时钱包。此语法依据中继 `voiceForward` 实现和 §95 的毫秒修订样本；§84.5 的付款方旧描述已由 §85.2、§88 改写。r7 删除 r6 的「四行 pay 摘要文本」与 accept 的 `payDigest`：pay 不进 offer、accept 或其摘要。〔§85.2、§88、§93.2、§95.1；B6 页 §2 末「P1′ 新结构」〕
5. **accept**：逐行为 `CoNET voice_call_accept_v4`、`callId:`、`sessionId:`、`from:`、`to:`、`offerSigSha256:`、`chansDigest:`、`createdAt:`、`expiresAt:`（r7 共九行，整行删除 r6 的 `payDigest:`，首行仍为 `_v4`）。`offerSigSha256` 对原 offer.sig 的**小写 `0x...` 文本 UTF-8**取 SHA-256；accept 的 `expiresAt` 与 offer 相等。签名者被叫账户。主叫必须持有并重验同通 offer，再核对 accept 账户、摘要、两个 auth，以及两份 `relayArmor` 的格式校验与中继公钥检查；accept 不带 pay，也不再核对 pay。〔§108.5–108.7；B6 页 §2 末「P1′ 新结构」〕
6. **连接后状态控制帧**：逐行为 `CoNET voice_frame_v2`、`type:<type>`、`callId:<id>`、`sessionId:<id>`、`from:<peer EOA>`、`at:<ms>`、`seq:<integer>`。（r6）：`voice_channel_ready_v3` 另在 `seq:` 行后加 `voiceRelay:<keyID>`、`videoRelay:<keyID>` 两行，`voice_end_v1` 不变。`seq` 在该通道同一方向从 1 起严格递增；`sig` 由账户 EOA 对此文本签，须恢复为当前会话绑定对端。**仅成功验签并核对 call/session/方向、新鲜度后才推进已接受 seq**。`voice_frame_v1` 已由 §79.3 取代。〔§75、§78–79〕

## 3. 路由、隐私与媒体

首个 offer 由主叫经聊天 `send`，外层仅加密给被叫长期聊天 PGP，按被叫长期 key ID 路由；推送仅唤醒，不携内容或主叫身份。callback/accept、ringing、reject、连接前 timeout/end 仍经聊天路由，外层按收件人长期 key ID 加密作投递寻址，**受保护内层**加密给该通已验签的对端临时 PGP。没有已认证对端临时公钥就不发送受保护内层，不能退回长期 PGP 内层；按通话协议 §5A 接通前／建通中取消及 F7 丢柄发出的明文九键 `voice_end_v1` 例外（外层以对端长期用户 PGP 加密且设 `NoPush`，不加临时 PGP 内层）。每条聊天信令的 envelope 仍需账户 EOA EIP-191 签名；该 envelope 连同签名整体加密给收件人 user PGP，节点可见的外层不带签名。接收方在解密与验证前不展示主叫身份。〔§61–63、§75、§94、§96.2、§103.1–103.3、§105.1、§107.1–107.2；聊天规则「投递隐私核对表」〕

**本契约的跨包实现决议**：内层 OpenPGP 消息带接收方 key ID，接收方仅在解开长期投递外层后，在该通已认证且由自己持有的两条临时公钥中按 recipient key ID 精确选出一条 `sid` 调用 `DecryptInner`；零个或多个匹配均失败关闭。发送方选择目标账户对应的已认证临时公钥时，优先语音通道（主叫 `cv`、被叫 `ev`），其缺失/失效时不得自动改长期密钥；如需改选视频通道，须在受保护内层与同通绑定下另发，不在节点可见外层增加 key ID。本段补足 §98.2、§107.2 未说明 `cv/cV` 具体选择的空白。〔§94.1、§98.2–98.3、§107.2、§119、§132；本契约实现决议〕

被叫先在本方 `voice_listen`（pay 由被叫本人签）建 `ev/eV` 两通道再发 callback；callback **先经聊天路由**到主叫，主叫核验后建 `cv/cV`。四通道 `cv/cV/ev/eV` 独立于聊天邮箱；每个 `channel.sid` 各自向中继 `voice_listen`，中继按该 sid 的会话表转发。ready、视频开关、连接后控制和音视频只在临时通道上走 CVC2，经随机 entry 的 HTTP `/post {data}` 与 SSE，不进入聊天历史、离线邮箱或推送。外层 CVC2 chunk 仅暴露通道定位与密文，不能带 `from`、钱包签名、`callId`、媒体类型、序号或时间戳；**媒体帧 entry 选法按 §3A.6 A-1**（开局／探测／低延迟分带；**不是**无约束「每帧任意随机」），排除双方 mailbox 和目标中继本身。禁止 WebSocket，包括失败、重试、重连路径。〔§103.2–103.5、§105.2、§106、§107、§109–111、§115、§131；语音规则 §0、§2–3；聊天规则「严禁」；项目节点安全守则；D575 阻断-8〕

CVC2 二进制 literal 为 `CVC2[4] | L[16] | MAC[16] | B`，`L=hexDecode(channel.sid)`，`MAC=HMAC-SHA256(wk,L‖B)[:16]`，`B=nonce[12] | ciphertext | tag[16]`。AES-256-GCM 的 AAD 为 `CVC2‖L`；同一 `channel.key` 下 nonce 不得重复。接收方先核 literal 长度、L、MAC，再解密和校验明文；所有失败静默丢弃。SI 只核 L/MAC 并原样转发 B。**替代 r1「HMAC 仅覆盖 B」**，依据原 SI `chunkMac`。

明文为 `header[24] | payloadLen:u32 BE | payload | zeroPad`。固定头偏移：`0 ver=2; 1 kind; 2 role; 3 flags; 4 seq:u32 BE; 8 captureMs:u64 BE; 16 frameId:u32 BE; 20 fragIdx:u16 BE; 22 fragCnt:u16 BE`。kind 为 0 音频、1 视频、2 控制；role 为 0 主叫发送、1 被叫发送；首版 `flags=0,fragIdx=0,fragCnt=1`，未知值拒绝。payloadLen 只计有效 payload，解码后须满足 `28+payloadLen≤plaintext.length`，后续字节全为零，按长度取数据，不剥尾零。填充后 **B** 必须是 256 的倍数；最短 B 为 256，`B≤8960`，故 `payloadLen≤8904`，完整 literal `≤8996`。每通道 ≤100 块/秒、≤600000 B 字节/秒，不含 PGP/HTTP 开销。**替代 r1 无 payloadLen、9000 blob 上限及 §126「blob 最前 4 字节序号」**；只有头偏移 4 的一个媒体序号，不增加明文第二序号，依据 SI `handleVoiceChunk`。

媒体/ready/控制均按**接收通道**的发送方向维护独立 `seq`，从 0 逐块 +1；首次 0。接收方按该通道方向最高已接受头序号 `H` 维护 **64 个序号位置**的固定窗：未见过且 `H−63 ≤ seq ≤ H` 的旧号可接受；`seq > H` 可接受并推进 `H`、淘汰低于新 `H−63` 的记录；重复号及 `seq < H−63` 均丢弃，不重传。首个已认证帧建立 `H`；任何认证、头或控制正文校验失败均不推进窗口。不得用 32 位环形差值比较；`0xffffffff` 一律拒绝，旧 `0` 在接近上限时仍是窗外旧号。发送下一号将达到 `0xffffffff` 时结束本通，不发送该号、不回绕。控制正文 EIP-191 签名 `seq` 另按通道方向从 1 严格递增，不与头序号混用。64 位置窗口在每通道上限 100 块/秒时可容纳最高号之后最多 63 块、约 0.63 秒的满速乱序；PWA 临时 1024 位置窗口会保留约 10.23 秒的旧号接收面，扩大重放容忍且与 I 包 64 位实现不互通。**r3 固定宽度与含边界规则；替代 r1「达到 2^32−1 后」及未区分两套序号的歧义**，依据语音规则 §2.3、§79.3。

主叫监听 `cv/cV`、发往 `ev/eV`；被叫监听 `ev/eV`、发往 `cv/cV`。音频只在 `cv/ev`、视频只在 `cV/eV`；ready 和必要控制可发往对端接收通道。挂断至少发往对端音频接收通道，可冗余发往对端视频接收通道，每通道各用自身头序号和控制签名序号；不能向自有监听通道发送以冒充通知对端。**替代 r1「自有通道逐条发送」**，依据 SI 按 L 定向转发。

`kind=2` 的首条 ready 正文为 UTF-8 JSON 闭集 `{type:"voice_channel_ready_v3",callId,sessionId,from,at,seq,voiceRelay,videoRelay,sig}`（r6）；连接后挂断闭集为 `{type:"voice_end_v1",callId,sessionId,from,at,seq,sig}`，不含中继字段。两个闭集分列，见 协议页《Beamio Chat Voice V4 B6 中继告知》§2。其中 `seq` 是 §2.6 独立控制签名序号、首条为 1，按 `CoNET voice_frame_v2` canonical 签名；`at` 按 §8 新鲜度窗口。接收方先核 CVC2 L/MAC/GCM、头 role/kind/序号，再核正文闭集、签名账户、call/session、方向及控制序号，任何失败不推进两套序号。正文签名绑定 call/session/from/at/seq，实际通道 L 与方向另由 MAC 和已验证会话材料绑定。ready 正文签名另绑定 voiceRelay、videoRelay。**补足 r1 ready 仅写名称、无可执行正文形态的空白**，依据 §79.3 与 SI 不透明转发边界。

中继监听适配沿用 SI 现行 `voice_listen v:3`：`{v:3,sessionId:channel.sid,wk:channel.wk,temp:channel.temp,timestamp:Unix秒,tempSig,pay}`。对选定中继的 route key ID，临时钱包经 SDK `TempSig` 签 `conet.voice.sse.listen.v3|sid|wk|RELAY_KEY_ID_UPPER|timestamp`；`pay` 由收听方本人在本地签（r7：`payer`＝本人 EOA；`notAfter＝floor(offer.expiresAt/1000)`；`maxBytes＝0`；`maxSeconds＝0`），只出现在本方 `voice_listen` 内，不从 accept 取。收到 SI `voice_ready` 的 `listen:3,v:2,sessionId` 并核对本通 sid 后才认本地监听已建立；SSE `{t:"c",d:base64(B)}` 的 d 只解为 B，再使用已绑定 sid/L 解密。**替代 r1 默认 V4 listen 与未说明 payer 的适配空白**，依据原 SI `verifyVoiceListenV3`、`handleVoiceChunk`。

**长通话重签（P13，r7）**：通话超过 pay 有效期（约 15 分钟）后 F1 重新 `voice_listen` 时，收听方在本地当场重签一份新 pay（payer 本人 EOA），`notAfter ＝ floor(重连时刻/1000) ＋ 172500` 秒（即节点 48 小时上限 172800 秒减 300 秒时钟偏差余量；三端取同一常量、只写一处；首次 `voice_listen` 仍取 `floor(offer.expiresAt/1000)` 不变），不改节点：节点只核 `notAfter` 落在 `(now, now + 48 小时]`（即 `+172800` 秒接受、`+172801` 秒拒为 `voice_pay_expired`），同一 temp、同一 sessionId 再次 listen 放行；旧会话尚未清扫时的 `session_conflict` 按现行 F1 退避重试，不属 pay 问题。〔协议页《Beamio Chat Voice V4 B6 中继告知》§6 P13 注「重签取值」（Peter 2026-12-10 选「48 小时（节点上限）」，常量 172500 秒）〕

**首条 ready 与重连**：双方各自先选一个非双方 mailbox 的合格中继，完成本端两条 v:3 listen；接收中继经 accept 与 ready 告知（r6；r7 起 accept 放 `relayArmor` 公钥，ready 放推导出的 keyID）。accept 走既有受保护聊天 callback 后，双方已持有四条已验证 sid/wk（pay 不交换，各方只在本方 `voice_listen` 自签）；首条 CVC2 ready 的目的地为对方 accept 或 ready 告知的中继，建通时序、投递、退避与失败结束状态按 协议页《Beamio Chat Voice V4 B6 中继告知》§3–§7 执行（r6）。r5 逐台盲试条款已由该页 §13 替代，不再适用。**通话中不换中继（F7，B6 §6）**：本方监听中继与对方告知的中继，都以 handle 存内存直到通话结束；重连只用该 handle、只换 entry（对旧中继同一 sid 先 `voice_unlisten` 再 `voice_listen`，F1），不查节点表、不逐台盲试、不换中继。handle 失去（同一 handle 连续 3 个 entry 收不到 `voice_ready`，或内存缺失）时，本端以 `connection_lost` 收场，并向对方主信箱尽力发一次上述九键 `voice_end_v1`。

## 3A. 媒体编码（0.53.84）

CVC2 外层（L／HMAC／AES-GCM／24 字节明文头／`kind`／`seq`／分片元数据）与 SI／mailbox 不透明转发边界**不变**。本节只规范 **CVC2 解密后的内层媒体净荷**：`kind=0` 音频、`kind=1` 视频、`kind=2` 媒体控制。节点仍只见密文，不得解析内层。〔Peter 题 A「四项一起批准」、题 B「三端都用 libopus」；c9 实施细则，2026-12-10〕

**端序（建议-3）**：外层 CVC2 24 字节明文头字段为**大端（BE）**；内层 BOPU／BV01 头字段为**小端（LE）**。三端实现不得混用。

**收端媒体 vs 控制判定（D4／阻断-2）**：解密后内层若实现 `isLikelyVoiceMediaPlain`（或等价启发式），**必须**把魔数 ASCII `BOPU`、`BV01`、**`BPCM`、`BJP2`** 判为媒体净荷，**不得**仅因首字节为 `0x7b`（`{`）就当 JSON 控制。向量：载荷含 `0x7b` 的合法 BOPU／BV01、以及 10 字节静音 `BPCM`／`BJP2` 仍须判为媒体。

### 3A.1 音频内层 BOPU（`kind=0`）

| 偏移 | 字段 | 值／语义 |
|---|---|---|
| 0–3 | magic | ASCII `BOPU` |
| 4 | version | `1` |
| 5 | flags | bit0＝FEC 帧；bit1–7＝0（保留位须为 0） |
| 6 | frameMs | `20`／`40`／`60`；默认生产路径 **`60`** |
| 7 | frameCount | `1`–`3`；且 `frameMs × frameCount ≤ 60` |
| 8–11 | sampleRate | `48000`（u32 LE） |
| 12… | frames[] | 每帧：`pktLen` u16 LE（**容器层** 1–1275）＋ packet 字节 |

**分层上限（r15）**：

| 层 | 规则 | 失败行为 |
|---|---|---|
| **BOPU 容器帧格式**（向量 `layer: container`） | 每帧 `pktLen` ∈ **1…1275**；整包（含 12B 头）≤ **1500** 字节；magic／version／保留位／frameMs／frameCount／乘积／载荷截断等格式非法 | **整包丢弃**，不推进该方向 `kind=0` 的 `seq` |
| **0.53.84 Opus 生产准入**（向量 `opusProduction`，`layer: opus_production`） | 协商成功后的 Opus 生产路径：每帧 packet 字节数 ≤ **200**（与 `opus_encode(…, max_data_bytes=200)` 对齐） | **整包丢弃**，实现侧计数 **`countIncrement = 1`**（每丢弃一个 BOPU 包加 1，**不**按包内超限帧数累加）；不推进 `seq`；**不**把容器层 `pktLen` 收紧为 1–200 |

容器层允许构造 `pktLen` 达 1275／整包逼近 1500 的格式向量（含负例单点变异）；生产路径另用 Opus 准入层约束实际编码输出。向量文件顶层拆分 `valid`／`invalid`（容器）与 `opusProduction: { valid, invalid, countIncrementRule: "whole_packet_discard_plus_one" }`。非法净荷（容器格式）→ **整包丢弃**，不推进该方向 `kind=0` 的 `seq`。

**编解码参数（三端统一，协商成功后）**：Opus；**仅** `libopus` **1.6.1**（源码包 sha256 `6ffcb593207be92584df15b32466ed64bbec99109f007c82205f0194572411a1`，许可证 BSD-3-Clause＋专利声明；Web WASM、iOS／Android 原生／绑定）。**禁止**生产路径：浏览器 `AudioEncoder` Opus（**D3**）、Android **`MediaCodec` Opus**。`Voip`／`APPLICATION_VOIP`；48 kHz；单声道；默认 **20 kbps**（`bitrateMinBps=16000`、`bitrateMaxBps=24000`）；**必须 CBR**（`OPUS_SET_VBR(0)`，向量写 `cbr:true` 且 `vbr:false`）；每次 `opus_encode` **必须**传 **`max_data_bytes=200`**；复杂度 5；帧长默认 **60 ms**；**in-band FEC 开**；`OPUS_SET_PACKET_LOSS_PERC(10)`；**DTX 关**；PLC 开。60 ms CBR 期望包长：16 kbps→120、20→150、24→180 字节。生产路径下 BOPU `frames[]` 内任一 Opus 包字节数 **＞200** → 见上表「Opus 生产准入」。SNR／往返延迟补偿以 libopus **`OPUS_GET_LOOKAHEAD`** 为准，不得硬编码样本数。解码：**丢包时下一包已到且带 FEC 用 `decode_fec=1`，否则用 libopus PLC**；`seq` 间隙同序填补后继续。长时段边界输入见 `vectors/media/opus-boundary.json`；参数锁见 `vectors/media/opus-params.json`（含 **`buildArithmetic.mode = fixed_point`** 与 CMake 选项锁）。〔Peter 题 A「四项一起批准」、题 B「三端都用 libopus」；D3 保留；c9〕

**测试信号生成（边界／冒烟输入，三端逐比特一致）**：

- **PRNG**：xorshift32，三元组 `(13, 17, 5)`；状态 `uint32`；初值 `seed = 20261210`（`0x01352BBA`）；若实现收到 `seed == 0`，强制 `0x6D2B79F5`。步进：先更新状态再返回新状态；全部移位／异或按 `uint32` 截断；右移必须为**逻辑**右移。**仅在噪声段**按样本各调用一次；静音／纯音／扫频段不推进。
- **归一化**：全程 IEEE 754 `float64`；`r = float64(u) / 2147483648.0 - 1.0`（`u` 为 PRNG 输出）。
- **量化**：① clamp 到 `[-1,1]` → ② ×`32767.0` → ③ 半值远离零取整 → ④ clamp 到 `[-32768,32767]` 写 **int16 LE**。禁止依赖各语言默认 `round()`。
- **扫频相位（线性）**：`u = (t-30)/10`，`T=10`，`phase = 2·π·T·(f0·u + 0.5·(f1−f0)·u·u)`（**必须含 0.5**）；`sin` 前按 `2π` 规约。前 960 样本（0–20 ms，纯噪声）SHA-256 必须等于 `opus-boundary.json` 公布值 `96e4bfe3…`。

**接通过渡（D2）**：对方 caps 未到或对方不支持 Opus 时，音频先用既有 **BPCM** 起播；双方 caps 交集含 `opus` 后再切 **BOPU**。**静音心跳全程沿用现行 10 字节已认证 BPCM（B6 §16 不改）**——切 Opus／BOPU 后仍发 BPCM 静音心跳，**不得**改走 BOPU。

### 3A.2 视频内层 BV01（`kind=1`）

| 偏移 | 字段 | 值／语义 |
|---|---|---|
| 0–3 | magic | ASCII `BV01` |
| 4 | codec | `1`＝H.264（首选）；`2`＝VP8（备选） |
| 5 | flags | bit0＝关键帧；bit1＝配置（SPS／PPS 或 VP8 key 元数据）在本片；bit2–7＝0 |
| 6 | fragIdx | `0`…`fragCnt−1` |
| 7 | fragCnt | **`1`…`4`**（大于 4 → 整包丢弃；D6） |
| 8–9 | width | u16 LE；须 `1…1920`（`0` 或 `>1920` → 丢弃） |
| 10–11 | height | u16 LE；须 `1…1920` |
| 12–15 | frameId | u32 LE，每方向单调 |
| 16–23 | captureMs | u64 LE |
| 24… | fragData | 本片载荷；片长（`buf.length−24`）须 `1…8880`（`0` 或 `>8880` → 丢弃） |

**整包（24B 头＋fragData）≤ 8904 字节**（题 A ①／D575 阻断-1；**不是** 1500）。非法头／超限 → 整包丢弃，不推进 `kind=1` `seq`。头字段宽度不变。若按目标分辨率拆成 **4** 片仍超过单包上限，发送端须降到 **320×240** 再编码发送（D6）。

**重组（接收端）**：按 `(callId, direction, frameId)` 收集分片；缺片在 **350 ms** 内等待；超时丢整帧并计一次视频 gap；重复 `fragIdx` **幂等**；同槽冲突丢弃该 `frameId`；乱序到达可接受。同时最多保留 **3** 个未完成 `frameId`；**完成帧须立即从保留顺序中移除**，不得继续占用 `keepLast` 配额。同 `frameId` 各片须校验 `codec`／`width`／`height`／`fragCnt`／**`captureMs`** **一致**（`headerKey` 含上述字段），不一致按冲突丢弃。重组完成后 `flags` 须为各片 flags 的 **按位 OR**（保留关键帧 bit0 与配置 bit1，不得只取最后到达片）。关键帧须完整且含配置后才交给解码器；非关键帧缺参考则丢弃直至下一关键帧。可执行分片输入（含 `at`／`now`）见 `vectors/media/bv01-frames.json` 的 `reassembly`。

**编解码（c9／阻断-6）**：首选 **H.264 Constrained Baseline（`avc1.42e01e`）**——**Annex B** 起始码、**无 B 帧**、关键帧**内联 SPS＋PPS**；PWA 与 Android 以 **VP8** 为次选；**iOS 只用系统 H.264（VideoToolbox），不引入 libvpx**；三者都不支持则回退 **BJP2**。目标约 5–8 fps、长边约 320–480、码率约 250–400 kbps（自适应，非正式硬常量）。Web：`VideoEncoder`／`VideoDecoder`；iOS：VideoToolbox；Android：MediaCodec。关键帧请求见 §3A.3 `voice_video_pli_v1`。

**接通过渡（D2）**：对方 caps 未到或对方不支持 BV01 时，视频先用既有 **BJP2** 起播；双方 caps 交集含 `h264` 或 `vp8` 后再切 **BV01**，切换后本端发出的**首帧必须是关键帧**。

### 3A.3 媒体控制（`kind=2`）

`kind=2` 内层为 **UTF-8 JSON**（整包 ≤ **1024** 字节）。**两类 `kind=2` 不得混用**：

| 类别 | 类型 | 签名 | 用途 |
|---|---|---|---|
| **媒体控制（无 EIP-191 `sig`）** | `voice_media_caps_v1`、`voice_video_enable_v1`、`voice_video_disable_v1`、`voice_video_pli_v1` | **无**正文 `sig`；依赖 CVC2 L／HMAC／AES-GCM 认证 | 能力／视频开关／PLI |
| **已签通话控制** | `voice_channel_ready_v3`、连接后 `voice_end_v1`（挂断） | **须** EIP-191 `sig`（§2.6 `CoNET voice_frame_v2`） | ready／挂断 |

仅在通话已 active（双方媒体通道已就绪）后处理四类**无签名**媒体控制；此前到达的丢弃（负例：`before-active`）。`callId`／`sessionId` 须先通过 **32 位小写 hex** 格式校验，再与本通比对；`from` 须为本通对方 EOA；`at` 服从 §8（`now−60000 ≤ at ≤ now+5000`）。

| `type` | 语义 | 必填／锁定字段 |
|---|---|---|
| `voice_media_caps_v1` | 能力宣告 | `callId`，`sessionId`，`from`，`at`，**`audioCodecs[]`**，**`videoCodecs[]`**，顶层整型 **`video`（`2`｜`3`）**；可选顶层 `opusFrameMsMax`，`opusBitrateMaxBps`，`videoMaxFrag`，`videoMaxEdge` |
| `voice_video_enable_v1` | 开启视频 | `callId`，`sessionId`，`from`，`at`，`v` |
| `voice_video_disable_v1` | 关闭视频 | `callId`，`sessionId`，`from`，`at` |
| `voice_video_pli_v1` | 请求关键帧（PLI；D1） | `callId`，`sessionId`，`from`，`at` |

**`voice_media_caps_v1` 锁定线格式（r15）**——唯一合法字段名，消除同名键冲突：

- **`audioCodecs[]`／`videoCodecs[]`**（数组）：元素为 `{codec:string, fmtp?:object}`；`codec` 取闭集 `opus`／`h264`／`vp8`／`bpcm`／`bjp2`（大小写敏感小写）。未知 `codec` 忽略该项，不整包失败。缺 `audioCodecs` 时视为仅 `bpcm`（D2 兼容）。元素**必须**为普通对象（**禁止**字符串或数组元素）。可选 `fmtp` **必须**为普通对象（非数组／非字符串）。**禁止**用未登记的 `audio` 键冒充编码清单；**禁止** `videoVersion`；**禁止**把顶层 `video` 写成数组冒充编码清单；**禁止**把 `frameMs`／`bitrateMaxBps` 写进 codec 对象（须用顶层 `opusFrameMsMax`／`opusBitrateMaxBps`）。
- **`opusFrameMsMax`／`opusBitrateMaxBps`**（可选，**顶层**）：对方可接受的 Opus 帧长上限（ms）与码率上限（bps）；缺省按本端默认。
- **`videoMaxFrag`／`videoMaxEdge`**（可选，**顶层**）：分片数上限与长边像素上限；协商取双方**较小值**。
- **`video`（整数，caps 顶层，唯一）**：`3`＝本端支持 BV01 视频线；老端 **`2`**＝仅旧视频线（**不**支持 BV01，协商视频回退 `bjp2`）。与 `voice_video_enable_v1.v` 对齐：enable 的 `v=3` 表示 BV01 开启意图；缺／非法 `v` 丢弃。**不得**再把 `"video"` 定义为编码数组。
- **`from`**：发送方 EOA（小写）；**`at`**：Unix ms，服从 §8。
- **未知 `type`**：整包丢弃；**不**推进 CVC2 头 `seq`，也**不**推进 §2.6 已签控制正文 `seq`。
- **CVC2 头 `seq`（对齐 §3）**：每接收通道发送方向**单一**递增，**不**按 `kind` 拆三条；媒体控制帧占用该通道方向的头 `seq`。§2.6 已签控制正文 `seq`（ready／hangup）与头 `seq` **分离**，媒体控制**不得**推进已签控制正文 `seq`。
- **iOS SDK 公开闸门（题 A ④）**：接通（active）后，iOS SDK 新增一个公开方法放行上表四类无签名媒体控制（Android 同类逻辑在壳内、不改 SDK）。四条不变式（向量 `media-control.json` → `iosSdkPublicGate.invariants`）：**不推进已签控制序号**、**不触发 `active`**、**不换中继**、**不挂断**。
- **PLI 限频（D5）**：收端每通对 `voice_video_pli_v1` **最多处理 1 次／1000 ms**；发端收到有效 PLI 后至少间隔 **1000 ms** 才再强制一次关键帧。
- **接通后 Hangup／ready** 是**带 EIP-191 签名**的 `kind=2` 控制帧（§2.6／§3），**不是**「不走 `kind=2`」；连接前 reject／timeout 等仍走聊天信令路径。
- **跨语言重放**：`vectors/media/media-control.json` 顶层提供默认 `peerFrom`／`now`／`active`；负例覆写时须显式 `context: { active, peerFrom, now }`。

**`validateMediaControl` 错误码（r15 登记；负例各一条干净单点）**：

| `reason` | 触发 |
|---|---|
| `call_id_not_32_hex` | `callId` 非 32 位小写 hex（格式先于 mismatch） |
| `forbidden_video_version_key` | caps 含 `videoVersion` |
| `forbidden_audio_key` | caps 含 legacy `audio` 键 |
| `forbidden_video_array` | caps 顶层 `video` 为数组 |
| `bad_audio_codecs_item`／`bad_video_codecs_item` | `audioCodecs[]`／`videoCodecs[]` 元素非 `{codec,…}` 对象（含字符串／数组元素） |
| `forbidden_codec_frame_ms` | codec 对象含 `frameMs` |
| `forbidden_codec_bitrate_max` | codec 对象含 `bitrateMaxBps` |
| `bad_fmtp` | 可选 `fmtp` 存在但非普通对象 |

**能力协商参考函数（r15）**：仅实现 `negotiateCodecsExtended(local, remote)`。**已删除**旧 `negotiateCodecs()`。协商**只读**锁定字段 `audioCodecs[]`／`videoCodecs[]` 与整型 `video:2|3`；legacy `audio`／`videoVersion` **忽略**（不参与交集）；数组形态的 `video` 因非整型 `2|3` 导致协商失败（`null`）。向量：`ignore-legacy-audio-videoversion-keys`。

### 3A.4 能力协商（caps）

1. **突发发送（D2，必须）**：媒体通道 active 后，本端按时刻 **`[0, 500, 1500, 4000, 8000]` ms**（相对 active）各发一条 `voice_media_caps_v1`；**收到对方首条有效 caps 时立即再回一条**；之后以最新有效 caps 为准。
2. **接通默认（D2）**：对方 caps **未到**（`remote===null`）或不支持新编码时——音频 **BPCM**、视频 **BJP2** 起播。双方都支持后：音频切 **Opus／BOPU**（三端 libopus）；视频切 **BV01**（优先 `h264`，否则 `vp8`；老端 `video=2` 或仅 VP8 而本端 iOS 仅 H.264 时回退 **BJP2**），切换后首帧须关键帧。
3. **交集规则**：本端发送编解码＝本端能力与对端宣告的交集；`videoMaxFrag`／`videoMaxEdge` 取双方**较小值**；对方编码器出错后发出的降级 caps（移除失败编码）须立即收敛，且视频切 BV01 后**首帧必须关键帧**。交集为空则该方向保持过渡编码或不发新媒体。参考实现**仅** `negotiateCodecsExtended`（已删除旧 `negotiateCodecs`）；只认 `audioCodecs[]`／`videoCodecs[]`＋整型 `video`。
4. 协商结果只影响**内层** codec 选择；不改变 CVC2／中继／签名账户边界。

### 3A.5 向量与不变式

- 机器可读向量：`spec/voice-v4/vectors/media/`（`bopu-frames.json`、`bv01-frames.json`、`media-control.json`、`media-caps-negotiation.json`、`opus-params.json`、`opus-boundary.json`、`client-constants.json`）；由 `node generate.mjs` 生成，`node generate.mjs --check` 与 `SHA256SUMS` 锁字节；生成器源文件含 `media-codec-vectors.mjs`。
- **不改动**：既有 `vectors/lifecycle/`、`vectors/crypto/`、`vectors/wire/`、`vectors/hello/`、`vectors/ephemeral/`、`vectors/relay/` 的字节与语义；CVC2 外层与 SI 命令形状不因本节变更。

### 3A.6 客户端常量 A-1／A-2（阻断-8）

出处：B6 b91783d8 §4；守则 §0A 第 14、16、17 条；机器可读：`vectors/media/client-constants.json`。

**A-1 媒体帧 entry 选法（低延迟分带）**：

| 常量 | 值 |
|---|---|
| `ENTRY_POOL_TARGET` | 6（开局目标池） |
| `ENTRY_POOL_MAX_TRIED` | 12（尝试上限） |
| `ENTRY_BAND_MIN_SAMPLES` | 3（满样本才分带） |
| `ENTRY_BAND_RATIO` | 1.0 |
| `ENTRY_BAND_SLACK_MS` | 50（最快×1.0＋50 ms） |
| `ENTRY_BAND_MIN_KEEP` | 2（组内至少保留） |
| `ENTRY_BAND_WANT` | 3 |
| `ENTRY_BAND_PROBE_EVERY` | 8（每 8 帧探测 1 帧） |
| EWMA 旧值权重 | 0.7 |
| 前 N 帧全随机 | 18 |
| 不连用同一 entry | 是 |

**A-2 乱序缓冲窗口**：默认 **8** 帧、上限 **12** 帧；计数分 `skippedByWindow` 与 `skippedByTimeout`。

### 3A.7 冒烟与跨端一致性判据（定点档）

三端须统一 `buildArithmetic.mode = fixed_point`（见 `vectors/media/opus-params.json`），**不得**混用定点与浮点构建。浮点档容差**不**写入本契约（已裁定定点）。

**Opus 1.6.1 三端冒烟通过判据（0.53.84）**

Opus 为有损感知编解码器，波形 SNR（含 `OPUS_GET_LOOKAHEAD` 延迟对齐后的参考值）**仅记录为诊断指标，不作为通过门槛**。三端（Web WASM、iOS、Android）须全部满足以下三项可复算判据方可通过冒烟：

1. **测试信号生成逐字节一致**：三端按 `opus-boundary.json` 规范（xorshift32 `(13,17,5)`、`seed=20261210`、`only_noise_segments`、`float64` 映射 `u/2147483648.0 - 1.0`、半值远离零量化为 `int16 LE`）生成输入 PCM，前 960 个样本（1920 字节）的 SHA-256 必须与向量公布值逐字节一致。
2. **CBR 包长、帧长与保护边界合规**：
   - 在 VOIP、48 kHz 单声道、60 ms（2880 样本／包）、CBR（`VBR=0`）、`INBAND_FEC=1`、`PACKET_LOSS_PERC=10`、`max_data_bytes=200` 配置下，16／20／24 kbps 编码产出的每包字节数必须严格等于 **`120`／`150`／`180`** 字节（允许编码器在极端边界受 `max_data_bytes=200` 保护；任何超 `200` 字节或负返回值须丢弃并计入丢弃计数，不得越界崩溃）。
   - 每包经 `opus_packet_get_nb_samples(pkt, len, 48000)` 解析须恰为 `2880` 样本。
   - 编码包字节**不要求**跨平台逐字节相同。
3. **三端 3×3 交叉互解、FEC／PLC 路径与输出一致性（按字长分层）**：
   - 记 Web、iOS、Android 三端各自编出的包集为 \(P_W, P_I, P_A\)。三端各自新建干净解码器，分别对 \(P_W, P_I, P_A\) 执行完整解码（覆盖三路径：①正常逐包解码；②按向量丢包序号跳包并以随后一包调用 `decode_fec=1` 做带内 FEC 恢复——丢包模式为 **包序号 `% 10 == 9`**；③无后续包时以 `data=NULL` 调用 PLC 恢复）。
   - 所有路径解码均不得报错，每帧输出样本数必须严格等于 `2880`；非静音段输出须有有效能量（非全零、无 NaN／溢出），静音段输出能量不超过静音上限，且 FEC 恢复帧在有能量语音段须输出非全零有效波形。
   - **① 64 位层**（iOS arm64、Android arm64-v8a、x86_64）之间：对同一包集，任意两端解码输出序列须 \(\max_i |x_i - y_i| = 0\) LSB。**这是唯一的停止条件。**
   - **② 32 位层**（wasm32、Android armeabi-v7a）对「32 位路径参考解码器」（`qa-tools/opus-ref32`，仅测试用，强制 `OPUS_FAST_INT64=0`）：逐样本 \(0\) LSB。
   - **③ 跨层**（任一 32 位解码输出 vs 任一 64 位解码输出）：须同时满足 \(\max_i |x_i - y_i| \le 102\) LSB，且非静音段归一化误差能量比 \(\frac{\sum (x_i-y_i)^2}{\max(\sum x_i^2, \sum y_i^2, 1)} \le 2\times 10^{-7}\)。只覆盖 **SILK_WB、SILK_MB、Hybrid**；编码参数为 VOIP、60 ms、CBR 16–24 kbps。编码参数一改，或出现 SILK_NB、纯 CELT，须重测。超限上报，**不设停止条件**。
   - **成因**：libopus `celt/arch.h` 的 `OPUS_FAST_INT64` 在 LP64／x86_64／Win64／mips 上为 `1`，在 32 位路径上为 `0`。出货件不改上游源码；保留 SIMD。参考解码器名称 `opus-ref32`；补丁路径 `qa-tools/opus-ref32/fast-int64-0.patch`（sha256 `f7322c2cd05e6c7b0dda31c87ee28226a0cbfc03e7e381986ab986b7f138416a`；补丁本体只在 qa 分支，不进本分支）。

机器可读字段镜像：`vectors/media/opus-boundary.json` → `expect.crossDecode`／`expect.packetLossPattern`；`vectors/media/opus-params.json` → `buildArithmetic`／`crossDecode`。〔c9 实施裁定（报 Peter 备案）；字长分层〕

## 4. 临时密钥四入口（同一状态机）

浏览器模式页面本机 CSPRNG 持有；壳模式由 iOS/Android SDK 本机 CSPRNG 生成，壳调用原生 API 并将 `Prepare`/`Forget` 桥接页面，`TempSig`/`DecryptInner` 是宿主调用的原生 API。任何私钥不经桥、不落盘、不备份、不从助记词或长期钥派生。每通四个通道 sid；主叫各 prepare `cv,cV`，被叫在接听 fulfill 时各 prepare `ev,eV`，本端只 forget 自己持有的 sid。`role` 入参为 `caller|callee`，只用于校验；输出不随 role 改形状。〔§81–83、§85.1、§94.3、§112、§116、§119、§123、§132〕

| 入口 | 入参 | 成功 | 失败与幂等 | 出处 |
|---|---|---|---|---|
| `voiceEphemeralPrepare` | `{role,sid,needPgp:boolean}`，sid 为本方一个 `channel.sid` | `{ok:true,channel:{sid,key,wk,temp,tempPgpFpr,tempPgpArmor?}}` | `not_ready/keygen_failed/bad_request/timeout`；同 sid 已持钥返回 `bad_request`，旧钥不替换；部分生成失败必须清理 | §119.1–119.3、§132 |
| `voiceEphemeralForget` | `{sid}` | `{ok:true}` | 不存在亦成功；重复、迟到清理幂等；不得删除别的账户/通话的 sid | §119.2、§119.4、§132 |
| `voiceEphemeralTempSig` | `{sid,text}`；UTF-8 非空，最多 4096 字节 | `{ok:true,sig}`，EIP-191 临时钱包签名 | `bad_request/unknown_sid/timeout`；SDK 不解释文本，宿主负责构造 listen canonical | §119.2–119.3、§132、§175.2 |
| `voiceEphemeralDecryptInner` | `{sid,armor}` | `{ok:true,plaintext}` | `bad_request/unknown_sid/decrypt_failed/timeout`；错 sid、坏 armor 不计入通话状态 | §119.2–119.3、§132 |

四入口调用超时 **10 s**，页面最多重试一次；重试不能把同 sid `Prepare` 当换钥请求。调用携带请求代际，超时或终态后的迟到成功只做本地 `Forget`，不能复活通话、上送 offer、接听或改状态；重复 `Forget` 保证迟到清理。`Forget` 之后 `TempSig`/`DecryptInner` 为 `unknown_sid`，重启后也不恢复。`needPgp=true` 而 PGP 失败返回 `keygen_failed`，不回退长期聊天 PGP。失败码不可用业务默认值替代；`not_supported` 为邮箱守卫本地拒绝码，不属于这四个入口的普通失败码。〔§81–82、§112.4、§119.3–119.4、§124、§132；本契约迟到清理实现决议〕

## 5. 挂断与生命周期

状态顺序为 `idle → verified_offer → ringing → authorized_answer → verified_accept → channel_ready → active → ended`；拒接、主叫取消、超时、账户切换、进程退出、验证失败都只能走 `ended` 或静默丢弃，不能假接通。被叫先核外层 envelope、offer 签名/身份、`expiresAt`、未来偏差、去重，再响应或振铃。`now ≤ expiresAt` 才有效，`createdAt > now+300s` 拒绝；振铃至多 `min(createdAt+60s, expiresAt)`。被叫按 `JSON.stringify([callId,sessionId])` 持久去重，至少保留 1200s；每恢复主叫最多 50 条、全局 1000 条有效记录，不淘汰未过期记录。〔§30、§32、§40–43、§61、§77、§108.7〕

冷启动与运行中统一顺序：`验证 offer → 系统接听意图 → 宿主建立等待项并 incomingCallBind → PWA 解锁 → 成功 ACK → PWA 恢复本通接听意图 → authorize → Prepare/签 accept → 四通道 ready → active`。bind 只在接听意图后执行，是本地登记，振铃时不得 bind，亦不表示接通。宿主等待项按账户 EOA、callId/sessionId、请求代际绑定；缺已验 offer 最多等待 10s，仍缺本地结束。已设口令且 `uiUnlocked=false` 时，签名、上行、媒体均关闭；SDK 返回未知、读取失败或 `needs_unlock` 均不放行。无口令也须 bind 后 authorize。SDK 负责钥与账户验证，PWA 负责 UI 解锁及唯一发送意图。运行事件的 r3 基础字段为 `incomingCallUnlockRequest{callId,eoa,remainingMs,phase}`，冷启动参数同字段；r4 原生交接必须按 §7.2 增 `sessionId/generation`。对外 `phase` 闭集**保留现有 PWA 的 `"load"|"input"`**：`load` 表示本次请求的解锁输入尚未由宿主记录展示，`input` 表示同一请求的输入已记录展示；宿主内部 `awaiting_unlock` 仅表示等待总状态，**不得**作为事件或冷启动参数发给 PWA，也不得无证据映射为 `input`。`load` 时仅在同账户、同 callId/sessionId、同请求代际且输入控件实际可操作后，PWA 发送一次 `incomingCallUnlockShown{callId}`；r4 原生交接按 §7.2 附 `sessionId/eoa/generation`；`input` 不重复发送。Shown 只确认展示，不代表解锁成功或 authorize。`remainingMs` 为毫秒安全整数；大于 0 才继续等待，等于 0 即到期且不发送 Shown、不延长等待；缺失、负数、非整数或未知 phase 拒绝。成功解锁 ACK 仍须匹配等待项，待 PWA 恢复同通接听意图后才 authorize。**r3 收口 phase 闭集与 Shown；替代 r1「解锁后才 bind」**，依据两 SDK `passcodeUnlock(callId)` 的先登记检查及累计规格 §104。

桥响应统一为 `{type:"ack",reqId,ok:true,result:{…}}`，失败为 `{type:"ack",reqId,ok:false,error:<code>}`。解锁成功 result 为 `{unlocked:true,eoa}`，Prepare 为 `{channel}`，Forget 为 `{}`；由 reqId 等待台账回查 call/account/generation，无需在 ACK 增 callId；r4 原生解锁、恢复意图和 accept 的 ACK 须按 §7.2 回显 `generation`。取消、换账户、终态或超时后的成功 ACK 只清理本通钥，不能恢复通话。**替代 r1 四入口返回值与桥 ACK 混写的歧义**，依据累计规格 §104。

accept 之前的本地取消：主叫尚无被叫认证临时公钥时，只结束本端页面/系统呼叫与本端 sid，不发送经临时公钥保护的连接前 end；已核验对端临时公钥且仍未 active 时，可经受保护聊天路由发送一次 `voice_end_v1`；接通前取消的明文九键 `voice_end_v1` 按通话协议 §5A 另行发往被叫，与此处的受保护路径不同。建通期限从主叫发 offer 或被叫获授权接听意图起计算，最迟 `min(offer.expiresAt,起点+60000ms)`；超时本地终态并清本端钥，迟到 accept/ready 不复活。此 60 秒是 r2 工程建通上限，发布前需实测，不套 active 的 25 秒双条件失联。**补足 r1 accept 前取消和建通超时空白**，依据未认证临时公钥禁止降级规则。

**项目方 2026-12-02 挂断裁定优先**：活跃通话收到经认证的连接后 `voice_end_v1` CVC2 控制帧，核对该通已签名建立材料绑定的账户 EOA、当前 `callId`/`sessionId`、通道方向、递增 `seq`、`at` 新鲜度和 EIP-191 `sig` 后，**立即**结束本端媒体、CallKit/Telecom 与页面状态，并忘记本端所有临时私钥；不等待媒体断流、SSE 重连或 25 秒。无效帧静默丢弃且不得抬高已接受 seq；重复有效挂断只清理一次，不回声上行。连接前聊天 `voice_end_v1` 只影响未接通的当前来电；接通后唯一受理的聊天 `voice_end_v1` 是第 1 节 F7 四条件全部满足的那一种，它不是认证挂断。发送意图由 PWA 产生，壳负责签名/传输，不可另起一份竞争上行。〔§70–71、§75、§79.2–79.5、§103.2⑨、§105.3⑨、§107.2⑨；挂断裁定**取代**后三处「本版不驱动对端结束」及 §80.2 同义表述〕

**r2 跨包决议**：本端向对端接收通道发送同一挂断意图的独立签名控制帧，音频通道必发，视频通道可冗余；任一合法到达即触发终态，其余迟到帧幂等忽略。各通道独立维护头序号和控制签名序号；签名绑定会话与发送账户，CVC2 MAC 另绑定实际通道 L，接收方向须与角色匹配。**替代 r1「自有通道」**；依据 SI L 定向转发。

挂断控制丢失时，链接策略在 8 秒无对端帧后用同一通 sid、先 `voice_unlisten` 再 `voice_listen`（F1）、沿用内存中的中继 handle（不查节点表、不逐台盲试、不换中继）、随机新 entry、1/2/4/8 秒退避重连；**连续约 25 秒既无对端帧、本端上行亦无一次获中继接受**时，以 `connection_lost` 结束并清理。静音时每秒送短静音包。25 秒是失联兜底条件，**不是**状态控制帧 `at` 签名新鲜度窗口；单独一方向安静不能满足双条件。连接后控制不进入聊天邮箱。〔语音规则 §7；§103.3、§107.2；挂断裁定〕

## 6. 能力、版本和旧壳门禁

统一能力注册顺序见 `vectors/hello/capability.json`；各平台只声明真实实现的有序子序列，保留既有相对顺序，不虚报、不重复。iOS 当前 Release 为 19 项既有能力后追加 `voiceCallV4`；Android 当前 Release 为 17 项既有能力后追加，名单以两 SDK 当前源码及同件向量为准。QA 项只在本平台 Release 列表之后追加，不进 Release 样本。`voiceEphemeral` 不声明；V4 线格式、四入口与运行主链需同件证明，单有 hello 声明不足放行。PWA 按能力名称包含关系及真实 `nativeApp` 判定，不按数组长度或下标判定。**替代 r1「统一 17 项／第 18 项」**，依据两 SDK `BeamioConetChatProtocol`。壳中的每次拨号和接听都须重新取得当前 hello，有效应答中同时有 `voiceCallV4` 和 `nativeApp:{platform:"ios"|"android",version,build}` 才放行。`version` 满足 `^\d+(\.\d+){1,3}$`，`build` 满足 `^\d+$`，platform 与宿主相符。SDK 在宿主进程运行时读取 iOS `Bundle.main` 的实际版本/构建号或 Android `PackageManager` 的 `versionName`/`longVersionCode`；壳不得改写 hello。PWA ZIP、SDK 版本、缓存值不能代替；hello 超时 10s、拒绝、畸形、缺能力或无有效原生版本一律按旧壳阻止拨打/接听并提示升级。纯浏览器独立，不受壳门禁限制。拒接/关闭来电及普通聊天可用。〔§157.2、§159、§164–165、§174、§176、§178；§166/§172 的三类判定及阈值已作废〕

## 7. 向量、同步和验收

### 7.1 原生桥接 r5：完整 offer 与 accept 的唯一交接

**r5 主叫签发命令**：PWA 向当前宿主发送 `voiceV4CreateOffer{reqId,to,eoa}`，`reqId` 是本 WebView 代际内唯一的正安全整数，`to/eoa` 为小写账户地址，`eoa` 必须等于宿主当前账户。宿主须先确认本实例真实 `voiceV4NativeReady`，由本机 CSPRNG 生成 `callId/sessionId`、两个互异的本端 `cv/cV` sid 和独立 32 字符小写 hex `generation`，使用锁定原生 SDK 的临时钥、账户签名和验证能力产出 §1–§2 的**整份**签名 offer，保留原始完整对象及两条本端临时钥于主叫台账 `(eoa,callId,sessionId,generation,WebView 实例)`。可由宿主编排多个 SDK 入口，不要求一个同名 SDK 方法；若任一必需签名或验证能力尚未具备，返回明确失败并清理本次 sid，不以页面私钥或不完整 offer 代替。成功 ACK 恰为 `{type:"ack",reqId,generation,ok:true,result:{offer}}`。PWA 核本次 `reqId`、代际格式、完整 offer 的签名者、`from=eoa`、`to`、时间、两条 auth 和通道后绑定原 offer 与该 `generation`，才允许聊天发送及后续 `startSystemCall`；超时、缺失、错配或重复 ACK 不发送。取消、超时、终态、账户切换、WebView 重载使台账及旧代际失效，宿主仅 Forget 本次 sid，迟到生成成功也只清理。

**r5 受保护 callback 解密命令**：只有聊天外层 envelope 已独立验签且签名者等于原 offer 对端时，PWA 才向**原主叫台账所属宿主**发送 `voiceV4DecryptInner{reqId,callId,sessionId,eoa,generation,armor}`。宿主核当前账户、WebView 实例、存活台账和原 offer；依 §3 从 armor 内 OpenPGP recipient key ID 在本通 `cv/cV` 中精确选一个 sid（零个或多个匹配均拒绝），调用 SDK `voiceEphemeralDecryptInner`，成功回 `{type:"ack",reqId,generation,ok:true,result:{plaintext}}`。PWA 核 `reqId/generation` 和当前原 offer，解析明文、独立验完整 accept（含两份 `relayArmor` 的格式与中继公钥检查；若已验签 accept 中 `ev` 或 `eV` 的 `relayArmor` 格式不合格或不在基础设施节点表内，按 §1 分界走 F7 并返回 `<relay_key_check_failed>`；缺字段、多键或验签不过则静默丢弃）后才调用下述 `voiceV4AcceptReceived` 交宿主复验。明文只在可信内存，不写日志、URL、存储或界面。未知 sid、坏 armor、解密失败、缺失或旧代际 ACK 均明确失败；不以空明文或空对象冒充成功。

**宿主桥分派**：Android 已注入 `BeamioShell` 时，PWA 仅经 `BeamioShell.postMessage(JSON.stringify({action,reqId,args}))` 发送上述命令、`voiceEphemeralPrepare/Forget`、`voiceV4ResumeAnswer`、`voiceV4AcceptReceived` 和 `incomingCallUnlockShown`；ACK 走该桥的 `onmessage`。iOS 仅经完整 `CashTreesIOS.<action>({...args,reqId})` 发送，ACK 走 `cashtreesios` 事件；不得为了 V4 新建局部 `BeamioShell` 全局对象，致使其他既有命令误分派。两个宿主须提供相同语义、完整方法和 ACK；缺方法返回 `not_supported` 并保持 V4 关闭。原生主叫的 `cv/cV` 已由 `voiceV4CreateOffer` 创建，PWA 不再为同一 sid 重复 Prepare；独立 `Prepare/Forget` 仍用于其他本端临时钥流程，迟到成功只 Forget 对应 sid。〔PWA r6 原生桥交接说明；本契约 r5 跨包决议〕

桥消息只在可信进程内存中传递，不写 URL、日志、持久化或显示数据；原始签名对象与 armor 换行逐字节保留。桥顶层字段是绑定提示，不能替代 §1–§2 的完整验签。主叫 PWA `startSystemCall` 必传 `{prepareId,dialId,displayName,offerCreatedAt,dialerProto:4,callId,sessionId,peerAddress:offer.to,offer}`；被叫 PWA `reportIncomingSystemCall` 必传 `{proto:4,callId,sessionId,peerAddress:offer.from,to:offer.to,offer}`，其中 `offer` 是原始完整签名 `voice_call_offer_v1`，含 `cv/cV` 各自 sid、auth、sig。宿主在系统呼叫前独立核本机账户、对端、两个 ID、签名和有效期；被叫还须确认 PWA 入站已解密验签。缺字段、错配或无 V4 运行能力即失败关闭，不改报 `proto:3`。PWA 原生入口在真实运行就绪前不得发送聊天 offer、开麦或写已接；浏览器链独立。iOS 注入层必须原样转交嵌套 `offer`，Android 读取层必须继续核完整对象。〔PWA r4 原生交接候选 `66f535b5ee10452946da099f5f0bf0ef50eac156`；HI/HA r3 回执〕

被叫宿主是原生接听的**唯一 accept 生成与签名者**：成功解锁 ACK 与同通恢复意图均完成、SDK `authorize` 成功后，宿主用本机 SDK 为 `ev/eV` 各 `Prepare`，以被叫 EOA 签两份 auth、完整 accept；accept 不带任何 pay、不写 `payer`（r7，P1′），被叫的 pay 只在本方 `voice_listen` 内由被叫本人签；`ev/eV` 带 `relayArmor`，两监听就绪后才发 `voiceV4AcceptReady`（r7）。宿主先用 SDK 验证自己的原 offer、accept，再向 PWA **仅发一次** `voiceV4AcceptReady{callId,sessionId,eoa,generation,offerSigSha256,accept}`；`offerSigSha256` 按 §2.5 计算。PWA 对照保留的原 offer 并独立验证完整 accept，才由 PWA 作为唯一聊天上行者把原 accept 经受保护 callback 发出；桥事件或发送尝试本身不算对端收到、不算接通。重试复用同一已签 accept 和同一业务发送意图，不重新签出竞争 callback。

主叫 PWA 收到受保护 callback 后先按 §3 解密、核 envelope 和完整 accept，再向宿主调用专用 `voiceV4AcceptReceived{callId,sessionId,eoa,generation,offer,accept}`。宿主必须从本通内存台账取出并重验**原** offer，拒绝与桥携 offer 不同的 `sig`、字段或账户；再由 SDK 独立核 accept、两份新 auth 及到期，并核两份 `relayArmor` 的格式与中继公钥检查（已验签 accept 中任一 `relayArmor` 格式不合格或不在基础设施节点表内，返回 `<relay_key_check_failed>` 供宿主按 F7 收场；缺字段、多键或验签不过则拒绝且不走 F7）；不再核 pay。只有验证成功才回 `{type:"ack",reqId,generation,ok:true,result:{phase:"verified_accept"}}`；失败用 `ok:false,error:<code>`，不得以空对象或默认值表示成功。被叫宿主在本地签验通过后也进入 `verified_accept`。被叫监听已在发 accept 前建立；此后顺序按 协议页《Beamio Chat Voice V4 B6 中继告知》§5，才可报告 `voiceV4CallPhase{callId,sessionId,eoa,generation,phase:"channel_ready"|"active"}`；PWA 仅在同通 `active` 且宿主真实四通道运行就绪时写已接。`voiceV4AcceptReady` 是宿主→PWA 事件，`voiceV4AcceptReceived` 是 PWA→宿主命令；两者不可借用 `startSystemCall`、伪造 `acceptShape`，也不可从 hello 的 `voiceCallV4` 推断运行就绪。

### 7.2 冷启动解锁请求代际

**r5 冷启动投递源与恢复门槛**：iOS 的 CallKit 接听动作、Android 的 Telecom/通知接听动作须进入宿主本地待接听台账；宿主先保留并独立验证聊天入站的**原** offer，绑定本机账户与原系统接听意图，执行 `incomingCallBind`，再为当前 WebView 实例生成等待代际。宿主在 WebView 的受信主页面已安装桥事件监听且账户可核对后，把同一存活等待项的 `incomingCallUnlockRequest{callId,sessionId,eoa,generation,remainingMs,phase:"load"|"input"}` 投递到 iOS `cashtreesios` 或 Android `cashtreesandroid`；Android 可用 `chatModuleEvent` 内层事件。冷启动 `incomingCallUnlock` 参数若使用，也必须由这份宿主台账产生并携相同字段，不能来自 URL、推送载荷或页面自造数据。若事件早于 PWA 已验 offer，PWA 只可在原期限内暂存，完成同通验签和账户绑定后才显示输入或 Shown；宿主须在当前 WebView 就绪后重投存活请求，不能靠一次性事件假定已送达。重投不延长期限。进程退出后临时钥不能恢复；缺原 offer、原接听意图、可核账户或可操作页面时，拒绝恢复并本地结束，不凭推送或历史记录补造。运行与冷启动使用同一状态机。

`incomingCallUnlockRequest` 可为直接桥事件或 `chatModuleEvent` 内层事件；PWA 在已验 offer 绑定后，`load` 且输入实际可操作才发一次同代际 `incomingCallUnlockShown`，`input` 不再发。成功解锁 ACK 只解除 UI 门槛，不能从 Shown 推断解锁；PWA 再发送一次 `voiceV4ResumeAnswer{reqId,callId,sessionId,eoa,generation}`。宿主须重新核原 offer、原接听意图、当前账户/WebView 代际、期限及 SDK 解锁状态，完成 SDK authorize 后才回 `{type:"ack",reqId,generation,ok:true,result:{phase:"answer_authorized"}}`；失败或不可确认时回错误，不能发 `voiceV4AcceptReady`。PWA 只在此 ACK 与当前台账完全匹配后接收同代际 `voiceV4AcceptReady`；宿主亦须在上述成功 ACK 已送出，且完整 accept 签验后才发该事件。取消、超时、重载、换账户或终态即时使旧意图、旧 ACK 和本端 sid 失效；迟到 Prepare 只 Forget。〔PWA r6 交接；本契约 r5 冷启动来源决议〕

宿主等待台账键为 `(eoa,callId,sessionId,generation)`；`generation` 是宿主以 CSPRNG 为每次接听等待项生成的 32 字符小写 hex，WebView 冷启动/重载、账户切换、取消或重新接听时必须换代，旧代际立即失效。同一等待项在同一 WebView 内重复投递保持原代际，不延长 `min(createdAt+60s,expiresAt)` 振铃/§5 建通期限。运行事件 `incomingCallUnlockRequest` 和冷启动 `incomingCallUnlock` 均携 `{callId,sessionId,eoa,generation,remainingMs,phase:"load"|"input"}`；`remainingMs` 只取宿主实际剩余期限的正安全整数，零或非法值即过期。`load` 输入实际可操作后，PWA 只对本代际发送一次 `incomingCallUnlockShown{callId,sessionId,eoa,generation}`；`input` 不重发。Shown 仍不授权。

PWA 发起解锁桥命令时附 `{callId,sessionId,eoa,generation}` 和本 WebView 代际内唯一的正安全整数 `reqId`，在本地台账将 `reqId` 精确绑定这四元组及命令种类；宿主仅在同一存活等待项、同一 WebView 代际、未到期时执行。**r4 的解锁、恢复意图和 accept 命令 ACK 必须回显顶层 `generation`**：`{type:"ack",reqId,generation,ok,result|error}`，仍不另加 callId；PWA 同时核 `reqId` 台账、`generation` 和成功解锁 result 的 `eoa`，宿主也核自身台账。这样即使重载后 `reqId` 数字复用，旧 ACK 也不能匹配新代际。重载时宿主重新发新 `generation`，PWA 清除旧 `reqId` 台账；旧 Shown、旧命令、迟到 ACK、重复 ACK、跨账户/通话/代际 ACK 均不得恢复意图、authorize、签名或上行。成功 ACK 仅解除解锁门槛，PWA 随后发一次 `voiceV4ResumeAnswer{callId,sessionId,eoa,generation}`；宿主核仍存活的原接听意图与已验 offer，完成 SDK authorize 后才回 `{type:"ack",reqId,generation,ok:true,result:{phase:"answer_authorized"}}`；取消、到期或终态清台账和本端 sid；迟到 `Prepare` 成功仅本地 Forget。

### 7.3 认证终态与不回声

PWA 是本端用户挂断意图唯一产生者，向宿主发一次 `voiceV4Hangup{callId,sessionId,eoa,generation}`；宿主核活动台账后，负责签名并向**对端接收音频 sid**发送一次 CVC2 `voice_end_v1`，视频可作冗余，之后清理本端。宿主是认证终态唯一事件发送者：收到 §3/§5 完整验证的对端 CVC2 `voice_end_v1` 后，立即向 PWA 发 `voiceV4Terminal{callId,sessionId,eoa,generation,cause:"authenticated_peer_end"}`；本端挂断则发 `cause:"local_hangup"`，双条件 25 秒失联仅发 `cause:"connection_lost"`。`authenticated_peer_end` 只能由宿主从已验对端帧产生，普通 `callEnded`、桥回执、未验帧或单向安静均不得冒充。PWA 与宿主均以 `(eoa,callId,sessionId,generation)` 原子标记终态，首个终态关闭页面、系统 UI、媒体并 Forget 本端两个 sid；重复/迟到事件只作幂等清理，旧代际忽略。收到 `authenticated_peer_end` 或 `connection_lost` 时 PWA 不再发 `voiceV4Hangup`，宿主也不回声发送 end。验证失败的帧不得发事件或推进控制/媒体接收窗。连接前聊天 end（含 §5A 明文取消与受保护 end）只在未 active 状态触发同通本地结束，不伪装 `authenticated_peer_end`；active 后满足 F7 四条件的聊天 `voice_end_v1` 同样不得冒充 `authenticated_peer_end`，结束原因沿用各端现有映射，不新增原因码。

`voiceV4NativeReady{eoa,ready:true}` 仅在宿主已接通本机临时钥桥、完整 offer 签发、受保护内层解密、accept 验证与签名、同代际冷启动恢复、四通道 HTTP/SSE、认证挂断和终态事件时由宿主发出；PWA 每次建通从当前宿主实例重新取得并核账户，重载后的旧信号或缺失信号失败关闭。宿主为随后建立的每通台账另生成 §7.2 的 `generation`。此运行信号独立于 SDK hello 能力，当次 HI/HA r6 仍未发该就绪事件。r4 原有正反向量见 `vectors/lifecycle/native-bridge-r4.json`；r5 新签发、解密、双桥与冷启动向量见 `vectors/lifecycle/native-bridge-r5.json`，其中 `fixtures/native-accept-inner.json` 是仅测试用的完整 accept 密文；五包须逐项执行，不能只复制 JSON。

权威目录为本仓库 `spec/voice-v4/`；`node spec/voice-v4/generate.mjs --check` 验证固定测试 PGP 夹具可解密、四份指纹不同、`fixtures/test-only-relay-pgp.json` 的中继与信箱公钥夹具 keyID 与推导值一致（仓库内只有公钥）、EIP-191 恢复地址与生成内容完全一致，并逐字节比对全部 JSON 与 `SHA256SUMS`。无参数运行可重新生成相同字节。夹具中的私钥是公开、一次性、**仅测试用**密钥，不得用于真实账户、生产签名或网络投递。向量覆盖 wire、crypto、ephemeral、hello、lifecycle 的正反例，负例给出相对正例的单点变异与期望。跨语言实现必须执行变异，不能仅对照期望文字。〔§94.4、§96.4、§108.9、§119.3、§148.4、§176.4〕

五包副本位置（仓库相对路径；权威为 chat-sdk 仓库 `spec/voice-v4/`）：PWA（beamio-UI 仓库）无契约副本，0.53.83 主线仅 `src/services/__fixtures__/voice-v4/` 下两个 `*-shared.json`；iOS SDK（chat-sdk-ios 仓库）`Tests/ConetChatSDKTests/Resources/voice-v4/`；Android SDK（chat-sdk-android 仓库）`chat/src/test/resources/voice-v4/`；iOS 宿主（Beamio-iOS 仓库）`CashTrees_iOSTests/Fixtures/voice-v4/`；Android 壳（Android 仓库）`app/src/test/resources/voice-v4/`。本席不改五包仓库。上列四包（iOS SDK、Android SDK、iOS 宿主、Android 壳）须整套替换为本提交 `spec/voice-v4/` 的全部权威文件（CONTRACT-V4.md、SHA256SUMS、generate.mjs、**media-codec-vectors.mjs**、media-vectors.mjs、si-interop.cjs、fixtures/、vectors/ 全部，含 `vectors/wire/relay-announce.json` 与 `vectors/media/`），包内自有的额外文件保留、不删；替换后执行 `node generate.mjs --check`、`shasum -a 256 -c SHA256SUMS`，并核权威清单 SHA256，交付同件源码/制品哈希与本提交验收。不可只替换单一 JSON。当前 PWA r6 与两宿主 r6 仍是本地候选，不能宣称五包已同步或原生主链已开。

验收必须分别证明：真实临时 PGP 签解密、四通道唯一性、签名/类型/有效零值与故障分流；重复 prepare、forget 后调用、超时迟到清理；旧壳与纯浏览器；CVC2 媒体乱序/去重、认证挂断当即结束、控制丢失 25 秒兜底；SSE 重建与冷启动无钥恢复；PWA↔PWA 及 iOS/Android/PWA 六个跨平台方向的双向音视频、静音、路由、拒接、挂断和系统界面。各端报告实际源码/制品 SHA、SDK 锁、安装版本、冷启动结果。上线仍遵守 PWA 先于双壳 QA 的门槛，不因契约冻结视为发布授权。〔语音规则 §2、§7；Beamio 发布顺序规则〕

## 8. r2 参数、替代关系和待验边界

连接后签名控制的 `at` 毫秒窗口为 **`now−60000 ≤ at ≤ now+5000`，两侧含边界**；比较前验证 JSON 安全整数。过旧、未来越界、重连旧帧、重复帧及无效高 seq 均静默丢弃且不推进控制 seq。25 秒只用于 active 双条件失联。**替代 r1 `T_sys` 未定及五包 30/5、120/30 暂值**；依据 §79.3。此为统一工程参数，尚无 `T_sys` 实测；发布前须测同件时钟偏差、锁屏恢复和 SSE 延迟，不满足时只能由接口席统一重冻。

r2 采用端侧适配现行 SI、原样转发 B；SI 不解析媒体头。`verifyVoiceListenV3`、`handleVoiceChunk` 的本机源码隔离验证见附录 A，不代表现网节点提交或制品基线。媒体头固定偏移 4 的 seq，§126「blob 最前 4 字节」不得产生第二序号。中继告知、时序和重连见 §3；除本契约列明字段外不得另增。挂断以项目方 2026-12-02 裁定取代 §103/105/107 不驱动对端结束的旧语句，并按 §3/§5 发往对端接收通道。生产状态、发布授权及跨端结果以当次证据为准。

## 附录 A：本机 SI 原实现隔离互通

本次直接读取 `CoNET-SI` 当前本机源码 `src/util/voiceForward.ts`（在 `vm` 内存中按 CommonJS/ES2022 即时转译隔离执行，对应 `CoNET-SI` 提交 `74c6cfda56675dd5ff8d4ffa1dd48260f707a1b0` 与该文件 sha256 `0c3c60235273afdf333457803afe13d6027fef86b0540fdf2db9be60fd2fa404`）所对应的原 `voiceListenText`、`verifyVoiceListenV3`、`handleVoiceListen`、`handleVoiceUnlisten`、`isVoiceChunk`、`handleVoiceChunk`，未改 SI 源码、未连接现网、未部署。隔离脚本和原始脱敏结果见 `si-interop.cjs` 及 `vectors/relay/si-interop-result.json`（结果文件同时写入 `siCommit` 与 `sourceSha256`）。测试使用公开一次性账户/通道、内存 Socket，并仅以隔离替身承接日志、HTTP 回包和 liveness helper；业务验证、会话登记、MAC、限流与 SSE 写入均执行 SI 原函数。**已按 r7 重跑（D553、D553b、D562）**：检查四通道（P1′ 由各收听方自签 pay，命令取自 `vectors/wire/listen-pay.json`）listen 的 TempSig/pay、POST 完整 literal、SSE `d=base64(B)` 逐字节等于原 B，拒绝旧 MAC（`voice_chunk_auth`）与错 sid（`target_voice_session_not_found`），并在重连时钟下验证 r7 P13（重签 `+172500` 秒、48 小时边界 `+172800` 秒接受 / `+172801` 秒 `voice_pay_expired`、同 temp 异 sid `voice_temp_reused`、不先 `unlisten` 同会话重连 `session_conflict`）。本测试仅说明该本机 TS 版 `CoNET-SI` 源码与 r7 契约及向量布局可互通；Rust 节点另测，现网提交、网络 HTTP 封装和跨端主链仍待验。
