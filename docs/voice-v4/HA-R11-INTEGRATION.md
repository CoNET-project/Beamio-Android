# Android Voice V4 integration with PWA source r9

This receipt updates the terminal ordering in [HA-R10](HA-R10-INTEGRATION.md). The Android reference is `feat/call-v4-android-host`. PWA r9 was used read-only at `9922ee1e0c5516e22647202971322bc52c13fba9`, with all nine r9 sample files verified. The earlier bridge and offer-store format is unchanged.

The runtime fix is `6fd878151963925d014e11a70d2133aa2e2025cf`. The paused relay tests and r9 bridge fixture are `bfbae1b24290540d426513627d4e7b1f496b9dbe` and `096e60e5b26ac079da2d8c7ce8bb99d19795bc0e`.

## Contract coverage

| Contract | Evidence |
|---|---|
| §3 and §7.1 | The Android caller signs and retains the offer. Actual r9 submits one `voice_offer_store(push:1)` to the original SI mailbox, and the caller independently verifies the protected accept against the retained offer. |
| §5 and §7.2 | The Android callee fetches the original user-PGP envelope from the SI index using the wake handles. The in-process system Answer survives WebView startup. Same-generation passcode / identity approval and `voiceV4ResumeAnswer` precede `voiceV4AcceptReady` and the four pay proofs. |
| §3 transport | Android exchanges bidirectional audio/video with Android and with the real r9 browser Worker in both directions through the original paid `voice_listen v:3` and CVC2 HTTP/SSE handlers. The SDK decoder retains the 64-frame window and the 60/5-second control time bounds. |
| §5 and §7.3 local end | The first local intent stops runtime media admission immediately. On the Android device thread, the host stops microphone and playback, invalidates any pending camera start and disconnects the call's Telecom connection. Telecom owns the V4 audio route. The system End does this before sending `nativeCallHangup` to the page. r9 closes the page before posting the same-generation `voiceV4Hangup`. If that page command is unavailable, the system path schedules its existing two-second delivery fallback after local stop. |
| §7.3 detached best effort | The first terminal retires the generation. The host forgets the call's own sids and closes its receive transport. An active local End takes one detached route to the peer's audio sid, using the last accepted encrypted path. The terminal worker signs and posts once, independently of local teardown. A peer-authenticated terminal and dual loss never echo an end. |
| §7.3 readiness | `voiceV4NativeReady` is emitted and consumed in the paired loopback. The built Release configuration still targets the existing `0.53.75` ZIP with empty PWA capability fields. Formal embedding needs the PWA release registration and the capability manifest bound to the shared ZIP SHA256. |

## Slow relay evidence

The isolated HTTP fixture pauses an actual two-layer OpenPGP CVC2 POST before handing it to the original SI relay. PWA End and system End each complete the host's three device teardown calls while the signed end POST is withheld. The control POST is then released and accepted by the authenticated peer. The peer-triggered case leaves an Android media POST in flight while the r9 Worker sends its signed end in the other direction. Android closes its device boundaries while that request is still held and sends no echo. The tests require device teardown within 1,000 ms and check the ordering and the held request separately. They also verify SDK sid cleanup while delivery is still pending.

The timestamps measure the actual host session's calls to the microphone/playback, camera, and Telecom boundaries, with device substitutes. The Node/JVM bridges translate WebView messages. Local test adapters implement FCM delivery and Keystore custody using test data. The run does not measure physical device shutdown, actual Google FCM delivery or installed WebView behavior. See [evidence](evidence/ha-r11/manifest.json) for the measured times and suite totals.

| Trigger with the relay held | Microphone / playback | Camera | Telecom |
|---|---:|---:|---:|
| PWA End | 1 ms | 1 ms | 1 ms |
| System End | 1 ms | 1 ms | 1 ms |
| Authenticated peer End with an Android media POST still in flight | 8 ms | 8 ms | 8 ms |

Dual loss took 25,140 ms for the two-host path and 25,070 ms when the r9 Worker stopped without a signed end. The host Release suite had 120 suites and 756 tests (747 passed, 9 skipped, 0 failed). The SDK Debug suite had 419 suites and 3,099 tests (3,089 passed, 10 skipped, 0 failed).

## Reproduce

Use the command and isolation setup from [HA-R10](HA-R10-INTEGRATION.md) with `V4_PWA_ROOT` selecting r9. Run both encrypted and frozen-vector SI listeners, then `./gradlew --offline :app:testReleaseUnitTest -PchatSdkNativeKey=true -PchatSdkLocalRepo=<local SDK Maven> --no-daemon`. The SDK command is `./gradlew --offline :chat:testDebugUnitTest :chat:assembleDebug --no-daemon`. The rebuilt AAR equals the existing host lock. The evidence manifest pins the exact SI sources.

The isolated fixture rejects HTTP Upgrade before establishing a connection and rejects malformed OpenPGP route bodies. The new Android end path is a single ordinary HTTP POST. Existing SI and PWA transitive WebSocket packages remain in their dependency trees. The PWA team's audit is in the r9 handoff's `VERIFICATION.md`. No installation package, device installation, remote push, publication, production access or SI source change was part of this run.
