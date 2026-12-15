#!/usr/bin/env bash
# Starts an emulator, installs the app and drives it against a scripted model.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
apk=$(realpath "$1")
image="system-images;android-36;google_apis;x86_64"
tools="$ANDROID_HOME/cmdline-tools/latest/bin"
yes | "$tools/sdkmanager" --licenses > /dev/null || true
"$tools/sdkmanager" "$image" emulator platform-tools > /dev/null
echo no | "$tools/avdmanager" create avd --force --name ui --package "$image" --device pixel_7 > /dev/null
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
emulator -avd ui -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect -memory 4096 -cores 4 > emulator.log 2>&1 &
trap 'adb emu kill || true' EXIT
timeout 300 adb wait-for-device
timeout 400 bash -c 'until [ "$(adb shell getprop sys.boot_completed | tr -d "\r")" = 1 ]; do sleep 2; done'
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
adb install -r "$apk"
python3 "$here/drive.py"
