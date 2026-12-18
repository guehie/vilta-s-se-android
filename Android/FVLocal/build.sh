#!/bin/bash
# Local, offline edition for an already activated device. Pass the 2.4.5 Play XAPK.
set -euo pipefail
source_dir="$(cd "$(dirname "$0")" && pwd)"
archive="$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
tools="$sdk/build-tools/34.0.0"
export JAVA_HOME="$(/usr/libexec/java_home -v 17)"
: "${KEY_FILE:?Set KEY_FILE to the local signing keystore}"
: "${KEY_PASSWORD_FILE:?Set KEY_PASSWORD_FILE to its local password file}"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
cd "$work"
unzip -p "$archive" com.freevisiontech.fvmobile.apk > original.apk
unzip -p "$archive" Android/obb/com.freevisiontech.fvmobile/main.245.com.freevisiontech.fvmobile.obb > main.obb
"$tools/apksigner" verify original.apk
unzip -p original.apk classes33.dex > base.dex
unzip -p original.apk classes30.dex > okhttp.dex
"$JAVA_HOME/bin/java" -cp "$sdk/cmdline-tools/latest/lib/apkanalyzer-classpath.jar" \
    "$source_dir/BundleResources.java" base.dex local.dex okhttp.dex offline.dex
python3 "$source_dir/assemble.py"
"$tools/zipalign" -f 4 bundle.apk aligned.apk
mkdir -p "$source_dir/../../安装包"
"$tools/apksigner" sign --ks "$KEY_FILE" --ks-pass "file:$KEY_PASSWORD_FILE" --v4-signing-enabled false \
    --out "$source_dir/../../安装包/FVLocal-2.4.5-arm64.apk" aligned.apk
