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
# Nothing is vendored in this repository: build tools come from the
# Mac's shared locations (Android Studio's JDK, the common Gradle
# wrapper cache under ~/.gradle, or a shared Gradle under ~/.local),
# and every library dependency is downloaded at build time.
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
# Build tools are the Mac's shared ones — nothing is downloaded into
# this project. JDK: $JAVA_HOME, else Android Studio's bundled JBR,
# else a JDK registered with macOS (java_home).
if [ -z "${JAVA_HOME:-}" ] && [ -d "/Applications/Android Studio.app/Contents/jbr/Contents/Home" ]; then
  export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
fi
if [ -z "${JAVA_HOME:-}" ] && [ -x /usr/libexec/java_home ]; then
  JAVA_HOME="$(/usr/libexec/java_home -v 21 2>/dev/null || /usr/libexec/java_home -v 17 2>/dev/null || true)"
  if [ -n "$JAVA_HOME" ]; then export JAVA_HOME; fi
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
# Resolution order — every location is Mac-common, none is inside this
# project:
#   1. ./gradlew (its distributions live in the shared ~/.gradle cache)
#   2. $GRADLE_HOME when set
#   3. the newest compatible Gradle already present in the shared
#      locations (~/.local/gradle installs and the ~/.gradle wrapper
#      cache). Compatible with this project's AGP means 8.x, >= 8.9.
#   4. a gradle on PATH (e.g. Homebrew), when its version is compatible
#   5. a shared install under ~/.local/gradle — the version below is
#      downloaded once, there, and reused by every project on this Mac.
GRADLE_VERSION="8.10.2"
GRADLE=""
if [ -f "gradle/wrapper/gradle-wrapper.jar" ] && [ -x "./gradlew" ]; then
  GRADLE="./gradlew"
elif [ -n "${GRADLE_HOME:-}" ] && [ -x "${GRADLE_HOME}/bin/gradle" ]; then
  GRADLE="${GRADLE_HOME}/bin/gradle"
else
  best=""
  best_path=""
  for d in "$HOME"/.local/gradle/gradle-8.* "$HOME"/.gradle/wrapper/dists/gradle-8.*-bin/*/gradle-8.*; do
    [ -x "$d/bin/gradle" ] || continue
    v="${d##*gradle-}"
    minor="${v#8.}"
    minor="${minor%%.*}"
    case "$minor" in '' | *[!0-9]*) continue ;; esac
    [ "$minor" -ge 9 ] || continue
    if [ -z "$best" ] || [ "$(printf '%s\n%s\n' "$best" "$v" | sort -t. -k1,1n -k2,2n -k3,3n | tail -1)" = "$v" ]; then
      best="$v"
      best_path="$d/bin/gradle"
    fi
  done
  if [ -n "$best_path" ]; then
    GRADLE="$best_path"
  fi
  if [ -z "$GRADLE" ] && command -v gradle >/dev/null 2>&1; then
    pv="$(gradle --version 2>/dev/null | awk '/^Gradle / {print $2; exit}')"
    case "$pv" in
      8.9* | 8.1[0-9]* | 8.[2-9][0-9]*) GRADLE="gradle" ;;
    esac
  fi
  if [ -z "$GRADLE" ]; then
    SHARED_GRADLE="$HOME/.local/gradle/gradle-${GRADLE_VERSION}"
    if [ ! -x "${SHARED_GRADLE}/bin/gradle" ]; then
      echo "Downloading Gradle ${GRADLE_VERSION} into the shared location ${SHARED_GRADLE} (first run only)…"
      mkdir -p "$HOME/.local/gradle"
      TMPZIP="$HOME/.local/gradle/.gradle-${GRADLE_VERSION}-bin.zip.tmp"
      curl -fL --retry 3 -o "$TMPZIP" \
        "https://services.gradle.org/distributions/gradle-${GRADLE_VERSION}-bin.zip"
      unzip -q -o "$TMPZIP" -d "$HOME/.local/gradle"
      rm -f "$TMPZIP"
    fi
    GRADLE="${SHARED_GRADLE}/bin/gradle"
  fi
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
