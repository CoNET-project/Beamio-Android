# libopus Android NDK recipe (`native/opus`)

Builds `libbeamio_opus.so` for `arm64-v8a`, `armeabi-v7a`, and `x86_64` from
upstream Opus **1.6.1**. Entry script: `scripts/build-android.sh` (run after the
recipe commit; see first-build protocol). Locked digests and tool versions:
`docs/dependency-lock.md`.

## Reproducible byte-identical builds

A rebuild matches the pinned `jniLibs` digests in `expected-libbeamio-opus.sha256`
only when **all** of the following hold:

1. **Post-link strip order** — after linking, run `llvm-strip --strip-debug`, then
   `llvm-objcopy --remove-section=.comment` (same order as `scripts/build-android.sh`).
   Skipping either step, or reversing them, changes the ELF bytes.
2. **`ANDROID_API=24`** — CMake/`ANDROID_PLATFORM=android-24`. Other API levels
   change sysroot and object layout.
3. **`SOURCE_DATE_EPOCH=1768348800`** — default in the entry script and
   `CMakeLists.txt` when unset. This freezes embedded timestamps / map prefixes so
   three ABIs and later rebuilds stay byte-stable. Any other epoch produces a
   different `.so` digest even with the same sources and flags.
4. **Ninja 1.10.2** from Android SDK CMake **3.22.1** only
   (`$ANDROID_SDK_ROOT/cmake/3.22.1/bin/ninja`). There is **no** fallback to
   CMake 3.18.1 ninja, PATH `ninja`, or Unix Makefiles.

Also required: Android NDK **27.3.13750724**, Opus tarball SHA-256
`6ffcb593207be92584df15b32466ed64bbec99109f007c82205f0194572411a1`, and the
in-repo `vectors/opus-params.json` digest
`8b6cb24e6bfa74f8eb3d9912e94929b2efac1fdd2dcb9b6017b9aba053df6d4a`.

## Environment variables

| Variable | Semantics |
|---|---|
| `ANDROID_SDK_ROOT` or `ANDROID_HOME` | **Directory** — Android SDK root (required). Must contain `cmake/3.22.1/bin/ninja` and `ndk/27.3.13750724`. |
| `ANDROID_NDK_ROOT` | Optional **directory** override; must still be NDK `27.3.13750724`. |
| `BEAMIO_OPUS_TARBALL_CACHE` or `OPUS_TARBALL` | **File path** to a verified `opus-1.6.1.tar.gz` (not a directory). Preferred. |
| unset tarball vars | Entry script may download into `native/opus/.cache/opus-1.6.1.tar.gz` and verify the SHA; if download tools are unavailable, the build fails and asks for `BEAMIO_OPUS_TARBALL_CACHE`. |
| params JSON | Fixed to in-repo `vectors/opus-params.json`; `--commit <rev>` reads that path from the selected commit. |

Do not hard-code machine-local absolute paths into recipe scripts or docs.

## Host-path self-check

`scripts/preflight-checks.sh` fails the build if any tracked file in the whole
repository contains machine-local absolute path markers, unless the hit is
listed in `host-path-allowlist.txt` (path, line, literal, file sha256, reason).
Allowlisted files must keep the registered sha256; a digest mismatch fails the
check. The allowlist file itself is pinned by `host-path-allowlist.sha256` so
registered literals inside the allowlist do not need a circular self-row. The
grep pattern is assembled from fragments inside the script so the checker
source does not embed a contiguous match of those markers.

## Notices

See `NOTICE` and `docs/dependency-lock.md` for third-party registration fields.
