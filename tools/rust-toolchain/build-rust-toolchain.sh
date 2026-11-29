#!/usr/bin/env bash
# Stage a Termux Rust toolchain into the shape the Rust CodeAssist plugin can ship.
#
# Android 10+ will not exec a file an app wrote itself, so every executable arrives in jniLibs/<abi>/ as a
# lib*.so. Everything read-only (target std/rlibs and rust-src) arrives as one asset archive and is unpacked
# into the plugin's private dataDir on first use. See ../README.md.
#
# Inputs are the binaries from a controlled Termux prefix, not the host's rustup. RUST_VERSION and the script
# itself feed toolchain-key.sh so a release can cache one build per toolchain identity.
set -euo pipefail
cd "$(dirname "$0")"

PREFIX="${RUST_PREFIX:-/data/data/com.termux/files/usr}"
HOST_ABI="${HOST_ABI:-arm64-v8a}"
TARGET="${RUST_TARGET:-aarch64-linux-android}"
OUT="${RUST_TOOLCHAIN_OUT:-$PWD/build/out}"
STAGE="$PWD/build/stage"
JNI="$STAGE/jniLibs/$HOST_ABI"
ASSET_ROOT="$STAGE/assets/rust"

die() { printf 'error: %s\n' "$*" >&2; exit 1; }
for tool in patchelf clang python3 rustc cargo; do
    command -v "$tool" >/dev/null || die "$tool is required"
done

RUST_VERSION="$(rustc -Vv | awk '/^release:/{print $2}')"
if [[ -z "${RUST_VERSION_OVERRIDE:-}" && -f rust-version.txt ]]; then
    PINNED="$(tr -d '[:space:]' < rust-version.txt)"
    [[ "$RUST_VERSION" == "$PINNED" ]] || die "installed rustc $RUST_VERSION != pinned $PINNED (set RUST_VERSION_OVERRIDE=1 to force)"
fi
LLVM_MAJOR="$(clang --version | awk '/clang version/{split($3,a,"."); print a[1]; exit}')"
printf 'Staging Rust %s (%s) for %s -> %s\n' "$RUST_VERSION" "$TARGET" "$HOST_ABI" "$OUT"

rm -rf "$STAGE"
mkdir -p "$JNI" \
    "$ASSET_ROOT/lib/rustlib/$TARGET/lib" \
    "$ASSET_ROOT/lib/rustlib/src/rust" \
    "$OUT/jniLibs/$HOST_ABI" \
    "$OUT/assets/licenses"

# -----------------------------------------------------------------------------------------------------------
# Executables. Renamed to lib*.so so the installer extracts them to an executable location.
# -----------------------------------------------------------------------------------------------------------
copy_exec() {
    local src="$1" name="$2"
    [[ -f "$PREFIX/bin/$src" ]] || die "missing $PREFIX/bin/$src"
    cp "$PREFIX/bin/$src" "$JNI/$name"
    chmod 0755 "$JNI/$name"
}

copy_exec rustc librustc.so
copy_exec rustdoc librustdoc.so
copy_exec cargo libcargo.so
copy_exec rust-analyzer librust_analyzer.so
copy_exec rustfmt librustfmt.so
copy_exec cargo-fmt libcargo_fmt.so
if [[ "${INCLUDE_CLIPPY:-0}" == "1" ]]; then
    copy_exec clippy-driver libclippy_driver.so
    copy_exec cargo-clippy libcargo_clippy.so
fi

