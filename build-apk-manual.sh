#!/bin/bash
# Manual APK build without Gradle (kotlinc + aapt2 + d8 + NDK clang + apksigner).
# Expects tools in $TOOLS (default ~/workspace/.android-build):
#   jdk/ platform.zip build-tools.zip ndk.zip kotlin.zip snes9x-{arm64,x86_64}.zip
set -eux
TOOLS=${TOOLS:-$HOME/workspace/.android-build}
cd "$(dirname "$0")"
export JAVA_HOME=$TOOLS/jdk
export PATH=$JAVA_HOME/bin:$PATH
W=build/manual; rm -rf $W; mkdir -p $W
# unpack tools if needed
[ -d $TOOLS/platform ] || (mkdir $TOOLS/platform && unzip -q $TOOLS/platform.zip -d $TOOLS/platform)
[ -d $TOOLS/bt ] || (mkdir $TOOLS/bt && unzip -q $TOOLS/build-tools.zip -d $TOOLS/bt)
[ -d $TOOLS/ndk ] || (mkdir $TOOLS/ndk && unzip -q $TOOLS/ndk.zip -d $TOOLS/ndk)
[ -d $TOOLS/kotlin ] || (mkdir $TOOLS/kotlin && unzip -q $TOOLS/kotlin.zip -d $TOOLS/kotlin)
ANDROID_JAR=$(find $TOOLS/platform -name android.jar | head -1)
BT=$(dirname $(find $TOOLS/bt -name aapt2 | head -1))
NDK=$(find $TOOLS/ndk -maxdepth 2 -name toolchains -type d | head -1 | xargs dirname)
KOTLINC=$TOOLS/kotlin/kotlinc/bin/kotlinc
STDLIB=$TOOLS/kotlin/kotlinc/lib/kotlin-stdlib.jar
# cores
mkdir -p app/src/main/jniLibs/arm64-v8a app/src/main/jniLibs/x86_64
unzip -p $TOOLS/snes9x-arm64.zip > app/src/main/jniLibs/arm64-v8a/libcore_snes9x.so
unzip -p $TOOLS/snes9x-x86_64.zip > app/src/main/jniLibs/x86_64/libcore_snes9x.so
# native frontend
for abi in arm64-v8a x86_64; do
  case $abi in
    arm64-v8a) triple=aarch64-linux-android26;;
    x86_64) triple=x86_64-linux-android26;;
  esac
  $NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/${triple}-clang -O2 -shared -fPIC \
    -o $W/libtas-$abi.so app/src/main/cpp/tas.c -ldl -llog -landroid
done
# kotlin -> classes -> dex
$KOTLINC -classpath $ANDROID_JAR -d $W/classes.jar $(find app/src/main/java -name '*.kt')
mkdir -p $W/dex
$BT/d8 --lib $ANDROID_JAR --min-api 26 --output $W/dex $W/classes.jar $STDLIB
# resources/manifest
mkdir -p $W/res-compiled
$BT/aapt2 compile --dir app/src/main/res -o $W/res-compiled/res.zip || true
$BT/aapt2 link -I $ANDROID_JAR --manifest app/src/main/AndroidManifest.xml \
  --rename-manifest-package de.frozican.snestas \
  --min-sdk-version 26 --target-sdk-version 34 --version-code 12 --version-name 0.12.0 \
  -o $W/base.apk $W/res-compiled/res.zip
# assemble
mkdir -p $W/stage/lib/arm64-v8a $W/stage/lib/x86_64
cp $W/dex/classes.dex $W/stage/
cp $W/libtas-arm64-v8a.so $W/stage/lib/arm64-v8a/libtas.so
cp $W/libtas-x86_64.so $W/stage/lib/x86_64/libtas.so
cp app/src/main/jniLibs/arm64-v8a/libcore_snes9x.so $W/stage/lib/arm64-v8a/
cp app/src/main/jniLibs/x86_64/libcore_snes9x.so $W/stage/lib/x86_64/
cp $W/base.apk $W/unsigned.apk
(cd $W/stage && zip -q -r ../unsigned.apk classes.dex lib)
$BT/zipalign -f 4 $W/unsigned.apk $W/aligned.apk
[ -f $TOOLS/debug.keystore ] || keytool -genkeypair -keystore $TOOLS/debug.keystore \
  -storepass android -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 \
  -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
$BT/apksigner sign --ks $TOOLS/debug.keystore --ks-pass pass:android \
  --out android-snes-tas.apk $W/aligned.apk
$BT/apksigner verify --verbose android-snes-tas.apk
ls -lh android-snes-tas.apk
echo BUILD_OK
