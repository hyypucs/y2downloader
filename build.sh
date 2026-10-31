#!/usr/bin/env bash
#
# Y2 Downloader build script.
#
#   ./build.sh debug              Debug build
#   ./build.sh release            Release build (signed when the signing
#                                 environment variables are set)
#   ./build.sh release --install  Release build, then install to a device
#   ./build.sh debug --install    Debug build, then install to a device
#
# Nothing is vendored in this repository: the Gradle distribution (when
# neither ./gradlew nor a system gradle is available) and every library
# dependency are downloaded at build time.
#
set -euo pipefail
cd "$(dirname "$0")"

VARIANT="${1:-debug}"
INSTALL=0
for arg in "$@"; do
  if [ "$arg" = "--install" ]; then INSTALL=1; fi
done
case "$VARIANT" in
  debug | release) ;;
  *)
    echo "usage: ./build.sh [debug|release] [--install]" >&2
    exit 2
    ;;
esac

# --- toolchain -------------------------------------------------------------
# Prefer Android Studio's bundled JDK when JAVA_HOME is not set.
if [ -z "${JAVA_HOME:-}" ] && [ -d "/Applications/Android Studio.app/Contents/jbr/Contents/Home" ]; then
  export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
fi
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"

# Optional local signing env (gitignored): KEYSTORE_PATH / STORE_PASS /
# KEY_PASS / KEY_ALIAS or the Y2_* / S_* families. The shell environment
# works too — build.gradle.kts reads the variables directly.
if [ -f "./signing.env" ]; then
  set -a
  # shellcheck disable=SC1091
  . ./signing.env
  set +a
fi

# --- gradle ----------------------------------------------------------------
GRADLE_VERSION="8.9"
if [ -f "gradle/wrapper/gradle-wrapper.jar" ] && [ -x "./gradlew" ]; then
  GRADLE="./gradlew"
elif command -v gradle >/dev/null 2>&1; then
  GRADLE="gradle"
else
  GRADLE_HOME=".tools/gradle-${GRADLE_VERSION}"
  if [ ! -x "${GRADLE_HOME}/bin/gradle" ]; then
    echo "Downloading Gradle ${GRADLE_VERSION} (first run only)…"
    mkdir -p .tools
    curl -fL --retry 3 -o ".tools/gradle-${GRADLE_VERSION}-bin.zip" \
      "https://services.gradle.org/distributions/gradle-${GRADLE_VERSION}-bin.zip"
    unzip -q -o ".tools/gradle-${GRADLE_VERSION}-bin.zip" -d .tools
    mv ".tools/gradle-${GRADLE_VERSION}" "${GRADLE_HOME}" 2>/dev/null || true
    rm -f ".tools/gradle-${GRADLE_VERSION}-bin.zip"
  fi
  GRADLE="${GRADLE_HOME}/bin/gradle"
fi

# --- build -----------------------------------------------------------------
if [ "$VARIANT" = "debug" ]; then
  TASK=":app:assembleDebug"
  APK_GLOB="app/build/outputs/apk/debug/app-debug.apk"
else
  TASK=":app:assembleRelease"
  APK_GLOB="app/build/outputs/apk/release/app-release*.apk"
fi

echo "Building ${VARIANT} with ${GRADLE} …"
"$GRADLE" "$TASK"

# shellcheck disable=SC2086
APK="$(ls -t $APK_GLOB 2>/dev/null | head -1 || true)"
if [ -z "$APK" ]; then
  echo "Build finished but no APK found under app/build/outputs/apk/${VARIANT}/" >&2
  exit 1
fi
echo "APK: $APK"

# --- install ---------------------------------------------------------------
if [ "$INSTALL" = "1" ]; then
  ADB="${ANDROID_HOME}/platform-tools/adb"
  [ -x "$ADB" ] || ADB="$(command -v adb || true)"
  if [ -z "${ADB:-}" ]; then
    echo "adb not found (looked in \$ANDROID_HOME/platform-tools and PATH)" >&2
    exit 1
  fi
  TARGET_DEVICE="${ANDROID_SERIAL:-}"
  if [ -z "$TARGET_DEVICE" ]; then
    DEVICES=($("$ADB" devices | awk 'NR>1 && $2=="device" {print $1}'))
    if [ ${#DEVICES[@]} -eq 0 ]; then
      echo "No device/emulator connected. Connect one and re-run with --install." >&2
      exit 1
    elif [ ${#DEVICES[@]} -gt 1 ]; then
      # If multiple devices, prefer physical device or default to first
      TARGET_DEVICE="${DEVICES[0]}"
      echo "Multiple devices found (${DEVICES[*]}). Using target device: $TARGET_DEVICE (or set ANDROID_SERIAL)"
    else
      TARGET_DEVICE="${DEVICES[0]}"
    fi
  fi
  echo "Installing $APK to device $TARGET_DEVICE …"
  "$ADB" -s "$TARGET_DEVICE" install -r "$APK"
  echo "Installed."
fi
