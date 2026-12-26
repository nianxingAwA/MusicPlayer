#!/usr/bin/env bash
# 静听 APK 构建脚本（不依赖 Gradle，aapt2 + d8 + apksigner）
#
# 用法: ./build/build_apk.sh
# 依赖:
#   - Android build-tools: aapt2, d8, apksigner（默认 /opt/bt/android-13）
#   - android.jar（默认 /opt/android-34/android-34/android.jar）
#   - Kotlin 编译器 jar: /tmp/k.tmp（kotlin-compiler-1.9.22.jar）
#   - /tmp/kotlin-stdlib.jar /tmp/trove4j.jar /tmp/annotations.jar
set -e

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BT="${BT:-/opt/bt/android-13}"
ANDROID_JAR="${ANDROID_JAR:-/opt/android-34/android-34/android.jar}"
KOTLINC="${KOTLINC:-/tmp/k.tmp}"
KOTLIN_STDLIB="${KOTLIN_STDLIB:-/tmp/kotlin-stdlib.jar}"
TROVE="${TROVE:-/tmp/trove4j.jar}"
ANNOTATIONS="${ANNOTATIONS:-/tmp/annotations.jar}"
OUT="$ROOT/build"
WORK="$ROOT/.btools"
APK="$OUT/JingTing.apk"

mkdir -p "$OUT" "$WORK/gen" "$WORK/classes" "$WORK/dex"

# 保证 host.html 内联的沙箱与 sandbox.js 同步（之前踩过这个坑）
python3 - "$ROOT" <<'PY'
import sys, io
root = sys.argv[1]
sb = open(root + '/assets/plugin/sandbox.js', encoding='utf-8').read()
html_path = root + '/assets/plugin/host.html'
html = open(html_path, encoding='utf-8').read()
safe = sb.replace('</script>', '<\\/script>')
start = html.find('id="sandbox-src">')
if start >= 0:
    start = html.find('>', start) + 1
    end = html.find('</script>', start)
    if html[start:end] != safe:
        html = html[:start] + safe + html[end:]
        open(html_path, 'w', encoding='utf-8').write(html)
        print('host.html: 已同步内联沙箱')
PY

echo "[1/6] 编译资源…"
aapt2 compile --dir "$ROOT/res" -o "$WORK/res.zip"

echo "[2/6] 链接资源与清单（含 assets）…"
# 清掉上次生成的 R.java，避免旧包名 R 类残留进 dex
rm -rf "$WORK/gen" && mkdir -p "$WORK/gen"
aapt2 link -I "$ANDROID_JAR" -o "$WORK/base.apk" \
  --manifest "$ROOT/AndroidManifest.xml" -A "$ROOT/assets" \
  --java "$WORK/gen" --auto-add-overlay "$WORK/res.zip"

echo "[3/6] 编译 R 类与 Kotlin…"
rm -rf "$WORK/classes" && mkdir -p "$WORK/classes"
# R 类必须先编译，Kotlin 代码里会引用 R.drawable / R.string
if [ -d "$WORK/gen" ]; then
  javac -cp "$ANDROID_JAR" -d "$WORK/classes" $(find "$WORK/gen" -name '*.java') 2>/dev/null || true
fi
java -cp "$KOTLINC:$KOTLIN_STDLIB:$TROVE:$ANNOTATIONS" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -jvm-target 17 \
  -cp "$ANDROID_JAR:$KOTLIN_STDLIB:$ANNOTATIONS:$WORK/classes" \
  -d "$WORK/classes" "$ROOT"/src/*.kt

echo "[5/6] 转 dex（含 Kotlin 标准库）并注入 APK…"
rm -rf "$WORK/dex" && mkdir -p "$WORK/dex"
CLASSES=$(find "$WORK/classes" -name '*.class')
java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 \
  --release --lib "$ANDROID_JAR" --output "$WORK/dex" \
  "$KOTLIN_STDLIB" $CLASSES 2>&1 \
  | grep -v "Unexpected error while reading" || true
cp "$WORK/base.apk" "$APK"
(cd "$WORK/dex" && zip -q -u "$APK" classes.dex)

echo "[6/6] 对齐并签名…"
zipalign -f 4 "$APK" "$OUT/aligned.apk" 2>/dev/null || cp "$APK" "$OUT/aligned.apk"
KS="${KEYSTORE:-$OUT/debug.keystore}"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -validity 10000 \
    -dname "CN=NianXing,O=NianXing,C=CN" >/dev/null 2>&1
fi
java -cp "$BT/lib/apksigner.jar" com.android.apksigner.ApkSignerTool sign \
  --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --out "$OUT/JingTing-signed.apk" "$OUT/aligned.apk"

ls -la "$OUT/JingTing-signed.apk"
echo "完成: $OUT/JingTing-signed.apk"
