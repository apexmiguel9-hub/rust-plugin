/*
 * Cargo wrapper: fixes RUSTC, RUST_SRC_PATH and the loader path, then execs the real cargo.
 * Kotlin sets RUST_SYSROOT and CARGO_HOME before starting this process.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static int self_dir(char *out, size_t cap) {
    ssize_t n = readlink("/proc/self/exe", out, cap - 1);
    if (n <= 0) return -1;
    out[n] = '\0';
    char *slash = strrchr(out, '/');
    if (!slash) return -1;
    *slash = '\0';
    return 0;
}

static void prepend_library_path(const char *dir) {
    const char *old = getenv("LD_LIBRARY_PATH");
    size_t len = strlen(dir) + (old ? strlen(old) + 1 : 0) + 1;
    char *value = malloc(len);
    if (!value) return;
    if (old) snprintf(value, len, "%s:%s", dir, old);
    else snprintf(value, len, "%s", dir);
    setenv("LD_LIBRARY_PATH", value, 1);
    free(value);
}

int main(int argc, char **argv) {
    char dir[PATH_MAX];
    const char *sysroot = getenv("RUST_SYSROOT");
    if (self_dir(dir, sizeof(dir)) != 0 || !sysroot) {
        fputs("cargowrap: RUST_SYSROOT is not set or /proc/self/exe is unavailable\n", stderr);
        return 2;
    }
    prepend_library_path(dir);

    char rustc[PATH_MAX];
    char rustdoc[PATH_MAX];
    char src[PATH_MAX];
    char cargo[PATH_MAX];
    snprintf(rustc, sizeof(rustc), "%s/librustcwrap.so", dir);
    snprintf(rustdoc, sizeof(rustdoc), "%s/librustdocwrap.so", dir);
    snprintf(src, sizeof(src), "%s/lib/rustlib/src/rust/library", sysroot);
    snprintf(cargo, sizeof(cargo), "%s/libcargo.so", dir);

    setenv("RUSTC", rustc, 1);
    setenv("RUSTDOC", rustdoc, 1);
    if (!getenv("RUST_SRC_PATH")) setenv("RUST_SRC_PATH", src, 1);

    char **child = calloc((size_t)argc + 2, sizeof(char *));
    if (!child) return 2;
    child[0] = (char *)"cargo";
    for (int i = 1; i < argc; i++) child[i] = argv[i];
    child[argc] = NULL;

    execv(cargo, child);
    int saved = errno;
    fprintf(stderr, "cargowrap: cannot exec %s: %s\n", cargo, strerror(saved));
    free(child);
    return 2;
}
