#!/usr/bin/env bash
# Rebuild the LD_PRELOAD shim that makes Cargo build scripts loadable on Android.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p jniLibs/arm64-v8a
clang --target=aarch64-linux-android26 -Os -fPIC -shared \
  -o jniLibs/arm64-v8a/libexec_hook.so native/exec_hook.c
chmod 0755 jniLibs/arm64-v8a/libexec_hook.so
