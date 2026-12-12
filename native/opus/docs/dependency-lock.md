# libopus Android NDK dependency lock

Locked tools and source for `native/opus/scripts/build-android.sh`.

| Item | Locked value |
|---|---|
| **libopus** | 1.6.1 |
| Tarball URL | `https://downloads.xiph.org/releases/opus/opus-1.6.1.tar.gz` |
| Tarball SHA-256 | `6ffcb593207be92584df15b32466ed64bbec99109f007c82205f0194572411a1` |
| Git tag peeled commit | `22244de5a79bd1d6d623c32e72bf1954b56235be` |
| COPYING SHA-256 | `01e1167d54a096d123cf6dfbbeb19587278845c6481d2d66d545669846079551` |
| License | BSD-3-Clause (+ patent statements in COPYING) |
| **Android NDK** | `27.3.13750724` (`$ANDROID_SDK_ROOT/ndk/27.3.13750724`) |
| **CMake (Android SDK package)** | `3.22.1` |
| **Ninja** | `1.10.2` at `$ANDROID_SDK_ROOT/cmake/3.22.1/bin/ninja` only |
| Android API | `24` |
| `SOURCE_DATE_EPOCH` | `1768348800` |
| opus-params.json (in-repo) | `native/opus/vectors/opus-params.json` |
| opus-params.json SHA-256 | `8b6cb24e6bfa74f8eb3d9912e94929b2efac1fdd2dcb9b6017b9aba053df6d4a` (voice-v4 r16) |

## Environment

| Variable | Role |
|---|---|
| `ANDROID_SDK_ROOT` or `ANDROID_HOME` | SDK root (required) |
| `ANDROID_NDK_ROOT` | Optional override; must still be NDK `27.3.13750724` |
| `BEAMIO_OPUS_TARBALL_CACHE` or `OPUS_TARBALL` | **File** path to verified `opus-1.6.1.tar.gz` (not a directory; preferred). If unset, the entry script may download into `native/opus/.cache/` and verify the SHA. |
| params JSON | Fixed to in-repo `vectors/opus-params.json`; `--commit <rev>` reads that path from the selected commit |

Byte-identical rebuild conditions (strip order, API 24, `SOURCE_DATE_EPOCH`, Ninja 1.10.2): see `../README.md` § Reproducible byte-identical builds.

## Generator policy

Build **must** use Ninja `1.10.2` from the pinned CMake package. There is **no** fallback to CMake 3.18.1 ninja, PATH `ninja`, or Unix Makefiles.

## Notices

See `../NOTICE` for third-party registration fields required when wiring into the app.