# -----------------------------------------------------------------------------------------------------------
# Shared libraries rustc and cargo actually load. Versioned SONAMEs cannot be installed as libssl.so.3 by the
# package manager, so each is renamed and every NEEDED entry is rewritten to the new name.
# -----------------------------------------------------------------------------------------------------------
LIBDIR="$PREFIX/lib"
copy_lib() {
    local src="$1" name="$2"
    [[ "$src" == /* ]] || src="$LIBDIR/$src"
    [[ -f "$src" ]] || die "missing $src"
    cp -L "$src" "$JNI/$name"
    chmod 0644 "$JNI/$name"
}

# rustc's NEEDED name carries the compiler's hash, not the release string. Find it by glob rather than assuming.
shopt -s nullglob
driver_glob=("$LIBDIR"/rustlib/"$TARGET"/lib/librustc_driver-*.so)
(( ${#driver_glob[@]} > 0 )) || die "no librustc_driver for $TARGET"
cp -L "${driver_glob[0]}" "$JNI/$(basename "${driver_glob[0]}")"
chmod 0644 "$JNI/$(basename "${driver_glob[0]}")"
shopt -u nullglob

copy_lib libLLVM.so libLLVM.so
copy_lib libc++_shared.so libc++_shared.so
copy_lib libandroid-execinfo.so libandroid_execinfo.so
copy_lib libffi.so libffi.so
# libxml2 (and therefore rustc_driver) needs iconv, which Bionic does not provide.
copy_lib libiconv.so libiconv.so
copy_lib libssl.so.3 libssl3.so
copy_lib libcrypto.so.3 libcrypto3.so
copy_lib "$(readlink -f "$LIBDIR/libz.so.1")" libz1.so
copy_lib "$(readlink -f "$LIBDIR/libzstd.so.1")" libzstd1.so
copy_lib "$(readlink -f "$LIBDIR/libxml2.so.16")" libxml16.so

patchelf --set-soname libssl3.so "$JNI/libssl3.so"
patchelf --set-soname libcrypto3.so "$JNI/libcrypto3.so"
patchelf --set-soname libz1.so "$JNI/libz1.so"
patchelf --set-soname libzstd1.so "$JNI/libzstd1.so"
patchelf --set-soname libxml16.so "$JNI/libxml16.so"
patchelf --set-soname libandroid_execinfo.so "$JNI/libandroid_execinfo.so"

while read -r old new; do
    for f in "$JNI"/lib*.so; do
        # A missing NEEDED entry is normal; patchelf reports it but does not damage the file.
        patchelf --replace-needed "$old" "$new" "$f" 2>/dev/null || true
    done
done <<'RENAMES'
libssl.so.3 libssl3.so
libcrypto.so.3 libcrypto3.so
libz.so.1 libz1.so
libzstd.so.1 libzstd1.so
libxml2.so.16 libxml16.so
libandroid-execinfo.so libandroid_execinfo.so
RENAMES

# $ORIGIN alone is enough once all dependencies sit in the same directory, but the wrappers also set
# LD_LIBRARY_PATH for child processes whose loader does not have our RUNPATH.
for f in "$JNI"/lib*.so; do
    patchelf --force-rpath --set-rpath '$ORIGIN' "$f"
done

# -----------------------------------------------------------------------------------------------------------
# Native wrappers. These are real executables, not scripts in dataDir.
# -----------------------------------------------------------------------------------------------------------
for wrapper in rustcwrap rustdocwrap cargowrap rustlinker rustrun; do
    clang --target=aarch64-linux-android26 -Os -fPIE -pie \
        -o "$JNI/lib${wrapper}.so" "wrappers/${wrapper}.c"
    chmod 0755 "$JNI/lib${wrapper}.so"
    patchelf --force-rpath --set-rpath '$ORIGIN' "$JNI/lib${wrapper}.so"
done

# -----------------------------------------------------------------------------------------------------------
# Read-only half: target std/rlibs and rust-src. One archive because a classloader can open a named entry but
# cannot list a directory.
# -----------------------------------------------------------------------------------------------------------
TARGET_LIB="$LIBDIR/rustlib/$TARGET/lib"
[[ -d "$TARGET_LIB" ]] || die "no target libraries at $TARGET_LIB"
cp -a "$TARGET_LIB"/. "$ASSET_ROOT/lib/rustlib/$TARGET/lib/"

SRC_DIR="$LIBDIR/rustlib/src/rust"
if [[ -d "$SRC_DIR/library" ]]; then
    cp -a "$SRC_DIR/library" "$ASSET_ROOT/lib/rustlib/src/rust/"
else
    printf 'warning: rust-src not installed; rust-analyzer will have no std sources\n' >&2
fi

printf '%s %s\n' "$RUST_VERSION" "$TARGET" > "$OUT/assets/rust-toolchain.version"

python3 - "$ASSET_ROOT" "$OUT/assets/rust-toolchain.zip" <<'PY'
import os, sys, zipfile
root, dest = sys.argv[1], sys.argv[2]
os.makedirs(os.path.dirname(dest), exist_ok=True)
with zipfile.ZipFile(dest, "w", compression=zipfile.ZIP_STORED) as z:
    for base, _, names in os.walk(root):
        for name in names:
            full = os.path.join(base, name)
            z.write(full, os.path.relpath(full, root).replace(os.sep, "/"))
PY

for licence in "$PREFIX"/share/doc/rust/LICENSE-*; do
    [[ -f "$licence" ]] && cp "$licence" "$OUT/assets/licenses/"
done

# Only the final, patched binaries go to OUT; the staging tree stays a scratch directory.
mkdir -p "$OUT/jniLibs/$HOST_ABI"
cp -a "$JNI"/. "$OUT/jniLibs/$HOST_ABI/"

printf 'Stage ready: %s\n' "$OUT"
printf '  executables: %s\n' "$(find "$JNI" -name 'lib*.so' | wc -l)"
printf '  uncompressed assets: %s\n' "$(du -sh "$ASSET_ROOT" | cut -f1)"
