# Android Voice V4 runtime loopback with PWA source r7

This record supersedes the Android runtime status in [HA-R8-INTEGRATION.md](HA-R8-INTEGRATION.md). The branches are local.

## Inputs

| Input | Identity |
|---|---|
| Wire and native bridge contract | `beamio-chat-sdk` commit `377aeffef04288dc8d5d0a964e1f86abcd7b336c`, contract SHA256 `117785a0f2ed318b970c7b93ff98d8e45ad87f17166f9ef8d68d44e952954f03`, manifest SHA256 `40de227917770da59b59ee382ae18cb536ab71e5ad06db212126364c7dd41073` |
| Read-only PWA | `READY-r7` commit `5ab0d899e0f1226d6f888c9a7433d763f94c2c18`, sample manifest SHA256 `16f471346ddc82059eac8bab451b363bbbb1f29f207e9dfb7316496567109578`; 5/5 files verified |
| Android SDK | `500c6b6e6705250ed9be15227d02c1785c4e1ef5`, locked `0.2.35-v4-ha-r5`, AAR SHA256 `635cddba66fee24f97c784f240613cfc5eaee6203bbf8458e0990c01bfa37879`; previous offline result: 3099 tests, 0 failures, 10 skipped |
| Local SI | Original `src/util/voiceForward.ts`, SHA256 `0c3c60235273afdf333457803afe13d6027fef86b0540fdf2db9be60fd2fa404` |

## Running paths and evidence

| Contract | Host path and observed evidence |
|---|---|
| §3 and §7.1 caller | The trusted BeamioShell builds the signed offer with SDK-held keys, retains the original and passes the offer back for PWA delivery. The outgoing system call and received accept must match that original. The PWA r7 source independently verifies the offer and accept, and sends the protected callback through the host's temporary-key decryption and accept admission. |
| §5 and §7.2 callee | The cold in-process inbox accepts only SDK-originated verified offers. The original Telecom Answer is retained in memory and is required before incomingCallBind. Serial WebMessage dispatch gives each request a matching `reqId` and `generation` on successful `passcodeUnlock` or `nativeIdentityCheck`. The two loopback calls cover both variants, including stale ACK rejection. Only a successful same-generation resume plus SDK authorize permits signing ev/eV and four pays. `voiceV4AcceptReady` is emitted after the resume ACK is posted. |
| §3 transports | Actual host HTTP/SSE and two-layer entry/relay OpenPGP run against an isolated local wrapper calling the original SI listen and CVC2 handlers. Both own listens and both peer ready frames precede active. The SDK's sid-bound decoder gates audio and video. The Android entry attaches AudioRecord/AudioTrack and the existing camera, with PWA-compatible BPCM/BJPG media. Hardware routing and sound were outside the JVM run. |
| §5 and §7.3 terminal | The PWA hangup command produces signed CVC2, and the receiving host emits the authenticated terminal without waiting for the watchdog. The second call takes the dual-condition 25 s fallback. Each terminal releases the affected host call and its two sids, with another SDK sid checked for survival. A Telecom End button without a PWA hangup ACK times out locally without sending a competing end. |
| §7.3 readiness | `voiceV4NativeReady` is observed on the real host session and consumed by both loaded PWA controllers in the loopback. The installed Activity path also requires a trusted WebView and a capability in the PWA manifest bound to the actual ZIP SHA256. The current embedded 0.53.75 ZIP does not qualify. PWA r6 and r7 have the same source version, so that version cannot identify the new bridge. |

The native PWA controller test runs the source in Node and uses JSON lines for the Android WebMessage boundary. A separate mixed test uses the actual PWA browser Worker as the other peer, once in each role. Both directions pass audio and video through original SI HTTP/SSE with two real OpenPGP layers. Each side produces a signed end in one of the mixed directions. The native-controller run also exercises the real scheduled 25 s dual-condition watchdog and stale-generation unlock ACK.

Both tests sign and encrypt the offer and callback envelopes and verify them with the intended receiving keys. Delivery of those envelope bytes is local to the fixture. The production chat mailbox service, Firebase delivery, WebView's process and Android Keystore are outside the run. The fixture uses the SDK admission, passcode cryptography, temporary PGP, accept/pay verification and transport in the JVM, with in-memory account custody and simulated system Answer/End and audio/video devices.

## Reproduce

Run `scripts/voice-v4-si-local.cjs` twice, with `CONET_SI_ROOT` set to the original SI worktree. Use `V4_SI_ROUTE_PGP=1` for the paired PWA run. Use `V4_SI_FIXED_NOW=1796256002000` for the older frozen-vector run on a separate listener. Each server reports its loopback port. Set the two ports as `V4_SI_PGP_TEST_PORT` and `V4_SI_TEST_PORT`, and set `V4_SI_RELAY_ID` to the encrypted server's reported route. Set `V4_PWA_ROOT` to the read-only r7 tree. Run `./gradlew --offline :app:testReleaseUnitTest -PchatSdkNativeKey=true -PchatSdkLocalRepo=<local SDK Maven> --no-daemon` with the existing Android freeze environment. [Test evidence](evidence/ha-r9/manifest.json) records the build and selected suites.

Tested host commit `94323a83454f9a30795ee8ea42cf141e7dd1bf46` passed 120 suites and 755 tests, with 0 failures, 0 errors and 9 skips. Both PWA paired tests and the original SI component test ran. The scheduled dual loss event arrived after 25,143 ms of real elapsed time. The encrypted SI wrapper refused a single-layer packet and rejected an HTTP Upgrade probe.

## PWA handoff still needed

- [Superseded: the V4 switch is removed; this bit no longer gates the readiness path.] Bind `voice.v4.native-answer-generation` to the release-approved PWA ZIP in the existing verified manifest. It authorizes the Activity readiness path without reusing an r6 version number as evidence. The old ZIP and release ordering are kept under the existing PWA freeze process.
- The r7 `nativeCallHangup` listener currently calls UI cleanup directly. It must route the active V4 call through the same `takeHangup` / `voiceV4Hangup` path as the page's End button. Without that command, an Android native End can only invoke the local fallback.
- The r7 caller uses ordinary chat send. The local API source requires the SI node signature for `/voiceCallPush`, so the old PWA helper that signs as the user is incompatible with that source. The existing SI `voice_offer_store` invokes an opaque voice wake from the receiving mailbox on `push:1`. Confirm the ordinary send wake or decide with the interface owner how to use the existing mailbox route once without duplicating offer delivery. Android opens the SDK mailbox on the existing voice notification and derives the call from the verified inbound offer.

No device install, packaging for install, publish, remote push, production access or SI source change was performed. The new HTTP transports do not follow redirects and require an advertised SSE type. The local encrypted relay rejects an Upgrade probe with HTTP 400. Source checks found no WebSocket connect or Upgrade acceptance in the changed V4 paths. The offline SI dependency inventory found `ethers@6.17.0 → ws@8.21.0` and an invalid overridden `eth-crypto → ethers@6.16.0 → ws@8.17.1`. These existing installations were untouched. The original full SI service and complete device retry paths remain outside that reachability evidence.
