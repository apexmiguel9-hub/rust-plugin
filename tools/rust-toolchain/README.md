# The on-device Rust toolchain

`build-rust-toolchain.sh` stages the Rust binaries installed in a controlled Termux prefix into the shape the
Rust CodeAssist plugin can ship. The first release targets **arm64-v8a only**.

## Why staging is necessary

- Since Android 10 an app may not execute a file it wrote into its own `dataDir`. Anything the plugin RUNS
  therefore has to arrive in `jniLibs/<abi>/` as `lib*.so`, which the installer extracts to an executable
  directory. That includes `rustc`, `cargo`, `rust-analyzer`, their drivers and three small wrappers.
- Anything the plugin only READS can arrive as an asset. The target `std`/rlibs and `rust-src` go into one
  `assets/rust-toolchain.zip`, unpacked once into `<privateDataDir>/rust/`.
- Termux binaries carry an absolute `RUNPATH=/data/data/com.termux/files/usr/lib`. The stage rewrites it to
  `$ORIGIN` and also passes `LD_LIBRARY_PATH` from the wrappers, so nothing depends on Termux being installed.
- Android's package manager installs files named `lib*.so`; versioned names like `libssl.so.3` are not
  installable. Those are renamed to `libssl3.so`/`libcrypto3.so`/`libz1.so`/`libzstd1.so`/`libxml16.so`, with
  their SONAME and every NEEDED entry rewritten.

Requires a working `patchelf`, `clang`, `python3`, `rustc` and `cargo` in the build environment.

```
./build-rust-toolchain.sh
RUST_PREFIX=/path/to/prefix RUST_TOOLCHAIN_OUT=../..//build/toolchain ./build-rust-toolchain.sh
./toolchain-key.sh
```

Output:

```
build/out/
  jniLibs/arm64-v8a/
    librustc.so libcargo.so librust_analyzer.so librustfmt.so libcargo_fmt.so
    librustc_driver-<hash>.so libLLVM.so libc++_shared.so libandroid_execinfo.so libffi.so libiconv.so
    libssl3.so libcrypto3.so libz1.so libzstd1.so libxml16.so
    librustcwrap.so libcargowrap.so librustlinker.so
  assets/rust-toolchain.zip
  assets/licenses/
```

## The three wrappers

| Wrapper | Why |
| --- | --- |
| `librustcwrap.so` | Inserts `--sysroot=$RUST_SYSROOT`, because the logical sysroot lives in app data while the binary lives in the flat native-library directory. |
| `libcargowrap.so` | Sets `RUSTC`, `RUST_SRC_PATH` and the loader path, then execs real cargo. |
| `librustlinker.so` | Turns Cargo's linker call into `<NDK driver> clang @<response> <args>`, with optional `--driver-mode=g++`. Flags go through a response file, one argument per line, to avoid quoting problems. |

The linker wrapper intentionally does NOT carry clang. It reads `RUST_NDK_DRIVER` from the NDK plugin's
`dev.codeassist.ndk.toolchain` service and calls that binary. If the service is absent, `cargo check` still
works but linking is disabled with a clear diagnostic.
