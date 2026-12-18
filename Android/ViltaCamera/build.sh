#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
tools="$sdk/build-tools/34.0.0"
jar="$sdk/platforms/android-34/android.jar"
export JAVA_HOME="$(/usr/libexec/java_home -v 17)"
: "${KEY_FILE:?Set KEY_FILE to a local signing keystore}"
: "${KEY_PASSWORD_FILE:?Set KEY_PASSWORD_FILE to its local password file}"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/classes" "$work/dex"
"$tools/aapt2" compile --dir res -o "$work/res.zip"
"$tools/aapt2" link -I "$jar" --manifest AndroidManifest.xml -o "$work/app.apk" "$work/res.zip"
"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 8 -target 8 -bootclasspath "$jar:$tools/core-lambda-stubs.jar" -d "$work/classes" src/app/vilta/camera/*.java
"$tools/d8" --release --min-api 31 --lib "$jar" --output "$work/dex" "$work/classes"/app/vilta/camera/*.class
(cd "$work/dex"; /usr/bin/zip -q "$work/app.apk" classes.dex)
"$tools/zipalign" -f 4 "$work/app.apk" "$work/aligned.apk"
mkdir -p ../../安装包
"$tools/apksigner" sign --ks "$KEY_FILE" --ks-pass "file:$KEY_PASSWORD_FILE" --v4-signing-enabled false \
  --out "../../安装包/ViltaCamera-0.2.apk" "$work/aligned.apk"
