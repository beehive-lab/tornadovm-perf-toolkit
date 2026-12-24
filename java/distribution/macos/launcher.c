// SPDX-License-Identifier: Apache-2.0
// The executable of "TornadoVM Performance Toolkit.app": runs Contents/Resources/start.sh in this same process, which
// ends as the JVM. A compiled file and not the script itself, since macOS signs and starts those without exceptions.
#include <libgen.h>
#include <limits.h>
#include <mach-o/dyld.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

int main(int argc, char **argv) {
    char raw[PATH_MAX], self[PATH_MAX], script[PATH_MAX];
    uint32_t size = sizeof raw;
    if (_NSGetExecutablePath(raw, &size) != 0 || realpath(raw, self) == NULL) return 1;
    if (snprintf(script, sizeof script, "%s/../Resources/start.sh", dirname(self)) >= (int) sizeof script) return 1;
    char **args = calloc((size_t) argc + 2, sizeof *args);
    if (args == NULL) return 1;
    args[0] = "/bin/sh";
    args[1] = script;
    for (int i = 1; i < argc; i++) args[i + 1] = argv[i];
    execv(args[0], args);
    perror("tornado-perf");
    return 1;
}
