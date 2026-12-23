#!/bin/bash
set -euo pipefail
project="$(cd "$(dirname "$0")/../.." && pwd)"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$sdk" ]; then sdk="$(sed -n 's/^sdk.dir=//p' "$project/local.properties")"; fi
case "$(uname -s)" in Darwin) host=darwin-x86_64;; Linux) host=linux-x86_64;; *) exit 1;; esac
mkdir -p "$1"
"$sdk/ndk/28.2.13676358/toolchains/llvm/prebuilt/$host/bin/armv7a-linux-androideabi23-clang" \
  -fPIE -pie -O2 -Wall -Wextra "$project/bluetooth-probe/src/main/cpp/iap_auth_chip.c" \
  -ldl -o "$1/iap-auth-chip-host"
