#!/usr/bin/env bash
# Builds the on-device engine (Tarkh at a fixed commit plus our patches) into engine/out.
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
commit=$(cat "$here/TARKH_COMMIT")
ndk=${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-}}
[[ -d "$ndk" ]] || { echo "Set ANDROID_NDK_HOME to an NDK r28 or newer." >&2; exit 1; }
bin="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
src=${TARKH_SRC:-"$here/.src"}

if [[ ! -d "$src/.git" ]]; then
  git init -q "$src"
  git -C "$src" fetch -q --depth 1 https://github.com/RubenTorney/tarkh.git "$commit"
  git -C "$src" checkout -q FETCH_HEAD
  git -C "$src" apply "$here"/patches/*.patch
fi

mkdir -p "$here/out"
build() { # output name, instruction set
  "$bin/aarch64-linux-android26-clang++" -std=c++20 -O3 -flto=thin -march="$2" -DQC_HAS_VULKAN=1 \
    -fno-math-errno -fno-trapping-math -ffunction-sections -fdata-sections -fvisibility=hidden -w \
    -Wl,--gc-sections -Wl,--icf=all -Wl,-z,max-page-size=16384 -static-libstdc++ -pthread \
    "$src/quanta_core/main.cpp" -llog -ldl -o "$here/out/$1"
  "$bin/llvm-strip" --strip-all "$here/out/$1"
}
# Named like libraries so Android unpacks them into the app's executable folder.
build libpocketengine.so armv8.2-a+dotprod+fp16
build libpocketengine_i8mm.so armv8.2-a+dotprod+i8mm+fp16
ls -l "$here/out"
