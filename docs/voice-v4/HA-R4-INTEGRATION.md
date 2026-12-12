# Android host Voice V4 r4 local integration receipt

Status: local candidate, **not a working V4 call path**. No release, installation, push or production change was performed.

## Inputs and provenance

- Contract authority: `beamio-chat-sdk` `cf159d7df9a3d4f571090b473bcac77dad4a53c5`; `CONTRACT-V4.md` SHA256 `b94757af98accf60723e0ead6d175f2f8d02fd4d215bf22b3b5eb3f2b1efa287`; `SHA256SUMS` SHA256 `c7cbc8380c434aa9d7d6d674944ff5281c431e7a2f80a782dd0e11b94c9e4a0d`.
- The complete `spec/voice-v4/` authority tree replaced the host's read-only `app/src/test/resources/voice-v4/` copy. Manifest verification was 18/18; generator check was 12 vectors.
- Android SDK A r4: source `7ca8fe5402cf81c2c1c676a9c1d9b63c86924aa2`, local QA AAR SHA256 `ea9e2150c71fecad2057dc500f87f7bdb3fb0fff67a47f758eb9cbc90fba21f0`. `app/chat-sdk.lock` pins this exact QA-only AAR. The local Maven repository is disposable and is not part of the commit.
- The former P `READY-r4` marker referred to the earlier field-only sample at `66f535b5ee10452946da099f5f0bf0ef50eac156`. It explicitly marked the native accept exchange as proposed, not observed. P withdrew that marker while replacing its bridge; the new P work was uncommitted when this receipt was prepared and cannot be treated as a locked interface.

## Contract mapping and verified scope

| Contract | Android host change | Scope |
| --- | --- | --- |
| §7.1 original offer and accept | `VoiceSystemCallHandoff` uses SDK V4 payload verification for complete outgoing/incoming offers. `VoiceV4BridgeLedger` retains the original offer, and `voiceV4AcceptReceived` checks its exact identity plus SDK accept/pay verification before returning `verified_accept` with `generation`. | Unit verified. The production ledger cannot become runtime-ready yet, so no live accept is admitted. |
| §7.2 generation | `VoiceV4BridgeLedger` uses the SDK generation gate for account/call/session/reqId binding and invalidates it on a new embedded WebView. | Unit verified. Unlock ACK and resumed answer are not yet wired into a V4 incoming intent. |
| §3, §5 four channels | Dedicated CVC2 encoder, 64-position receive window, signed ready/end verifier, strict SI reply and SSE parser, role-bound four-channel state, 25-second dual-direction loss logic. A listen does not count as ready on HTTP 2xx or an unrelated blob. | Unit verified components only; no production relay orchestration, audio/video capture/playout, or Telecom activation. |
| §7.3 terminal | Authenticated peer end is admitted only after active and terminates the state immediately; invalid/replayed control does not advance the receive window. | Unit verified state only; native `voiceV4Terminal` emission and cleanup are not connected to a running call. |
| §7.1 runtime readiness | V4 `startSystemCall` and incoming report reject incomplete/invalid payloads and never fall into V3 Telecom ringing, including a V4 offer mislabeled as V3. | Fail-closed until the native four-channel runtime exists. SDK hello is not used as a readiness signal. |

Offline `:app:testReleaseUnitTest -PchatSdkNativeKey=true` passed with **113 suites / 740 tests / 0 failures / 0 errors / 9 skipped**, compared with the prior HA r3 baseline of **104 suites / 718 tests / 0 failures / 0 errors / 9 skipped**. The resolved release runtime dependency tree contains no `ws`, WebSocket or Socket.IO package entry; the new V4 host source has no WebSocket API or URL. No package was built or installed, so actual APK bytes and device runtime remain outside this local receipt.

## Remaining integration and cross-end acceptance

The Android host still needs a production V4 runtime that opens both own SI listeners, routes two signed ready frames to peer receiving sids, handles relay migration and 8-second reconnect, sends and receives audio/video CVC2 media, and activates Telecom only after all four channel conditions. The incoming Answer path must authorize once, prepare `ev/eV`, call SDK `voiceV4CreateAccept`, emit one `voiceV4AcceptReady`, and retain the signed accept on retry. The shell must bind cold-start unlock ACK and `voiceV4ResumeAnswer` to its live generation, and send/receive `voiceV4Terminal` with media, Telecom, page and both local sids cleaned exactly once. This is required before emitting `voiceV4NativeReady{ready:true}`.

The P native bridge must commit and freeze its generation-bound caller handoff, resume and protected callback behavior before host/PWA interop can be measured. Browser PWA, Android, iOS and all six cross-platform directions, cold start from embedded ZIP, real SI, microphone/camera, protected inner PGP, retry, hangup and system UI remain unverified. No formal shell QA is claimed.
