#!/bin/bash
# Download snes9x libretro core (arm64 + x86_64) into jniLibs.
set -eux
cd "$(dirname "$0")"
mkdir -p app/src/main/jniLibs/arm64-v8a app/src/main/jniLibs/x86_64
curl -L https://buildbot.libretro.com/nightly/android/latest/arm64-v8a/snes9x_libretro_android.so.zip -o /tmp/core-arm64.zip
curl -L https://buildbot.libretro.com/nightly/android/latest/x86_64/snes9x_libretro_android.so.zip -o /tmp/core-x86_64.zip
unzip -p /tmp/core-arm64.zip > app/src/main/jniLibs/arm64-v8a/libcore_snes9x.so
unzip -p /tmp/core-x86_64.zip > app/src/main/jniLibs/x86_64/libcore_snes9x.so
echo OK
