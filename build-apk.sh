#!/usr/bin/env bash
# 不依赖 Gradle / 网络的离线打包脚本（Android SDK build-tools + JDK 21）
# 产物：app-debug.apk
set -e

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="C:/Users/Dell/Android/Sdk"
BT="$SDK/build-tools/35.0.0"
ANDROID_JAR="$SDK/platforms/android-35/android.jar"
JDK="C:/Program Files/Android/openjdk/jdk-21.0.8"
export JAVA_HOME="C:\\Program Files\\Android\\openjdk\\jdk-21.0.8"
export PATH="$JDK/bin:$PATH"
BUILD="$ROOT/build"
RES="$ROOT/app/src/main/res"
SRC="$ROOT/app/src/main/java"
MANIFEST="$ROOT/app/src/main/AndroidManifest.xml"

AAPT2="$BT/aapt2.exe"
D8="$BT/d8.bat"
ZIPALIGN="$BT/zipalign.exe"
APKSIGNER="$BT/apksigner.bat"

echo "[0/7] Clean"
rm -rf "$BUILD"
mkdir -p "$BUILD/compiled" "$BUILD/gen" "$BUILD/classes" "$BUILD/dex"

echo "[1/7] aapt2 compile resources"
"$AAPT2" compile --dir "$RES" -o "$BUILD/compiled/"

echo "[2/7] aapt2 link base APK + R.java"
# AGP 用 namespace，源码 manifest 不带 package；离线 aapt2 需要 package，生成临时副本注入
sed 's|<manifest xmlns:android="http://schemas.android.com/apk/res/android"|<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.dlnasaver"|' \
  "$MANIFEST" > "$BUILD/AndroidManifest.xml"
FLATS=$(find "$BUILD/compiled" -name "*.flat" | sed 's|^|"|;s|$|"|' | tr '\n' ' ')
eval "\"$AAPT2\" link -o \"$BUILD/base.apk\" -I \"$ANDROID_JAR\" \
  --manifest \"$BUILD/AndroidManifest.xml\" $FLATS \
  --java \"$BUILD/gen\" --min-sdk-version 26 --target-sdk-version 35 \
  --version-code 1 --version-name 1.0"

echo "[3/7] javac sources"
find "$SRC" "$BUILD/gen" -name "*.java" | sed 's|^/c/|C:/|' > "$BUILD/sources.txt"
"$JDK/bin/javac.exe" -encoding UTF-8 -source 17 -target 17 \
  -cp "$ANDROID_JAR" -d "$BUILD/classes" @"$BUILD/sources.txt"

echo "[4/7] d8 -^> classes.dex"
"$JDK/bin/jar.exe" cf "$BUILD/classes.jar" -C "$BUILD/classes" .
"$D8" --lib "$ANDROID_JAR" --min-api 26 --output "$BUILD/dex" "$BUILD/classes.jar"

echo "[5/7] merge dex + zipalign"
python -c "
import zipfile, sys
z = zipfile.ZipFile(sys.argv[1], 'a')
z.write(sys.argv[2], 'classes.dex', compress_type=zipfile.ZIP_DEFLATED)
z.close()
" "$BUILD/base.apk" "$BUILD/dex/classes.dex"
"$ZIPALIGN" -f 4 "$BUILD/base.apk" "$BUILD/aligned.apk"

echo "[6/7] create debug keystore"
KS="$ROOT/debug.keystore"
if [ ! -f "$KS" ]; then
  "$JDK/bin/keytool.exe" -genkeypair -alias androiddebugkey \
    -keypass android -keystore "$KS" -storepass android \
    -dname "CN=Android Debug,O=Android,C=US" -keyalg RSA -keysize 2048 -validity 10000
fi

echo "[7/7] apksigner"
"$APKSIGNER" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --out "$ROOT/app-debug.apk" "$BUILD/aligned.apk"
"$APKSIGNER" verify --verbose "$ROOT/app-debug.apk"

echo "DONE: $ROOT/app-debug.apk"
ls -lh "$ROOT/app-debug.apk"
