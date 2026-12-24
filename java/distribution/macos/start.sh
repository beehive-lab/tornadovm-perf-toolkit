#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Starts the window from "TornadoVM Performance Toolkit.app". Finder gives an app almost no environment, so this takes
# JAVA_HOME, PATH and the TornadoVM variables from the user's login shell (as in a terminal), then runs the same
# launcher as every other package. A missing JDK is said in a dialog, since nobody reads an app's stderr.
here=$(cd "$(dirname "$0")" && pwd)
: "${TORNADO_PERF_DIALOG:=1}"
export TORNADO_PERF_DIALOG

if [ ! -t 0 ] && [ -z "${TORNADO_PERF_KEEP_ENV:-}" ]; then
  out=$(mktemp -t tornado-perf-env) || out=
  if [ -n "$out" ]; then
    # shellcheck disable=SC2016
    "${SHELL:-/bin/zsh}" -ilc '/bin/echo TORNADO_PERF_ENV; /usr/bin/env; /bin/echo TORNADO_PERF_END' > "$out" 2>/dev/null < /dev/null &
    shell=$!
    n=0
    # at most 5 s: a login script may wait for something
    while [ $n -lt 50 ] && kill -0 $shell 2>/dev/null && ! grep -q '^TORNADO_PERF_END$' "$out"; do sleep 0.1; n=$((n + 1)); done
    kill $shell 2>/dev/null
    while IFS= read -r line; do
      case "$line" in PATH=*|JAVA_HOME=*|TORNADO_SDK=*|TORNADOVM_HOME=*|TORNADO_PERF_JAVA_HOME=*|TORNADO_PERF_OPTS=*) export "${line?}" ;; esac
    done <<EOF
$(sed -n '/^TORNADO_PERF_ENV$/,/^TORNADO_PERF_END$/p' "$out")
EOF
    rm -f "$out"
  fi
fi

# the Java version of a JDK folder, from its release file; 0 when unknown
feature() {
  f=$(sed -n 's/^JAVA_VERSION="\{0,1\}\([0-9]*\).*/\1/p' "$1/release" 2>/dev/null | head -n 1)
  echo "${f:-0}"
}
# no JDK 21+ named by the shell: the newest one installed in macOS's folders for JDKs
if [ -z "${TORNADO_PERF_JAVA_HOME:-}" ]; then
  java=$(command -v java 2>/dev/null)
  if { [ -n "${JAVA_HOME:-}" ] && [ "$(feature "$JAVA_HOME")" -lt 21 ]; } \
     || { [ -z "${JAVA_HOME:-}" ] && { [ -z "$java" ] || [ "$java" = /usr/bin/java ]; }; }; then
    found=$(/usr/libexec/java_home -v 21+ 2>/dev/null)
    if [ -n "$found" ] && [ "$(feature "$found")" -ge 21 ]; then
      TORNADO_PERF_JAVA_HOME=$found
      export TORNADO_PERF_JAVA_HOME
    fi
  fi
fi

cd "$HOME" || cd /
exec "$here/tornado-perf/bin/tornadovm-perf-toolkit" "$@"
