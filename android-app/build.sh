#!/bin/bash
# 不用 Gradle，直接用 SDK 工具編譯。輸出 android-app/build/keymapper.apk
set -eo pipefail
cd "$(dirname "$0")"
T="$(cd .. && pwd)/.tools/android"; BT=${ANDROID_BT:-$T/bt/android-14}; JAR=${ANDROID_JAR:-$T/platform/android-34/android.jar}
export JAVA_HOME=${JAVA_HOME:-$T/jdk/Contents/Home}
export PATH="${JAVA_HOME}/bin:$PATH"
KEY=${KEYSTORE:-../.tools/android/debug.keystore}          # 換掉這個檔案後，手機上的舊版要先卸載才能安裝
KPASS=${KEYSTORE_PASS:-android}
KALIAS=${KEY_ALIAS:-key}
[ -f "$KEY" ] || keytool -genkeypair -keystore "$KEY" -storepass "$KPASS" -keypass "$KPASS" -alias "$KALIAS" -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Debug" 2>/dev/null
rm -rf build; mkdir -p build/gen build/classes
# 測試版：TEST_FW_B=完整固件.bin TEST_NAME=2.7.7-測試1 ./build.sh，固件包進 APK，燒錄頁直接用它
TEST=()
if [ -n "$TEST_FW_B" ]; then mkdir -p build/assets; cp "$TEST_FW_B" build/assets/test_b.bin; TEST=(-A build/assets --version-name "$TEST_NAME" --replace-version); fi
$BT/aapt2 compile --dir res -o build/res.zip
$BT/aapt2 link -I $JAR --manifest AndroidManifest.xml --java build/gen -o build/base.apk ${TEST[@]+"${TEST[@]}"} build/res.zip
javac -nowarn -Xlint:-options -encoding UTF-8 -source 11 -target 11 -classpath $JAR -d build/classes $(find src build/gen -name '*.java')
$BT/d8 --min-api 26 --lib $JAR --output build $(find build/classes -name '*.class')
(cd build && zip -q base.apk classes.dex)
$BT/zipalign -f 4 build/base.apk build/aligned.apk
$BT/apksigner sign --ks "$KEY" --ks-pass "pass:$KPASS" --ks-key-alias "$KALIAS" --out build/keymapper.apk build/aligned.apk
$BT/apksigner verify build/keymapper.apk && ls -lh build/keymapper.apk
