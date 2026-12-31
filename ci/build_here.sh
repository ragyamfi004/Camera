#!/usr/bin/env bash
# Builds Aniwa on a plain Linux machine, without GitHub. Needs Java 17+, Gradle, and access to
# dl.google.com and repo.maven.apache.org. The app ends up in out/Aniwa.apk.
set -euo pipefail
cd "$(dirname "$0")/.."
export ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
SDK="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
if [ ! -x "$SDK" ]; then
  mkdir -p "$ANDROID_HOME/cmdline-tools"
  curl -fL --retry 3 -o /tmp/tools.zip https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
  rm -rf /tmp/tools && mkdir /tmp/tools && unzip -q /tmp/tools.zip -d /tmp/tools
  mv /tmp/tools/cmdline-tools "$ANDROID_HOME/cmdline-tools/latest"
fi
# sdkmanager does not read HTTPS_PROXY by itself
P=(); if [ -n "${HTTPS_PROXY:-}" ]; then hp="${HTTPS_PROXY#*://}"; hp="${hp%/}"; P=(--proxy=http --proxy_host="${hp%:*}" --proxy_port="${hp##*:}"); fi
(yes || true) | "$SDK" "${P[@]}" --licenses >/dev/null || true
"$SDK" "${P[@]}" "platforms;android-35" "build-tools;34.0.0" "ndk;27.0.12077973" "cmake;3.22.1"
gradle assembleRelease --stacktrace
mkdir -p out && cp app/build/outputs/apk/release/*arm64*.apk out/Aniwa.apk
"$ANDROID_HOME/build-tools/34.0.0/apksigner" verify --print-certs out/Aniwa.apk
ls -la out/Aniwa.apk
