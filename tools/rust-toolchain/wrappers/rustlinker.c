/*
 * Rust-to-NDK linker bridge.
 *
 * Cargo calls this file as its linker. It turns that call into the exact invocation the NDK plugin's multicall
 * clang expects:
 *
 *    <libllvmtools.so> clang [@response] [--driver-mode=g++] <cargo args...>
 *
 * Two details are load-bearing:
 *  - argv[1] must be "clang" because the LLVM driver dispatches on it when argv[0] is libllvmtools.so;
 *  - the flags live in a response file because RUSTFLAGS quoting on Android is not reliable, and one argument
 *    per line keeps paths with spaces intact.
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

static void prepend_library_path(const char *first, const char *second) {
    const char *old = getenv("LD_LIBRARY_PATH");
    size_t len = strlen(first) + strlen(second) + (old ? strlen(old) + 2 : 0) + 1;
    char *value = malloc(len);
    if (!value) return;
    if (old) snprintf(value, len, "%s:%s:%s", first, second, old);
    else snprintf(value, len, "%s:%s", first, second);
    setenv("LD_LIBRARY_PATH", value, 1);
    free(value);
}

/* Reads one argument per non-empty line. A leading '#' is a comment. Returns a malloc'd argv tail. */
static int read_response(const char *path, char ***out) {
    FILE *f = fopen(path, "rb");
    if (!f) return -1;
    if (fseek(f, 0, SEEK_END) != 0) { fclose(f); return -1; }
    long size = ftell(f);
    if (size < 0 || fseek(f, 0, SEEK_SET) != 0) { fclose(f); return -1; }
    char *data = malloc((size_t)size + 1);
    if (!data) { fclose(f); return -1; }
    size_t read = fread(data, 1, (size_t)size, f);
    fclose(f);
    data[read] = '\0';

    size_t capacity = 16, count = 0;
    char **args = calloc(capacity, sizeof(char *));
    if (!args) { free(data); return -1; }
    char *line = data;
    while (line && *line) {
        char *end = strchr(line, '\n');
        if (end) *end = '\0';
        size_t n = strlen(line);
        while (n && (line[n - 1] == '\r' || line[n - 1] == ' ')) line[--n] = '\0';
        if (n && line[0] != '#') {
            if (count + 1 >= capacity) {
                capacity *= 2;
                char **grown = realloc(args, capacity * sizeof(char *));
                if (!grown) { free(args); free(data); return -1; }
                args = grown;
            }
            args[count++] = line;
        }
        line = end ? end + 1 : NULL;
    }
    args[count] = NULL;
    *out = args;
    return (int)count;
}

int main(int argc, char **argv) {
    const char *driver = getenv("RUST_NDK_DRIVER");
    const char *rsp = getenv("RUST_LINK_RSP");
    const char *ndk_libdir = getenv("RUST_NDK_LIBDIR");
    char dir[PATH_MAX];
    if (!driver || !rsp || self_dir(dir, sizeof(dir)) != 0) {
        fputs("rustlinker: RUST_NDK_DRIVER, RUST_LINK_RSP and /proc/self/exe are required\n", stderr);
        return 2;
    }
    prepend_library_path(ndk_libdir ? ndk_libdir : dir, dir);

    char **response = NULL;
    int response_count = read_response(rsp, &response);
    if (response_count < 0) {
        fprintf(stderr, "rustlinker: cannot read %s: %s\n", rsp, strerror(errno));
        return 2;
    }

    int cxx = getenv("RUST_LINK_CXX") != NULL;
    size_t total = 2 + (size_t)response_count + (cxx ? 1u : 0u) + (size_t)(argc - 1) + 1;
    char **child = calloc(total, sizeof(char *));
    if (!child) { free(response); return 2; }
    size_t at = 0;
    child[at++] = (char *)driver;
    child[at++] = (char *)"clang";
    if (cxx) child[at++] = (char *)"--driver-mode=g++";
    for (int i = 0; i < response_count; i++) child[at++] = response[i];
    for (int i = 1; i < argc; i++) child[at++] = argv[i];
    child[at] = NULL;

    execv(driver, child);
    int saved = errno;
    fprintf(stderr, "rustlinker: cannot exec %s: %s\n", driver, strerror(saved));
    free(child);
    free(response);
    return 2;
}
