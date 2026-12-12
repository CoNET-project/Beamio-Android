#!/bin/bash
# Optional helper: install Android NDK 27.3.13750724 into ANDROID_HOME.
# Production builds expect the NDK already present; this script is for bootstrap only.
set -euo pipefail
NDK_PKG="ndk;27.3.13750724"
ANDROID_HOME=${ANDROID_HOME:-"$HOME/Library/Android/sdk"}
if ! SDKMANAGER=$(command -v sdkmanager); then
  echo "INSTALL_FAIL sdkmanager not found in PATH" >&2
  exit 1
fi
echo "Installing $NDK_PKG into $ANDROID_HOME via $SDKMANAGER"
yes | "$SDKMANAGER" --licenses >/dev/null 2>&1 || true
printf 'y\ny\ny\ny\ny\ny\ny\ny\ny\ny\n' | "$SDKMANAGER" "$NDK_PKG"
if [[ -f "$ANDROID_HOME/ndk/27.3.13750724/source.properties" ]]; then
  cat "$ANDROID_HOME/ndk/27.3.13750724/source.properties"
  echo "INSTALL_OK"
else
  echo "INSTALL_FAILED" >&2
  exit 1
fi
