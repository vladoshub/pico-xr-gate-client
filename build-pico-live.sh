#!/usr/bin/env bash
set -euo pipefail

project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
sdk_dir=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-"$HOME/Android/Sdk"}}
android_jar="$sdk_dir/platforms/android-35/android.jar"
d8="$sdk_dir/build-tools/34.0.0/d8"
jdk_bin=${JAVA_HOME:+$JAVA_HOME/bin/}

if [[ ! -f "$android_jar" ]]; then
    printf 'Android SDK Platform 35 is missing: %s\n' "$android_jar" >&2
    exit 1
fi
if [[ ! -x "$d8" ]]; then
    printf 'Android SDK Build-Tools 34.0.0 is missing: %s\n' "$d8" >&2
    exit 1
fi

work_dir="$(mktemp -d "$project_dir/.pico-live-build.XXXXXX")"
trap 'rm -rf -- "$work_dir"' EXIT
mkdir "$work_dir/classes"

"${jdk_bin}javac" --release 8 -cp "$android_jar" -d "$work_dir/classes" "$project_dir"/src/*.java
"$d8" --min-api 33 --lib "$android_jar" \
    --output "$work_dir/pico-live.jar" "$work_dir"/classes/*.class
"${jdk_bin}jar" tf "$work_dir/pico-live.jar" | grep -Fx classes.dex
mv -- "$work_dir/pico-live.jar" "$project_dir/pico-live.jar"
