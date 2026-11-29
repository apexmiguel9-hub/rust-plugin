/*
 * rustdoc wrapper: adds --sysroot=<RUST_SYSROOT> and points the loader at the directory the APK installed.
 *
 * Cargo invokes rustdoc directly for doc tests. The staged binary is renamed librustdoc.so, so this wrapper
 * is exposed through RUSTDOC and execs it with the same sysroot fix as rustcwrap.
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
        fputs("rustdocwrap: RUST_SYSROOT is not set or /proc/self/exe is unavailable\n", stderr);
        return 2;
    }
    prepend_library_path(dir);

    char rustdoc[PATH_MAX];
    char flag[PATH_MAX];
    snprintf(rustdoc, sizeof(rustdoc), "%s/librustdoc.so", dir);
    snprintf(flag, sizeof(flag), "--sysroot=%s", sysroot);

    char **child = calloc((size_t)argc + 3, sizeof(char *));
    if (!child) return 2;
    child[0] = (char *)"rustdoc";
    child[1] = flag;
    for (int i = 1; i < argc; i++) child[i + 1] = argv[i];
    child[argc + 1] = NULL;

    execv(rustdoc, child);
    int saved = errno;
    fprintf(stderr, "rustdocwrap: cannot exec %s: %s\n", rustdoc, strerror(saved));
    free(child);
    return 2;
}
