/*
 *rustc wrapper: adds --sysroot=<RUST_SYSROOT> and points the loader at the directory the APK installed.
 *
 * Built as lib*.so because Android only installs files with that name from jniLibs, and executed from there.
 * The real rustc is renamed librustc.so and lives beside this wrapper.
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
        fputs("rustcwrap: RUST_SYSROOT is not set or /proc/self/exe is unavailable\n", stderr);
        return 2;
    }
    prepend_library_path(dir);

    char rustc[PATH_MAX];
    char flag[PATH_MAX];
    snprintf(rustc, sizeof(rustc), "%s/librustc.so", dir);
    snprintf(flag, sizeof(flag), "--sysroot=%s", sysroot);

    /* argv[0] is the tool name rustc reports to build scripts and rust-analyzer. */
    char **child = calloc((size_t)argc + 3, sizeof(char *));
    if (!child) return 2;
    child[0] = (char *)"rustc";
    child[1] = flag;
    for (int i = 1; i < argc; i++) child[i + 1] = argv[i];
    child[argc + 1] = NULL;

    execv(rustc, child);
    int saved = errno;
    fprintf(stderr, "rustcwrap: cannot exec %s: %s\n", rustc, strerror(saved));
    free(child);
    return 2;
}
