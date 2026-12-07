#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APP="$ROOT/app"
BUILD="$ROOT/build/local"
GEN="$BUILD/gen"
CLASSES="$BUILD/classes"
DEX="$BUILD/dex"

ANDROID_JAR="${ANDROID_JAR:-$HOME/android-36/android.jar}"
KOTLIN_LIB="${KOTLIN_LIB:-$HOME/kotlin-lib}"
KOTLIN_VERSION="${KOTLIN_VERSION:-2.0.21}"
KOTLIN_STDLIB="$KOTLIN_LIB/kotlin-stdlib-$KOTLIN_VERSION.jar"

TERMUX_TOOLS="${TERMUX_TOOLS:-$HOME/termux-build-tools}"
AAPT2="${AAPT2:-$TERMUX_TOOLS/aapt2}"
ZIPALIGN="${ZIPALIGN:-$TERMUX_TOOLS/zipalign}"
D8_JAR="${D8_JAR:-$TERMUX_TOOLS/lib/d8.jar}"
APKSIGNER_JAR="${APKSIGNER_JAR:-$TERMUX_TOOLS/lib/apksigner.jar}"

[ -x "$AAPT2" ] || AAPT2="$(command -v aapt2)"
[ -x "$ZIPALIGN" ] || ZIPALIGN="$(command -v zipalign)"
[ -f "$D8_JAR" ] || D8_JAR="/data/data/com.termux/files/usr/share/java/d8.jar"
[ -f "$APKSIGNER_JAR" ] || APKSIGNER_JAR="/data/data/com.termux/files/usr/share/java/apksigner.jar"

for f in "$ANDROID_JAR" "$KOTLIN_STDLIB" "$D8_JAR" "$APKSIGNER_JAR"; do
    if [ ! -f "$f" ]; then
        echo "Missing required build artifact: $f" >&2
        exit 1
    fi
done

rm -rf "$BUILD"
mkdir -p "$GEN" "$CLASSES" "$DEX"

echo "== [1/6] aapt2 compile"
"$AAPT2" compile --dir "$APP/src/main/res" -o "$BUILD/res.zip"

sed '0,/<manifest /s//<manifest package="com.hotdrop.android" /' \
    "$APP/src/main/AndroidManifest.xml" > "$BUILD/AndroidManifest.xml"

ASSETS="$APP/src/main/assets"
if [ -x "$ROOT/scripts/sync-web-assets.sh" ] || [ -f "$ROOT/scripts/sync-web-assets.sh" ]; then
    bash "$ROOT/scripts/sync-web-assets.sh"
fi
if [ ! -d "$ASSETS" ]; then
    mkdir -p "$BUILD/assets"
    ASSETS="$BUILD/assets"
fi

echo "== [2/6] aapt2 link"
"$AAPT2" link \
    -o "$BUILD/app-unsigned.apk" \
    -I "$ANDROID_JAR" \
    -A "$ASSETS" \
    --manifest "$BUILD/AndroidManifest.xml" \
    --java "$GEN" \
    --custom-package com.hotdrop.android \
    --min-sdk-version 29 \
    --target-sdk-version 36 \
    --version-code "${VERSION_CODE:-4}" \
    --version-name "${VERSION_NAME:-2.0.3}" \
    "$BUILD/res.zip"

echo "== [3/6] javac (R.java + Java sources)"
find "$APP/src/main/java" "$GEN" -name '*.java' > "$BUILD/java-sources.txt"
javac -source 17 -target 17 -nowarn -Xlint:-options \
    -classpath "$ANDROID_JAR" \
    -d "$CLASSES" \
    @"$BUILD/java-sources.txt"

echo "== [4/6] kotlinc"
find "$APP/src/main/java" -name '*.kt' > "$BUILD/kotlin-sources.txt"
KOTLIN_LIBS="$KOTLIN_LIB/kotlin-compiler-embeddable-$KOTLIN_VERSION.jar"
for extra in kotlin-stdlib kotlin-daemon-embeddable kotlin-script-runtime \
    kotlinx-coroutines-core-jvm trove4j annotations; do
    for jar in "$KOTLIN_LIB/$extra-"*.jar; do
        [ -f "$jar" ] && KOTLIN_LIBS="$KOTLIN_LIBS:$jar"
    done
done

java -Xmx2g -cp "$KOTLIN_LIBS" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -no-stdlib \
    -jvm-target 17 \
    -classpath "$ANDROID_JAR:$CLASSES:$KOTLIN_STDLIB" \
    -d "$CLASSES" \
    @"$BUILD/kotlin-sources.txt"

echo "== [5/6] d8"
find "$CLASSES" -name '*.class' > "$BUILD/classes.txt"
java -Xmx2g -cp "$D8_JAR" com.android.tools.r8.D8 \
    --release \
    --lib "$ANDROID_JAR" \
    --min-api 29 \
    --output "$DEX" \
    @"$BUILD/classes.txt" \
    "$KOTLIN_STDLIB"

echo "== [6/6] zipalign & apksigner"
cp "$BUILD/app-unsigned.apk" "$BUILD/app-dexed.apk"
(cd "$DEX" && jar uf "$BUILD/app-dexed.apk" classes.dex)
"$ZIPALIGN" -f 4 "$BUILD/app-dexed.apk" "$BUILD/app-aligned.apk"

KEYSTORE="${KEYSTORE:-$HOME/.android/debug.keystore}"
if [ ! -f "$KEYSTORE" ]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkeypair -keystore "$KEYSTORE" -storepass android -keypass android \
        -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi

OUT_APK="$BUILD/hotdrop-debug.apk"
java -jar "$APKSIGNER_JAR" sign \
    --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
    --ks-key-alias androiddebugkey \
    --out "$OUT_APK" \
    "$BUILD/app-aligned.apk"

java -jar "$APKSIGNER_JAR" verify --print-certs "$OUT_APK" | head -n 4
echo "SUCCESS: $OUT_APK ($(stat -c%s "$OUT_APK") bytes)"
