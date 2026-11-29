/*
 * Cargo runner that first copies the freshly built program into the plugin app's private internal directory.
 *
 * Project files live on the emulated FUSE mount (/storage/emulated/0), which is mounted no-exec: the platform
 * linker can open the program but cannot mmap its executable PT_LOAD segment there. Internal app storage is a
 * normal filesystem, so a copy there may be mappable by /system/bin/linker64 even though execve() itself is
 * forbidden for app-written files on targetSdk 29+.
 *
 * Usage (Cargo calls it as a runner prefix): rustrun2 <program> [args...]
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static int copy_file(const char *from, const char *to) {
    int in = open(from, O_RDONLY);
    if (in < 0) return -1;
    int out = open(to, O_WRONLY | O_CREAT | O_TRUNC, 0700);
    if (out < 0) { close(in); return -1; }
    char buf[16384];
    ssize_t n;
    while ((n = read(in, buf, sizeof(buf))) > 0) {
        ssize_t off = 0;
        while (off < n) {
            ssize_t w = write(out, buf + off, (size_t)(n - off));
            if (w <= 0) { close(in); close(out); return -1; }
            off += w;
        }
    }
    int rc = (n < 0) ? -1 : 0;
    close(in);
    close(out);
    return rc;
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "rustrun2: usage: rustrun2 <program> [args...]\n");
        return 2;
    }

    const char *program = argv[1];
    char absolute[PATH_MAX];
    if (program[0] == '/') {
        snprintf(absolute, sizeof(absolute), "%s", program);
    } else {
        char cwd[PATH_MAX];
        if (!getcwd(cwd, sizeof(cwd))) {
            fprintf(stderr, "rustrun2: getcwd failed: %s\n", strerror(errno));
            return 1;
        }
        snprintf(absolute, sizeof(absolute), "%s/%s", cwd, program);
    }

    const char *dir = getenv("RUST_RUN_DIR");
    char target[PATH_MAX];
    if (dir && *dir) {
        const char *base = strrchr(absolute, '/');
        base = base ? base + 1 : absolute;
        snprintf(target, sizeof(target), "%s/%s.%d", dir, base, (int)getpid());
        if (copy_file(absolute, target) != 0) {
            fprintf(stderr, "rustrun2: copy %s -> %s failed: %s\n", absolute, target, strerror(errno));
            return 1;
        }
        chmod(target, 0700);
    } else {
        snprintf(target, sizeof(target), "%s", absolute);
    }

    const char *linker = getenv("RUST_RUN_LINKER");
    if (!linker || !*linker) linker = "/system/bin/linker64";

    char **args = calloc((size_t)argc + 1, sizeof(char *));
    if (!args) return 1;
    args[0] = (char *)linker;
    args[1] = target;
    for (int i = 2; i < argc; i++) args[i] = argv[i];
    args[argc] = NULL;
    execv(linker, args);
    fprintf(stderr, "rustrun2: cannot start %s: %s\n", linker, strerror(errno));
    return 1;
}
