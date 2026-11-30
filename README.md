# CodeAssist Rust plugin

Rust support for CodeAssist, shipped as a separate plugin APK. The IDE loads its engine facet and its UI
facet; nothing in the host's bottom tabs changes.

- **Editing:** `.rs` routing, Rust syntax highlighting, rust-analyzer over stdio (completion, hover,
  diagnostics, navigation, formatting through the host's LSP client). The staged rust-analyzer uses stdio by
  default and rejects `--stdio`, so the plugin starts it with no arguments.
- **Building:** `cargo check` runs with no NDK installed. `cargo build`, `cargo run` and `cargo test` link
  through the **NDK plugin's clang** and fail with an explicit message if that service is absent. `run` and
  `test` really execute: the runner stages the fresh binary into the plugin's private internal storage before
  handing it to the platform linker, so `println!` and test results appear in the Run console.
- **Packaging:** a `cdylib` is copied into the module's Android native-library merge as
  `lib<name>.so`; a binary is left under `build/rust/target/<target>/<profile>/`.
- **Run console:** `cargo run` and `cargo test` also show a draggable floating card (plugin `Overlay`) with
  `Salida` and `Entrada`. The input line is forwarded to the running program's stdin while it is alive.
  `cargo check` stays in the normal build console.
- **Templates:** Rust console app, Rust native library (`.so`), Native Rust App (Kotlin/Java + Rust JNI, installable APK), and an experimental Slint app hidden behind a flag.

The first release targets **arm64-v8a only**. There is no dependency on an installed Termux.

## Install

1. Install/update **CodeAssist NDK 1.5.0+** (`dev.codeassist.ndk`). Optional, but required for linking. Use the
   fork at `apexmiguel9-hub/codeassist-ndk-plugin`; it exports the toolchain service this plugin binds to.
2. Install this plugin's arm64 APK.
3. In CodeAssist, enable it under Settings → tools → Plugins.

The host IDE is the fork at `apexmiguel9-hub/CodeAssist`, now merged with upstream 3.51.2. Ready-to-install
APKs are published in each repository's Releases:

- IDE: `apexmiguel9-hub/CodeAssist` → `fork-3.51.2`
- NDK bridge: `apexmiguel9-hub/codeassist-ndk-plugin` → `v1.5.0-rust-bridge`
- This plugin: `apexmiguel9-hub/rust-plugin` → `v0.1.21` (built with the staged `rustdoc`-enabled toolchain)

The staged toolchain itself is cached as the prerelease `rust-toolchain-5a52a59bbe2e` in this repository.

The manifest declares `optionalDependsOn = ["dev.codeassist.ndk"]`, so load order is correct when the NDK
plugin is present and startup still succeeds when it is not. The command **Rust: toolchain status** reports
which half is available and why.

## How the toolchain is packaged

Android 10+ will not `execve()` a file an app wrote into its own `dataDir`, so everything the plugin RUNS as
a tool is installed by the package manager from `jniLibs/<abi>/lib*.so`; everything it only READS is one named
asset, `assets/rust-toolchain.zip`, unpacked once into `<privateDataDir>/rust/`.

Project files live on a no-exec FUSE mount, so `/system/bin/linker64` can open a freshly built binary there
but cannot map its executable segment. `librustrun2.so` first copies that binary into
`<privateDataDir>/run/` (a normal filesystem, labelled `app_data_file`, where SELinux grants `execute` to the
platform linker), then starts it with `linker64 <copy>`. Output goes back to the Run console.

| Binary | Purpose |
| --- | --- |
| `librustcwrap.so` | Inserts `--sysroot=<privateDataDir>/rust` and fixes the loader path, then execs real rustc. |
| `libcargowrap.so` | Fixes `RUSTC`, `RUST_SRC_PATH` and loader path, then execs real cargo. |
| `librust_analyzer.so` | LSP server, started with no arguments (stdio is the default; `--stdio` is rejected). |
| `librustlinker.so` | Cargo's linker: builds `<NDK driver> clang @<response> <cargo args>` and execs it. |
| `librustrun2.so` | Cargo's runner for `run`/tests: copies the built binary from the no-exec project mount into `<privateDataDir>/run/`, then starts that copy with `/system/bin/linker64`. |
| `librustrun.so` | Earlier runner kept for compatibility: `linker64` directly on the project path, which fails to map an executable segment on FUSE. |

`rustc`, `cargo` and `rust-analyzer` ship with an absolute Termux `RUNPATH`. The staging script rewrites it
to `$ORIGIN` and also passes `LD_LIBRARY_PATH`, so no host path is assumed. Versioned SONAMEs that Android's
installer cannot install (`libssl.so.3`, `libz.so.1`, …) are renamed and every `NEEDED` entry is rewritten.

The linker wrapper never embeds clang. It reads `RUST_NDK_DRIVER`, `RUST_LINK_RSP` and `RUST_NDK_LIBDIR`
from the toolchain's link plan; the response file carries `--target`, `--sysroot`, `-resource-dir`,
`--ld-path=<libld-gnu-lld.so>` and the 16 KB page-size flags exported by the NDK bridge.

## Building from source

The toolchain bytes are built separately and cached by identity. A checked-out IDE build alone produces an
APK that installs and reports "no Rust toolchain for this device's ABI", which is intentional: it is the
same state an unsupported device sees.

```bash
cd tools/rust-toolchain
./toolchain-key.sh                       # stable key for the pinned Rust + staging scripts
./build-rust-toolchain.sh                # requires rustc 1.100.0, clang, patchelf, python3
cd ../..
./gradlew assembleRelease                # packages build/out into an arm64 APK
./gradlew test                           # pure JVM tests; no device or compiler needed
```

Overrides: `RUST_PREFIX`, `RUST_TOOLCHAIN_OUT`, `HOST_ABI`, `RUST_TARGET`, and on the Gradle side
`-Prust.toolchain.dir=…`, `-Prust.abis=arm64-v8a,x86_64`, `-Prust.universalApk`. CI caches one prerelease
per `toolchain-key.sh` value instead of rebuilding ~300 MB on every plugin change.

## Model and extension points

| Contribution | Extension point |
| --- | --- |
| `.rs` routing | `platform.fileType` |
| rust-analyzer | `platform.languageServer` |
| `[rust]` config | `platform.facetCodec` |
| `rust-lib` / `rust-app` modules | `platform.moduleType` |
| console / JNI templates | `platform.projectTemplate` |
| Cargo check/build tasks | `platform.buildPlugin` |
| cargo check/run/test | `platform.runTaskProvider` |
| language + icon | UI facet registration |

The NDK bridge is resolved with `ServiceKey<Any>("dev.codeassist.ndk.toolchain")` and bound **structurally**
by reflection: installed plugins have separate classloaders, so casting to a locally compiled copy of the
contract interface would throw `ClassCastException`. Every contract type is a JDK type. See
`NdkToolchainBridgeAdapter.kt`.

## Limits

- `cargo check` works without clang. Linking does not; the failure is explicit rather than silent.
- Projects with crates.io dependencies need network access. The plugin feeds Android's system root store to
  bundled Cargo/libcurl (`CARGO_HTTP_CAINFO`, `CURL_CA_PATH`), so no desktop CA bundle is required.
- Cargo's `target/` lives in the plugin's private storage because build scripts are host executables and
  project directories are FUSE/noexec. Only the finished `.so` is copied into the project's jniLibs.
- The NDK response file is mode-neutral: Rust adds `-shared` for cdylib itself. Forcing it globally would
  also break host build scripts, which would be linked as `.so` files with no interpreter.
- Cargo build scripts are spawned through `/system/bin/linker64` by a small `LD_PRELOAD` shim. Android allows
  an app to load an ELF from its data directory with the platform linker, but denies `execute_no_trans` on a
  direct `execve`.
- Only targets the plugin has `std`/rlibs for can be built. Cross-ABI builds need that ABI's staged
  toolchain installed as a separate APK.
- `RUSTFLAGS` comes from the facet; arbitrary project-level `.cargo/config.toml` is preserved, but the
  plugin rewrites `[target.<triple>].linker` and `[env]` for linking.
- Slint is deliberately not in the default template list. Its crate, feature and `android_main` shape are
  present in `RustSlintTemplate`, but it is registered only after the four on-device go/no-go checks pass
  (crate check, cdylib link, APK packaging with resources, first render on arm64). The NDK plugin currently
  ships NDK r27c while Slint's prebuilt Skia asks for r30+, so a real device run is the gate.

## Licences

The plugin's own code is under the repository licence. The staged toolchain carries third-party code:
Rust (MIT/Apache-2.0), LLVM (Apache-2.0 with LLVM exception), OpenSSL (Apache-2.0), zlib (zlib),
zstd (BSD-2-Clause), libxml2 (MIT) and Bionic headers (Apache-2.0/BSD). `build-rust-toolchain.sh` copies the
available upstream licence files into `assets/licenses/`; the release APK packages that directory.
