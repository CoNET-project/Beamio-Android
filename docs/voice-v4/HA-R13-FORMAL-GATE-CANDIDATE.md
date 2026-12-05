# Android Voice V4 formal binding candidate (local only)

## Scope and status

Base: `320728fe18757109251429f73578d9f01df969c0`. This increment changes only
the Android host worktree. The existing 0.53.75 ZIP, PWA lock, SDK lock, freeze
manifest, approval records, Firebase configuration, and shared freeze checker are
unchanged. It does not produce a release artifact or claim V4 production readiness.

`scripts/voice-v4-formal-binding.py` implements a pure decision with synthetic
inputs and a production CLI. The CLI has no approval override: for a new manifest
it calls the pinned `verify-delegated-freeze.py`, compares that verifier's full
manifest digest and approved ZIP identity with the Android lock and actual ZIP,
then checks the resolved AAR against the formal SDK lock. The old or absent
manifest returns `NO_V4` and leaves the existing shell version gate in control.
An invalid new manifest returns a refusal and never falls back to old semantics.

The same Gradle verdict supplies release/store BuildConfig capability fields.
The package tasks recheck it, reject QA SDK locks and test properties, and retain
the existing AAR hash and PWA version gates. The direct BuildConfig generators
get empty capability fields when the SDK lock is QA or test inputs are present.
Independent review of the local candidate is pending.

## Shared checker handoff (separate owner)

Current delegated manifest interface: the exact 10-key set in
`scripts/verify-delegated-freeze.py:84,303`; an added field is refused. Its
`approval.txt` and `binding.json` already bind the complete manifest SHA256, and
the verifier returns that digest plus approved ZIP SHA256 and version. No current
approval or lock should be rewritten for this candidate.

Proposed new interface: explicit `schema: "beamio-pwa-freeze-v2"` and required
`capabilities` array, in addition to the 10 legacy fields. The old exact set
no longer means V4 off (J21: V4 is always on; the bit is not a V4 switch). The new exact set validates types, duplicates,
size and the exact `voice.v4.native-answer-generation` name. Unknown schema and
malformed v2 must be refused without legacy retry. The existing approval and
binding digest chain must cover the entire new manifest bytes; update the
reviewed shared verifier and all affected script pins only in its owner's change.
The schema name is a candidate for that owner's interface review.

Until this shared change is independently reviewed and pinned, the current
verifier rejects every new v2 manifest. A synthetic positive result in this
worktree proves the local binding logic only.

## Local evidence and remaining gates

- Synthetic test before implementation: RC1, missing decision module.
- Synthetic test after implementation: `python3 -I scripts/test-voice-v4-formal-binding.py`
  RC0, 12 tests. Inputs and approvals are generated in memory or temporary
  directories; no real approval or production lock is used.
- Current legacy manifest and embedded ZIP parse: RC0; capabilities empty.
- `git diff --check`: RC0.
- Gradle 9.4.1 with JDK 21 configured the project offline. With the approved
  legacy 0.53.75 freeze and the pinned local QA Maven input, Gradle executed both
  BuildConfig generators and emitted empty capability and ZIP SHA256 fields for
  release and store.
- The direct formal verification passed the AAR hash check for
  `0.2.35-v4-ha-origin`
  (`ae69b53c1ce8f8c1632612a8a5a64658ac366014a453e46ddd76dd576f98fbc3`),
  then returned exit 1 with `formal release/store packaging requires chat_sdk_qa=false`.
- Separate dry runs for `assembleRelease`, `bundleRelease`, `assembleStore`
  and `bundleStore` each returned exit 0 and included `verifyVoiceV4FormalBinding`.

## Packaging task graph follow-up

The baseline `f57bf844b81ff66c7a212b35490b44a631ffb194` returned exit 0
for each of the four dry runs when `verifyVoiceV4FormalBinding` was excluded.
The graph still included the corresponding package task.

The updated graph requires the formal verification, BuildConfig generator,
merged-assets producer, and existing SDK and PWA gates. The formal verification
runs after BuildConfig generation when a package is requested. Each package and
bundle signing task also checks the fresh formal decision, the generated constants,
and the unique locked ZIP from the AGP assets input before its own actions.

All four ordinary dry runs returned exit 0 with the generator, formal verifier,
and package task in that order. Excluding the formal verification returned exit 1
during graph validation in each case. Separate exclusion probes for the release
generator, asset merge, and legacy PWA verification also returned exit 1.
Generating or reusing both BuildConfig outputs and merging both asset sets
passed with the legacy 0.53.75 freeze and the QA AAR. Both variants contained
one merged ZIP with the locked SHA256 and empty V4 fields. The direct formal
verification still refused the QA AAR after its digest matched the SDK lock.

## APK and AAB terminal inputs

The APK package task now requires its compression producer and checks the assets
directory that AGP passes to that task. The AAB signing task requires the bundle
package producer and checks the intermediate bundle that AGP passes to the signer.
Both terminal tasks check the consumed bytes before writing and disable
up-to-date and build-cache reuse. The candidate uses the typed AGP 9.2.1
task inputs and a pinned read-only verifier.

The four producer-excluded dry runs on `69bcabcdfc6aec33b103fbbb969454d8555eb5ae`
returned exit 0 and included the terminal packaging or signing task. The revised
ordinary dry runs returned exit 0 in all four cases and listed each producer
before its consumer. The four corresponding exclusion probes returned exit 1
before any terminal task ran.

The terminal verifier passed eight isolated fixture tests, including an approved
source ZIP paired with stale APK compressed assets or a stale unsigned AAB.
The unchanged source asset gate passed in both stale fixtures, and the terminal
verifier refused both inputs. Both real release and store compression tasks
produced the single locked 0.53.75 ZIP in the expected AGP wrapper. The candidate
did not execute APK packaging, intermediary AAB creation, or bundle signing.

Independent review should reproduce the Gradle cases and check mixed tasks,
input replacement and stale-cache behavior. After the
shared checker lands, repeat the synthetic matrix against its real candidate
interface. Actual formally published AAR, website release registration, shared
ZIP, APK/AAB single-ZIP inspection and device FCM/Telecom/WebView acceptance
remain separate release gates.
