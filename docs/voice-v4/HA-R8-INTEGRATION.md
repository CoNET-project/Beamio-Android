# Android V4 r8 local integration ledger

## Source and package binding

- Read-only interface authority: `beamio-chat-sdk` `377aeffef04288dc8d5d0a964e1f86abcd7b336c`, contract SHA256 `117785a0f2ed318b970c7b93ff98d8e45ad87f17166f9ef8d68d44e952954f03`, manifest SHA256 `40de227917770da59b59ee382ae18cb536ab71e5ad06db212126364c7dd41073`.
- Read-only PWA: `b042472fa8794d04f9bbb96a51ff38ce9070067f`. The shell still embeds `0.53.75`; no PWA source was changed.
- Local SDK source record `500c6b6e6705250ed9be15227d02c1785c4e1ef5`, clean build code commit `1461485bc6e413e3967b53d120e6af321860d056`, tree `7e105e020dca52514ac5a328dfa39ba27e737b18`; `0.2.35-v4-ha-r5` AAR SHA256 `635cddba66fee24f97c784f240613cfc5eaee6203bbf8458e0990c01bfa37879`. The build-time git tree manifest SHA256 is `6e8256c722d7449fa9330c1e0a7b409f5fcb48b205cf19d9c9d86fc658de1c16`.

## Implemented in this segment

The host lock now requires that exact local AAR. `VoiceV4ChannelState` decodes SI SSE B only through SDK `VoiceV4RelaySession`, which binds the two receive sids to the independently verified original offer and complete accept/pay set. `VoiceV4CallRuntime` coordinates both paid listeners, two signed ready frames, 64-position receive admission, bidirectional CVC2 media, authenticated end, and dual-condition 25-second loss. `VoiceV4HttpPort` maps its transport to the original SI v:3 listen and HTTP/SSE, route PGP, strict `{ok:true}` post receipts, fresh nonces and candidate probing. The two-direction in-memory port test substitutes system UI, audio devices, route PGP and SI; no native running path is asserted from that test alone.

The runtime is not yet attached to MainActivity/Telecom, cold-start answer, callback, real audio or the PWA event bridge. `voiceV4NativeReady` remains **not emitted**. Production V4 calls continue to fail closed. The local HTTP/SSE SI loopback and PWA r6 controller driving remain pending; this receipt must not be used as an end-to-end acceptance.
