#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Build the tornado-perf command-line packages in java/target/dist. They hold only permissively licensed files
# (the toolkit, Jackson, Plotly.js; tools/check_java_licenses.py checks them) and run on the user's own JDK 21+:
#   tornado-perf-<version>.tar.gz   macOS, Linux (bin/tornado-perf)
#   tornado-perf-<version>.zip      Windows (bin\tornado-perf.cmd)
#   tornado-perf_<version>_all.deb  Debian, Ubuntu (/usr/bin/tornado-perf); needs dpkg-deb, skipped without it
#   tornado-perf.rb, tornado-perf.json   the Homebrew formula and the Scoop manifest for this version
# Version: TPK_VERSION (the release workflow sets it from the tag v1.2.3), else the Maven version.
set -euo pipefail
cd "$(dirname "$0")"
JAR_VERSION=0.1.0  # the Maven version: names the jars
VERSION=${TPK_VERSION:-$JAR_VERSION}
case "$VERSION" in *[!0-9.]*|.*|*.|*..*) echo "version must be numbers and dots (e.g. 1.2.3): $VERSION" >&2; exit 2 ;; esac
# the .deb Maintainer: "Name <email>"; set TPK_MAINTAINER in the release workflow (repository variable)
MAINTAINER=${TPK_MAINTAINER:-Beehive Lab <https://github.com/beehive-lab/tornadovm-perf-toolkit/issues>}
for tool in mvn zip tar; do
  command -v "$tool" >/dev/null || { echo "dist.sh needs $tool on the PATH" >&2; exit 2; }
done

[ "${SKIP_BUILD:-}" = 1 ] || mvn -q -B -pl cli -am package -DskipTests
NAME=tornado-perf-$VERSION
OUT=target/dist
STAGE=target/dist-stage/$NAME
rm -rf target/dist-stage "$OUT" && mkdir -p "$STAGE/bin" "$STAGE/lib" "$OUT"
cp distribution/bin/tornado-perf distribution/bin/tornado-perf.cmd "$STAGE/bin/"
cp cli/target/tornado-perf-cli-$JAR_VERSION.jar cli/target/lib/*.jar "$STAGE/lib/"
cp ../LICENSE ../NOTICE ../THIRD_PARTY_NOTICES.md "$STAGE/"
printf '%s\n' "$VERSION" > "$STAGE/VERSION"
cat > "$STAGE/README.txt" <<TXT
tornado-perf $VERSION: the TornadoVM Performance Toolkit's command line.

Needs a JDK 21 or later (for example Temurin, https://adoptium.net, or the JDK your TornadoVM uses):
it is taken from TORNADO_PERF_JAVA_HOME, else JAVA_HOME, else java on the PATH.

  bin/tornado-perf system        (macOS, Linux)
  bin\\tornado-perf.cmd system    (Windows)

Put bin/ on your PATH to call it as tornado-perf. Documentation:
https://github.com/beehive-lab/tornadovm-perf-toolkit/blob/main/docs/USER_GUIDE.md
TXT
chmod 755 "$STAGE/bin/tornado-perf"
# the same file dates in every build of a commit, so the archives are reproducible
# (GNU tar and touch; with BSD tools, e.g. on macOS, the archives are made without that)
STAMP=$(git log -1 --format=%ct 2>/dev/null || date +%s)
if tar --version 2>/dev/null | grep -q GNU; then
  find target/dist-stage -exec touch -h -d "@$STAMP" {} +
  (cd target/dist-stage && tar --sort=name --owner=0 --group=0 --numeric-owner --mtime="@$STAMP" -czf "../../$OUT/$NAME.tar.gz" "$NAME")
else
  (cd target/dist-stage && tar -czf "../../$OUT/$NAME.tar.gz" "$NAME")
fi
(cd target/dist-stage && find "$NAME" | LC_ALL=C sort | zip -q -X "../../$OUT/$NAME.zip" -@)

if command -v dpkg-deb >/dev/null; then
  DEB=target/dist-stage/deb
  mkdir -p "$DEB/DEBIAN" "$DEB/usr/share/tornado-perf" "$DEB/usr/share/doc/tornado-perf"
  cp -r "$STAGE/bin" "$STAGE/lib" "$DEB/usr/share/tornado-perf/"
  cp ../NOTICE ../THIRD_PARTY_NOTICES.md "$DEB/usr/share/doc/tornado-perf/"
  # Debian's copyright file: the licences of everything the package installs
  {
    echo "Format: https://www.debian.org/doc/packaging-manuals/copyright-format/1.0/"
    echo "Upstream-Name: TornadoVM Performance Toolkit"
    echo "Source: https://github.com/beehive-lab/tornadovm-perf-toolkit"
    echo
    echo "Files: *"
    echo "Copyright: The TornadoVM Performance Toolkit authors"
    echo "License: Apache-2.0"
    echo
    echo "Files: usr/share/tornado-perf/lib/jackson-*"
    echo "Copyright: FasterXML, LLC and the Jackson contributors"
    echo "License: Apache-2.0"
    echo
    echo "Files: usr/share/tornado-perf/lib/plotly.js-dist-min-*"
    echo "Copyright: 2016-2024 Plotly Technologies Inc."
    echo "License: MIT"
    echo
    echo "License: Apache-2.0"
    echo " On Debian systems the full text is in /usr/share/common-licenses/Apache-2.0."
    echo
    echo "License: MIT"
    sed 's/^$/./; s/^/ /' distribution/licenses/MIT-plotly.txt
  } > "$DEB/usr/share/doc/tornado-perf/copyright"
  cp distribution/deb/postinst distribution/deb/prerm "$DEB/DEBIAN/"
  SIZE=$(du -sk "$DEB/usr" | cut -f1)
  sed -e "s/@VERSION@/$VERSION/" -e "s/@SIZE@/$SIZE/" -e "s|@MAINTAINER@|$MAINTAINER|" distribution/deb/control > "$DEB/DEBIAN/control"
  find "$DEB" -exec touch -h -d "@$STAMP" {} +
  chmod -R u=rwX,go=rX "$DEB" && chmod 755 "$DEB/DEBIAN/postinst" "$DEB/DEBIAN/prerm" "$DEB/usr/share/tornado-perf/bin/tornado-perf"
  SOURCE_DATE_EPOCH=$STAMP dpkg-deb --root-owner-group -Zxz --build "$DEB" "$OUT/tornado-perf_${VERSION}_all.deb" >/dev/null
else
  echo "dpkg-deb not found: no .deb (apt install dpkg-dev, or build on Debian/Ubuntu)" >&2
fi

sha() { if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }
sed -e "s/@VERSION@/$VERSION/g" -e "s/@SHA256@/$(sha "$OUT/$NAME.tar.gz")/" distribution/homebrew-tornado-perf.rb > "$OUT/tornado-perf.rb"
sed -e "s/@VERSION@/$VERSION/g" -e "s/@SHA256@/$(sha "$OUT/$NAME.zip")/" distribution/scoop-tornado-perf.json > "$OUT/tornado-perf.json"
echo "Built in java/target/dist:"
ls "$OUT"
