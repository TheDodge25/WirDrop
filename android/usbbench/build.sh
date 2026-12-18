#!/bin/sh
# Builds the test APK without Gradle: hopbench, usbfwd and wirdrop-cli for arm64 (Rust + NDK),
# then aapt2, javac, d8, zipalign and apksigner. Needs ANDROID_NDK (an NDK, r27 or later), BUILD_TOOLS (an Android SDK
# build-tools directory) and ANDROID_JAR (platform android.jar, API 33 or later).
# Output: out/p8p-usbbench.apk, signed with a local debug key (out/debug.keystore).
set -eu
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
out="$here/out"
: "${ANDROID_NDK:?set ANDROID_NDK}" "${BUILD_TOOLS:?set BUILD_TOOLS}" "${ANDROID_JAR:?set ANDROID_JAR}"
rm -rf "$out/stage" "$out/classes" "$out/gen"
mkdir -p "$out/stage/lib/arm64-v8a" "$out/classes" "$out/gen"

ndk_bin="$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$ndk_bin/aarch64-linux-android31-clang"
# ring (rustls's crypto) compiles C.
export CC_aarch64_linux_android="$ndk_bin/aarch64-linux-android31-clang" AR_aarch64_linux_android="$ndk_bin/llvm-ar"
(cd "$root" && cargo build --release --target aarch64-linux-android -p wirdrop-radio --bin hopbench --bin usbfwd \
    && cargo build --release --target aarch64-linux-android -p wirdrop --example wirdrop-cli)
# Executables ride in the APK as lib*.so, the one place Android lets an app run its own binaries.
rel="$root/target/aarch64-linux-android/release"
for pair in hopbench:libhopbench.so usbfwd:libusbfwd.so examples/wirdrop-cli:libwirdrop.so; do
    "$ndk_bin/llvm-strip" -o "$out/stage/lib/arm64-v8a/${pair#*:}" "$rel/${pair%%:*}"
done

"$BUILD_TOOLS/aapt2" compile --dir "$here/res" -o "$out/res.zip"
"$BUILD_TOOLS/aapt2" link -o "$out/base.apk" -I "$ANDROID_JAR" --manifest "$here/AndroidManifest.xml" \
    --min-sdk-version 33 --target-sdk-version 37 --version-code 16 --version-name 0.7.3 \
    --java "$out/gen" "$out/res.zip"
javac --release 17 -nowarn -classpath "$ANDROID_JAR" -d "$out/classes" \
    $(find "$here/src" "$out/gen" -name '*.java')
"$BUILD_TOOLS/d8" --release --min-api 33 --lib "$ANDROID_JAR" --output "$out/stage" $(find "$out/classes" -name '*.class')
cp "$out/base.apk" "$out/unaligned.apk"
(cd "$out/stage" && zip -q -r "$out/unaligned.apk" classes.dex lib)
"$BUILD_TOOLS/zipalign" -f -P 16 4 "$out/unaligned.apk" "$out/aligned.apk"
if [ ! -f "$out/debug.keystore" ]; then
    keytool -genkeypair -keystore "$out/debug.keystore" -storepass android -keypass android -alias debug \
        -keyalg RSA -keysize 2048 -validity 3650 -dname "CN=p8p usbbench debug" >/dev/null 2>&1
fi
"$BUILD_TOOLS/apksigner" sign --ks "$out/debug.keystore" --ks-pass pass:android --key-pass pass:android \
    --out "$out/p8p-usbbench.apk" "$out/aligned.apk"
"$BUILD_TOOLS/apksigner" verify "$out/p8p-usbbench.apk"
ls -l "$out/p8p-usbbench.apk"
