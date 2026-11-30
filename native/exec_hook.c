/*
 * Cargo build scripts are ELF executables written by the app into its private data directory. Android's
 * SELinux policy allows `execute` on app_data_file but denies `execute_no_trans` from untrusted_app, so a
 * plain execve() from Cargo fails with EACCES. The platform linker lives in an executable location and can
 * load such an ELF without a second execve, which is how the `cargo run` runner already works.
 *
 * This library is preloaded into Cargo (and rust-analyzer's Cargo child). It only rewrites spawns of
 * `build_script_build`; every other program is passed through unchanged.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <spawn.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static const char LINKER[] = "/system/bin/linker64";

static int is_build_script(const char *path) {
    return path != NULL && strstr(path, "build_script_build") != NULL;
}

/* argv[0] for a build script is its own path, but be defensive about a bare argv[0] from execvp(). */
static int argv_is_build_script(char *const argv[]) {
    return argv != NULL && is_build_script(argv[0]);
}

static char **linker_argv(const char *path, char *const argv[]) {
    size_t count = 0;
    while (argv != NULL && argv[count] != NULL) count++;
    char **out = calloc(count + 2, sizeof(char *));
    if (out == NULL) return NULL;
    out[0] = (char *)LINKER;
    out[1] = (char *)path;
    for (size_t i = 1; i < count; i++) out[i + 1] = argv[i];
    out[count + 1] = NULL;
    return out;
}

int posix_spawn(pid_t *pid, const char *path,
                const posix_spawn_file_actions_t *actions,
                const posix_spawnattr_t *attrs,
                char *const argv[], char *const envp[]) {
    static int (*real)(pid_t *, const char *, const posix_spawn_file_actions_t *,
                       const posix_spawnattr_t *, char *const [], char *const []) = NULL;
    if (real == NULL) real = dlsym(RTLD_NEXT, "posix_spawn");
    if (real == NULL || !is_build_script(path)) {
        return real != NULL ? real(pid, path, actions, attrs, argv, envp) : -1;
    }
    char **child = linker_argv(path, argv);
    if (child == NULL) return -1;
    int result = real(pid, LINKER, actions, attrs, child, envp);
    free(child);
    return result;
}

int posix_spawnp(pid_t *pid, const char *file,
                 const posix_spawn_file_actions_t *actions,
                 const posix_spawnattr_t *attrs,
                 char *const argv[], char *const envp[]) {
    static int (*real)(pid_t *, const char *, const posix_spawn_file_actions_t *,
                       const posix_spawnattr_t *, char *const [], char *const []) = NULL;
    if (real == NULL) real = dlsym(RTLD_NEXT, "posix_spawnp");
    if (real == NULL || !is_build_script(file)) {
        return real != NULL ? real(pid, file, actions, attrs, argv, envp) : -1;
    }
    char **child = linker_argv(file, argv);
    if (child == NULL) return -1;
    int result = real(pid, LINKER, actions, attrs, child, envp);
    free(child);
    return result;
}

int execve(const char *path, char *const argv[], char *const envp[]) {
    static int (*real)(const char *, char *const [], char *const []) = NULL;
    if (real == NULL) real = dlsym(RTLD_NEXT, "execve");
    if (real == NULL || !is_build_script(path)) {
        return real != NULL ? real(path, argv, envp) : -1;
    }
    char **child = linker_argv(path, argv);
    if (child == NULL) return -1;
    int result = real(LINKER, child, envp);
    free(child);
    return result;
}

int execvp(const char *file, char *const argv[]) {
    static int (*real)(const char *, char *const []) = NULL;
    if (real == NULL) real = dlsym(RTLD_NEXT, "execvp");
    if (real == NULL || !(is_build_script(file) || argv_is_build_script(argv))) {
        return real != NULL ? real(file, argv) : -1;
    }
    const char *path = is_build_script(file) ? file : argv[0];
    char **child = linker_argv(path, argv);
    if (child == NULL) return -1;
    int result = real(LINKER, child);
    free(child);
    return result;
}
