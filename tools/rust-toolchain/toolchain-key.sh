#!/usr/bin/env bash
# Identity of the staged Rust toolchain. The release workflow caches a prerelease named rust-toolchain-<key>
# instead of rebuilding 300+ MB on every plugin release.
set -euo pipefail
cd "$(dirname "$0")"
PINNED="$(cat rust-version.txt 2>/dev/null || true)"
{
    printf 'rust=%s\n' "${RUST_VERSION:-${PINNED:-$(rustc -Vv 2>/dev/null | awk '/^release:/{print $2}')}}"
    printf 'target=%s\n' "${RUST_TARGET:-aarch64-linux-android}"
    printf 'host=%s\n' "${HOST_ABI:-arm64-v8a}"
    sha256sum build-rust-toolchain.sh rust-version.txt wrappers/*.c 2>/dev/null || shasum -a 256 build-rust-toolchain.sh rust-version.txt wrappers/*.c
} | { sha256sum 2>/dev/null || shasum -a 256; } | cut -c1-12
