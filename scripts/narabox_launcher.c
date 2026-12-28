/*
 * Lightweight Android native launcher for NaraBox Root TUN.
 *
 * Packaged as jniLibs/arm64-v8a/libboxcore.so (~10 KB) alongside libbox.so from libbox.aar.
 * Resolves the sibling libbox.so in the same nativeLibraryDir, loads it via dlopen(),
 * and delegates execution to the exported Go c-shared symbol narabox_run_root(argc, argv).
 *
 * This eliminates shipping a second ~63 MB Go sing-box binary while preserving the exact
 * CLI invocation, /proc/<pid>/cmdline ("narabox-root"), signal handling, and process isolation.
 */

#include <dlfcn.h>
#include <libgen.h>
#include <limits.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

typedef int (*narabox_run_root_fn)(int argc, char **argv);

int main(int argc, char **argv) {
    char self_path[PATH_MAX];
    ssize_t len = readlink("/proc/self/exe", self_path, sizeof(self_path) - 1);
    if (len <= 0 || (size_t)len >= sizeof(self_path) - 1) {
        if (len <= 0) {
            perror("narabox-launcher: readlink /proc/self/exe");
        } else {
            fprintf(stderr, "narabox-launcher: /proc/self/exe path truncated\n");
        }
        return 1;
    }
    self_path[len] = '\0';

    char *dir = dirname(self_path);
    char lib_path[PATH_MAX];
    int n = snprintf(lib_path, sizeof(lib_path), "%s/libbox.so", dir);
    if (n <= 0 || (size_t)n >= sizeof(lib_path)) {
        fprintf(stderr, "narabox-launcher: libbox.so path too long\n");
        return 1;
    }

    void *handle = dlopen(lib_path, RTLD_NOW | RTLD_GLOBAL);
    if (!handle) {
        fprintf(stderr, "narabox-launcher: dlopen %s failed: %s\n", lib_path, dlerror());
        return 1;
    }

    narabox_run_root_fn run_root = (narabox_run_root_fn)dlsym(handle, "narabox_run_root");
    if (!run_root) {
        fprintf(stderr, "narabox-launcher: dlsym narabox_run_root failed: %s\n", dlerror());
        return 1;
    }

    // Do not dlclose a Go c-shared library; return directly and let the OS reclaim on exit.
    return run_root(argc, argv);
}
