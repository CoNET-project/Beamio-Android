# Android host HA r7 against PWA r6: local integration checkpoint

Status: **incomplete; native V4 remains closed**. This checkpoint is Android-host-only. It did not push, publish, build an APK/AAB, install on a device, connect to a live service, or modify PWA, SDK, iOS or SI source.

## Inputs

- Clean starting host tree: `feat/call-v4-android-host` at `60a3dfb5fcd748fce0db5d7fa04a9a980e9042ff`.
- PWA r6: `b042472fa8794d04f9bbb96a51ff38ce9070067f`, `P/READY-r6` matches source HEAD. `P/r6/SHA256SUMS` verifies four simulated bridge traces, including `android-caller.json` and `android-callee.json`.
- PWA host handoff: `docs/VOICE-V4-NATIVE-HANDOFF-R6.md` at that commit.
- Android SDK r4 source `7ca8fe5402cf81c2c1c676a9c1d9b63c86924aa2`; locked local QA AAR SHA256 `ea9e2150c71fecad2057dc500f87f7bdb3fb0fff67a47f758eb9cbc90fba21f0` (`network.conet:chat:0.2.34-v4-ha-r4`). Lock gate passed.
- Authoritative contract r4: `beamio-chat-sdk` `cf159d7df9a3d4f571090b473bcac77dad4a53c5`, §7. R6 proposed commands are not yet in the authoritative contract.

## R6 / §7 integration ledger

| Requirement | Current host evidence | Running path |
| --- | --- | --- |
| R6 §7.1 `voiceV4CreateOffer` | `VoiceV4CallerOffer` prepares two SDK-owned PGP channels, signs both `auth` records and the complete offer with the native account signer, independently revalidates the result, opens a CSPRNG-generation caller ledger and returns `{offer}`. Failure and reload forget the local sids. Trusted `BeamioShell` command and no-key gate are registered. | **Closed.** The V4 runtime-ready account is never set by production code, so the command refuses with `runtime_unavailable`. No offer is sent. |
| R6 §7.1 `voiceV4DecryptInner` | Host parses OpenPGP recipient key ID and matches exactly one retained caller sid before SDK `voiceEphemeralDecryptInner`. The ACK carries the bound generation and plaintext only to the trusted reply channel, with no logging or persistence. Reload/stale generation fails closed. | **Closed** until a live caller ledger exists. Outer-envelope signer authentication remains the PWA's required precondition. |
| r4 §7.1 callee `voiceV4AcceptReady` | Existing `VoiceV4CalleeAccept` signs and verifies complete accept/two auth/four pay, retains one result per generation and clears only its own sid on failure. | **Not connected** to a production Answer/Resume route. |
| r4 §7.1 caller `voiceV4AcceptReceived` | Existing ledger re-verifies the retained original offer and complete accept/pay before `verified_accept`. | **Not reached** because no runtime-ready caller ledger can be opened. |
| r4 §7.2 `incomingCallUnlockRequest`, Shown, `voiceV4ResumeAnswer` and cold start | Existing generation gate and V3 unlock utility are isolated components. | **Not connected.** No V4 answer intent, cold-launch delivery, restored generation or SDK authorization is bound to the original V4 offer. Resume returns `runtime_unavailable`. |
| §3/§5 four HTTP/SSE channels and CVC2 media | Existing codec, relay wire, cancellable SSE, ready gate and 25-second dual-staleness components have unit/loopback coverage from r6. | **Not orchestrated** into four listeners, first-ready delivery, media capture/playout, migration or reconnect. This turn did not run the original SI handler. |
| §7.3 Telecom, authenticated end, `voiceV4Terminal` | Incoming V4 payload is checked before Telecom and then refused; outgoing V4 prepared UI is closed. No V4 Telecom row is left `RINGING`. | **Not connected.** No V4 active/terminal effect or per-call cleanup can be claimed. |
| `voiceV4NativeReady` | No emission path was added. | **Not emitted.** SDK hello, command tests and simulated P traces cannot establish an operational four-channel runtime. |

## Verification

- Offline `:app:testReleaseUnitTest -PchatSdkNativeKey=true -PchatSdkLocalRepo=<task Maven>` with the delegated freeze record variables: **116 suites, 747 tests, 0 failures, 0 errors, 9 skipped**. Previous HA r6 baseline: 115 suites, 744 tests, 0 failures, 0 errors, 9 skipped.
- New JVM tests cover whole-offer signing/revalidation, failure cleanup of exactly the two local caller sids, and selecting each of the two OpenPGP recipient sids from the contract's cross-language fixtures. They do not exercise a live WebView or native SDK private key.
- PWA r6 specimen manifest: **4/4 SHA256 passed**. The specimens are simulated traces and do not prove a host bridge or SI round trip.
- `git diff --check` passed. Added source has no WebSocket connection, Upgrade or URL. No new dependency was added; full artifact and abnormal runtime WebSocket acceptance remains untested because no package or V4 runtime was produced.

## Interface-seat additions needed

The authoritative r4 §7.1–7.2 does not name `voiceV4CreateOffer` or `voiceV4DecryptInner`. Add the exact two command/ACK shapes, host ownership of the complete signed offer and generation, OpenPGP key-ID sid selection, no private-key export, and generation-scoped cancel/reload/late-success cleanup from the four numbered R6 handoff paragraphs. Also specify Android cold-launch delivery of `{callId,sessionId,eoa,generation,remainingMs,phase}` and how the surviving answer intent is rebound before `voiceV4ResumeAnswer`. These are proposed contract changes, not an implemented runtime claim.

The PWA r6 source is a local candidate. Its production code now calls these two proposed commands and `voiceV4ResumeAnswer`, but the host work remains blocked by its own V4 transport, Telecom and cold-start integration. The shell's currently embedded PWA is version `0.53.75`, not the r6 candidate; formal shell QA additionally waits for the published PWA prerequisite.
