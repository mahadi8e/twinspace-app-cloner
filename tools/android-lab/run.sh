#!/usr/bin/env bash
set -euo pipefail
# Never target a connected phone. The workflow owns a single disposable AVD.
[[ "${GITHUB_ACTIONS:-}" == true && "${LAB_RUNNER:-}" == github-hosted ]]
export ANDROID_SERIAL=emulator-5554
export ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
export ANDROID_AVD_HOME="$RUNNER_TEMP/twin-avd"
export JAVA_HOME="${JAVA_HOME_21_X64:-$JAVA_HOME}"
mkdir -p "$ANDROID_AVD_HOME"
tools=$(find "$ANDROID_HOME/cmdline-tools" -name sdkmanager -type f | sort -V | tail -1)
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/build-tools/36.0.0:$PATH"
image="system-images;android-36;google_apis_playstore;x86_64"
test -c /dev/kvm
if [[ ! -w /dev/kvm ]]; then
  sudo chgrp "$(id -gn)" /dev/kvm
  sudo chmod g+rw /dev/kvm
fi
# Optional local OCR for cases where the sign-in WebView exposes no UI text.
# Install before the emulator boots. Infrastructure issues cannot turn into a pass.
if ! command -v tesseract >/dev/null; then
  (timeout 50 sudo apt-get -qq update &&
    timeout 50 sudo apt-get -qq install -y --no-install-recommends tesseract-ocr tesseract-ocr-eng) \
    > "$RUNNER_TEMP/ocr-install.log" 2>&1 || echo "Visual fallback unavailable"
fi
echo "Preparing API 36 Google Play system image"
"$tools" --install 'platform-tools' 'emulator' 'build-tools;36.0.0' "$image" > "$RUNNER_TEMP/sdk.log" 2>&1 || {
  tail -c 1500 "$RUNNER_TEMP/sdk.log"
  exit 1
}
shopt -s nullglob
apks=("$1"/*.apk)
[[ ${#apks[@]} == 1 ]]
apk=${apks[0]}
apksigner verify --verbose --print-certs "$apk" > "$RUNNER_TEMP/signer.txt"
# A release from the maintainer's signing key only. This is the public fingerprint.
test "$(awk '/certificate SHA-256 digest:/ {print $NF}' "$RUNNER_TEMP/signer.txt")" = b0e6456f2dec9e4ef1b24f31b7ace73afb6a165129d322abb25a703488f32881
aapt dump badging "$apk" > "$RUNNER_TEMP/apk.info"
grep "^package: name='com.twinspace.cloner' " "$RUNNER_TEMP/apk.info"
sha256sum "$apk"

avd="$ANDROID_AVD_HOME/twin.avd"
"$(dirname "$tools")/avdmanager" create avd --force --name twin --path "$avd" --package "$image" --device pixel_6 <<< no
test -s "$avd/config.ini"
printf 'avd.ini.encoding=UTF-8\npath=%s\ntarget=android-36\n' "$avd" > "$ANDROID_AVD_HOME/twin.ini"
emulator -accel-check
adb start-server
emulator -avd twin -port 5554 -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect -accel on -memory 4096 > "$RUNNER_TEMP/emulator.log" 2>&1 &
pid=$!
trap 'adb emu kill >/dev/null 2>&1 || true; kill "$pid" 2>/dev/null || true' EXIT
for i in {1..100}; do
  if ! kill -0 "$pid" 2>/dev/null; then
    grep -iE 'error|fatal|panic' "$RUNNER_TEMP/emulator.log" | tail -12 || true
    exit 1
  fi
  boot=$(timeout 6 adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)
  [[ "$boot" == 1 ]] && break
  sleep 3
done
[[ "$boot" == 1 && "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
for pkg in com.android.vending com.google.android.gms com.google.android.gsf; do
  adb shell pm path "$pkg" | grep '^package:' >/dev/null || { echo "Required package unavailable: $pkg"; exit 1; }
  adb shell dumpsys package "$pkg" | grep -m1 'versionName=' || true
done
# The engine ships ARM native code. Use only an ABI reported by this AVD.
abis=$(adb shell getprop ro.product.cpu.abilist)
echo "Emulator ABIs: $abis"
[[ "$abis" == *arm64-v8a* ]] || { echo 'Image lacks ARM64 support'; exit 1; }
adb install --no-streaming --abi arm64-v8a "$apk"
adb shell dumpsys package com.twinspace.cloner | grep -E 'versionCode=|primaryCpuAbi=' | head -4
adb logcat -c
python3 -B tools/android-lab/play_store.py
