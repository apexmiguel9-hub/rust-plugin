/*
 * Cargo runner for Android 10+.
 *
 * Android forbids execve() of a file an app wrote itself, but the platform linker lives in an executable
 * location and can load an ELF from anywhere. Cargo's `runner` is a command prefix for `cargo run` and for the
 * test binaries, so this wrapper turns:
 *
 *     runner.sh target/aarch64-linux-android/debug/app
 *
 * into:
 *
 *     /system/bin/linker64 <absolute path>/target/.../app [args...]
 *
 * The absolute path matters: the Android linker rejects a relative program path.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "rustrun: usage: rustrun <program> [args...]\n");
        return 2;
    }

    const char *program = argv[1];
    char absolute[PATH_MAX];
    if (program[0] == '/') {
        snprintf(absolute, sizeof(absolute), "%s", program);
    } else {
        char cwd[PATH_MAX];
        if (!getcwd(cwd, sizeof(cwd))) {
            fprintf(stderr, "rustrun: getcwd failed: %s\n", strerror(errno));
            return 1;
        }
        snprintf(absolute, sizeof(absolute), "%s/%s", cwd, program);
    }

    const char *linker = getenv("RUST_RUN_LINKER");
    if (!linker || !*linker) linker = "/system/bin/linker64";

    char **args = calloc((size_t)argc + 1, sizeof(char *));
    if (!args) {
        fprintf(stderr, "rustrun: out of memory\n");
        return 1;
    }
    args[0] = (char *)linker;
    args[1] = absolute;
    for (int i = 2; i < argc; i++) args[i] = argv[i];
    args[argc] = NULL;

    execv(linker, args);
    fprintf(stderr, "rustrun: cannot start %s: %s\n", linker, strerror(errno));
    free(args);
    return 1;
}
