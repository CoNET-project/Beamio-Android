# Android host Voice V4 r6 local integration receipt

Status: **V4 runtime remains closed**. This is an Android-host-only local candidate. It did not push, publish, build an installation package, install, connect to a live SI, or modify the PWA, SDK, iOS host or SI.

## Input binding

- Starting host commit: `536c3fd9ad8115cd144efe6067c24c5330eb6176`, clean at start.
- PWA source and `P/READY-r4`: `a9e76f37c8033fc36093c04c100a4ea1df8bc1de`; the P sample manifest SHA256 is `9ab98600568acbee307fe7b86524faa54ab661fec8db895798bdc6ab1de180f9`, and all 12 listed files passed checksum verification. Individual sample `source` descriptions retain the earlier field handoff commit; `READY-r4` binds the sealed package to the current source commit.
- Android SDK source and `A/READY-r4`: `7ca8fe5402cf81c2c1c676a9c1d9b63c86924aa2`; local QA AAR SHA256 `ea9e2150c71fecad2057dc500f87f7bdb3fb0fff67a47f758eb9cbc90fba21f0`. The locked `network.conet:chat:0.2.34-v4-ha-r4` coordinate passed `verifyChatSdkLock`; the 10 A sample checks passed.
- Authority: `beamio-chat-sdk` `cf159d7df9a3d4f571090b473bcac77dad4a53c5`, contract SHA256 `b94757af98accf60723e0ead6d175f2f8d02fd4d215bf22b3b5eb3f2b1efa287`, manifest SHA256 `c7cbc8380c434aa9d7d6d674944ff5281c431e7a2f80a782dd0e11b94c9e4a0d`.

## Changes and evidence

| Scope | Result |
| --- | --- |
| §7.1 callee accept | `VoiceV4CalleeAccept` creates two SDK owned ephemeral channels, calls the pinned SDK `voiceV4CreateAccept`, independently validates the complete accept and all four pay signatures, and retains one signed event for the live generation. A failed attempt forgets only its own sids. This is an isolated host component; no production Answer route calls it yet. |
| §7.1 caller re-verification | Existing `VoiceV4BridgeAction`/`VoiceV4BridgeLedger` verify the retained original offer and SDK accept/pay before `verified_accept`. Added a defensive original-offer snapshot for the callee component. Production caller registration and delivery remain absent. |
| §3/§5 HTTP/SSE | `VoiceV4RelayHttp.ListenHandle` cancels an in-flight listener and suppresses post-cancel events. A local loopback HTTP/SSE test observed explicit `voice_ready` and cancellation. Four actual channels, CVC2 media capture/playout, relay migration and 8-second reconnect remain unconnected. |
| §7.2 generation/cold start | Existing in-memory generation gate still rejects stale requests. There is no generation-bound production unlock/resume path or process-restored pending call. |
| §7.3 Telecom/terminal | Existing state components identify signed end and dual-direction 25-second loss, but Telecom active/close, page terminal event, per-call sid cleanup and local end uplink are not wired to a V4 running call. |
| Native ready | **Not emitted.** SDK hello and component tests do not establish a live four-channel runtime. |

`JAVA_HOME=... ANDROID_HOME=... BEAMIO_FREEZE_* =... ./gradlew :app:testReleaseUnitTest -PchatSdkNativeKey=true -PchatSdkLocalRepo=<task Maven> --offline --console=plain` passed: **115 suites, 744 tests, 0 failures, 0 errors, 9 skipped**; prior host r4: 113 suites / 740 tests, 0 failures, 0 errors, 9 skipped. Targeted tests include `VoiceV4CalleeAcceptTest` and `VoiceV4RelayHttpTest`. The loopback test used only local HTTP/SSE; no WebSocket connection was made. No dependency was added. This is not live-SI, device, or cross-client evidence.

## Blocking cross-package boundary

The sealed PWA r4 has no production caller `nativeVoiceV4Bridge.bind` call: only `bindPendingUnlock` for the incoming callee exists. The native caller therefore cannot obtain the generation that `acceptReceived` requires. The PWA's protected accept path still uses browser temporary decryption, with no native `voiceEphemeralDecryptInner` handoff. Its `voiceV4ResumeAnswer` appears in command types/tests but is never sent by production code. Native outgoing offer creation also still calls `cachedWallet(privateKey)`, so an account whose key is held only by the native SDK cannot create the signed offer. These are confirmed in `nativeVoiceV4Bridge.ts`, `App.tsx`, `voiceV4Inbox.ts`, `voiceCallController.ts` and `chat.tsx` at PWA `a9e76f37`. This work order forbids editing that repository. Accordingly, the host cannot honestly emit `voiceV4NativeReady` or complete a native V4 call against this frozen PWA input.

The Android host itself still needs production V4 entry routing, SDK-verified push offer handling, generation-bound Answer/Unlock/Resume, four-channel orchestration, media and Telecom effects, and one-time terminal cleanup. Existing V3 behavior remains separate and V4 fails closed without leaving a Telecom `RINGING` row. No formal shell QA is claimed; PWA formal release remains the prerequisite for shell QA.
