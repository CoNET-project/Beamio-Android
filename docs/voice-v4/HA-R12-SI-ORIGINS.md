# Android Voice V4 SI origin review

The Android V4 host at the start of the review built HTTP URLs from roster IPs and already disabled redirects in its own V4 POST and SSE helpers. The shared SDK POST and mailbox SSE and the host's legacy voice POST and SSE relied on platform redirect defaults. Those paths are involved in cold-start mailbox reception, indexed offer recovery or voice fallback.

## Boundary

Only HTTPS to a parsed `*.conet.network` origin is eligible. A node label expands under `conet.network`; a qualified DNS host is checked as supplied and canonicalized to lowercase. DNS validation rejects IDNs and their punycode labels, addresses, userinfo, ports, empty or malformed labels and trailing dots. The parsed URL must have its expected path, no extra authority components, and no query or fragment. SI uses `/post`, and the warm probe and route registry use the root. All redirects are disabled. A failed entry may still be retried through a separately selected and validated entry under the existing retry rules.

| Reviewed path | Boundary now applied |
|---|---|
| V4 media, ready/control and detached authenticated end | Host `VoiceV4HttpPort` and `VoiceV4RelayHttp` take the validated entry domain. |
| V4 SSE initial listen and reconnect | The same parsed origin is checked before the connection opens. |
| V4 indexed `voice_offer_fetch` | Cold fetch checks the host before building the request. The network hop uses the same POST guard. |
| FCM mailbox wake, shared mailbox POST/SSE, and legacy indexed offer fetch | SDK `BeamioSiCipherPost` and `BeamioConetChatListenSession` use only validated HTTPS hosts. Old IP-only records can match a previously cached eligible host, otherwise they wait for a roster refresh. |
| Legacy native voice POST/SSE and bridge ciphertext POST | Direct voice callers use the same parsed origin policy; the bridge delegates to the SDK POST. |
| Node discovery, warm probes and the route lookups used on these paths | No redirect. Roster IPs continue to serve as identities for scoring and mailbox exclusions. |

## Local verification

SDK code commit `93ffbfe8c500ffb8174f8e80d098fd7766b7d2fa`, local AAR `0.2.35-v4-ha-origin` SHA256 `ae69b53c1ce8f8c1632612a8a5a64658ac366014a453e46ddd76dd576f98fbc3`. The host lock is `ec0bc838530aca0bdd59a765188a45776e9ce228`; the host changes and tests are `c288c143ecbae774ad0e7fa5d79c86fdeeba5b72` and `47833f159da6a9d7d1a52a0aedcdf8c81a3d158b`.

The SDK exercises route input, parsed authority and the shared connection setup, including 301, 302, 303, 307 and 308. The host drives its real POST, listening and cold-fetch entry points. Invalid hosts are rejected before any connection. A separate loopback destination sees zero requests after a redirect. Same-origin redirects are also refused. The positive conference flow uses a source snapshot of PWA r9 `9922ee1e0c5516e22647202971322bc52c13fba9` and the original SI functions. Test adapters map only approved URLs to loopback. The PWA worktree advanced during the review; the final run used the pinned snapshot. No production DNS, certificate, device, external endpoint or installed PWA was exercised.

The full SDK run had 420 suites and 3,103 tests, with 3,093 passed, 10 skipped, and zero failures. The full host run had 120 suites and 758 tests, with 749 passed, 9 skipped, and zero failures. The r9 loopback exercised both Android roles, the three termination entry points and the 25-second watchdog. [Sanitized evidence](evidence/ha-r12/manifest.json) pins both source snapshots and the test reports.

Reproduce SDK with `./gradlew --offline :chat:testDebugUnitTest :chat:assembleDebug -PchatArtifactSuffix=v4-ha-origin --no-daemon`. Reproduce host with the two-listener r9 setup in [HA-R11](HA-R11-INTEGRATION.md), the local SDK Maven path and `./gradlew --offline :app:testReleaseUnitTest --rerun -PchatSdkNativeKey=true -PchatSdkLocalRepo=<local SDK Maven> --no-daemon`.
