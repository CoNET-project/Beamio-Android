# Android host HA r7 against PWA r6: local integration checkpoint

Status: **incomplete; native V4 remains closed**. This checkpoint is Android-host-only. It did not push, publish, build an APK/AAB, install on a device, connect to a live service, or modify PWA, SDK, iOS or SI source.

## Inputs

- Clean starting host tree: `feat/call-v4-android-host` at `60a3dfb5fcd748fce0db5d7fa04a9a980e9042ff`.
- PWA r6: `b042472fa8794d04f9bbb96a51ff38ce9070067f`, `P/READY-r6` matches source HEAD. `P/r6/SHA256SUMS` verifies four simulated bridge traces, including `android-caller.json` and `android-callee.json`.
- PWA host handoff: `docs/VOICE-V4-NATIVE-HANDOFF-R6.md` at that commit.
- Android SDK r4 source `7ca8fe5402cf81c2c1c676a9c1d9b63c86924aa2`; locked local QA AAR SHA256 `ea9e2150c71fecad2057dc500f87f7bdb3fb0fff67a47f758eb9cbc90fba21f0` (`network.conet:chat:0.2.34-v4-ha-r4`). Lock gate passed.
- The task input named contract r4 `cf159d7df9a3d4f571090b473bcac77dad4a53c5`. A newer local interface-seat r5 commit, `beamio-chat-sdk` `377aeffef04288dc8d5d0a964e1f86abcd7b336c`, was verified during this turn and supersedes its §7 bridge text. The host's read-only `app/src/test/resources/voice-v4/` copy now matches r5 byte for byte: contract SHA256 `117785a0f2ed318b970c7b93ff98d8e45ad87f17166f9ef8d68d44e952954f03`, manifest SHA256 `40de227917770da59b59ee382ae18cb536ab71e5ad06db212126364c7dd41073`. The r5 source generator verified 13 vectors and its manifest; the host copy's manifest passed. The copied generator cannot run in isolation because the host has no Node `ethers` dependency; it was run against the identical source directory in the interface repository, read-only.

## R6 / §7 integration ledger

| Requirement | Current host evidence | Running path |
| --- | --- | --- |
| R6 §7.1 `voiceV4CreateOffer` | `VoiceV4CallerOffer` prepares two SDK-owned PGP channels, signs both `auth` records and the complete offer with the native account signer, independently revalidates the result, opens a CSPRNG-generation caller ledger and returns `{offer}`. Failure and reload forget the local sids. Trusted `BeamioShell` command, no-key gate and per-WebView `reqId` dedupe are registered. | **Closed.** The V4 runtime-ready account is never set by production code, so the command refuses with `runtime_unavailable`. No offer is sent. |
| R6 §7.1 `voiceV4DecryptInner` | Host parses OpenPGP recipient key ID and matches exactly one retained caller sid before SDK `voiceEphemeralDecryptInner`. The ACK carries the bound generation and plaintext only to the trusted reply channel, with no logging or persistence. The host ledger supplies R6 request dedupe because locked SDK r4 generation gate only knows its three original commands. Reload/stale generation fails closed. | **Closed** until a live caller ledger exists. Outer-envelope signer authentication remains the PWA's required precondition. |
| r4 §7.1 callee `voiceV4AcceptReady` | Existing `VoiceV4CalleeAccept` signs and verifies complete accept/two auth/four pay, retains one result per generation and clears only its own sid on failure. | **Not connected** to a production Answer/Resume route. |
| r4 §7.1 caller `voiceV4AcceptReceived` | Existing ledger re-verifies the retained original offer and complete accept/pay before `verified_accept`. | **Not reached** because no runtime-ready caller ledger can be opened. |
| r4 §7.2 `incomingCallUnlockRequest`, Shown, `voiceV4ResumeAnswer` and cold start | Existing generation gate and V3 unlock utility are isolated components. | **Not connected.** No V4 answer intent, cold-launch delivery, restored generation or SDK authorization is bound to the original V4 offer. Resume returns `runtime_unavailable`. |
| §3/§5 four HTTP/SSE channels and CVC2 media | Existing codec, relay wire, cancellable SSE, ready gate and 25-second dual-staleness components have unit/loopback coverage from r6. | **Not orchestrated** into four listeners, first-ready delivery, media capture/playout, migration or reconnect. This turn did not run the original SI handler. |
| §7.3 Telecom, authenticated end, `voiceV4Terminal` | Incoming V4 payload is checked before Telecom and then refused; outgoing V4 prepared UI is closed. No V4 Telecom row is left `RINGING`. | **Not connected.** No V4 active/terminal effect or per-call cleanup can be claimed. |
| `voiceV4NativeReady` | No emission path was added. | **Not emitted.** SDK hello, command tests and simulated P traces cannot establish an operational four-channel runtime. |

## Verification

- Offline `:app:testReleaseUnitTest -PchatSdkNativeKey=true -PchatSdkLocalRepo=<task Maven>` with the delegated freeze record variables: **116 suites, 749 tests, 0 failures, 0 errors, 9 skipped**. Previous HA r6 baseline: 115 suites, 744 tests, 0 failures, 0 errors, 9 skipped.
- New JVM tests cover whole-offer signing/revalidation, failure cleanup of exactly the two local caller sids, selecting each of the two OpenPGP recipient sids from the cross-language fixtures, and selecting the declared sid from the r5 encrypted accept fixture. They do not exercise a live WebView or native SDK private key.
- PWA r6 specimen manifest: **4/4 SHA256 passed**. The specimens are simulated traces and do not prove a host bridge or SI round trip.
- `git diff --check` passed. Added source has no WebSocket connection, Upgrade or URL. The offline `releaseRuntimeClasspath` audit listed no WebSocket package; no dependency was added. Full artifact and abnormal runtime WebSocket acceptance remains untested because no package or V4 runtime was produced.

## Contract and cross-package state

Interface r5 §7 now records the exact two command/ACK shapes, host ownership of the complete signed offer and generation, OpenPGP key-ID sid selection, no private-key export, and generation-scoped cancel/reload/late-success cleanup. It also specifies Android cold-launch delivery from a verified offer plus OS answer intent and local waiting ledger, with current-WebView redelivery before `voiceV4ResumeAnswer`. No additional R6 clause needs interface-seat transcription on the current local evidence. Interface r5 remains a local commit and has not established five-package acceptance.

The PWA r6 source is a local candidate. Its production code now calls these two proposed commands and `voiceV4ResumeAnswer`, but the host work remains blocked by its own V4 transport, Telecom and cold-start integration. The shell's currently embedded PWA is version `0.53.75`, not the r6 candidate; formal shell QA additionally waits for the published PWA prerequisite.
