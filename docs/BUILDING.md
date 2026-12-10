# Building the applications

The toolkit is built from `java/` with JDK 21 or later and Maven. `jpackage` (part of the JDK) makes
the installers, each with its own trimmed Java runtime, so users need no JDK. It builds for the OS it
runs on: build on macOS, Linux and Windows to get all three.

## Build and test

```bash
cd java
mvn package                 # build and test (on Linux without a display: xvfb-run -a mvn package)
./run.sh --self-test        # load the UI, call the bridge, print {"ok": true, ...}
```

The tests' stand-in TornadoVM launcher, `nvidia-smi`, `nsys` and applications are small Python 3
scripts in `java/testdata`; without Python those tests are skipped.

## Installers

| OS | Command | Result in `java/target/dist` | Needs |
|---|---|---|---|
| Linux | `./package.sh installer` | `tornadovm-performance-toolkit_0.1.0-<count>.git<commit>_amd64.deb` (`TYPE_LINUX=rpm ./package.sh installer` for `.rpm`) | `fakeroot` (`rpm-build` for `.rpm`) |
| macOS | `./package.sh installer` | `TornadoVM Performance Toolkit-0.1.0.dmg` | Xcode command-line tools |
| Windows | `package.cmd installer` | `TornadoVM Performance Toolkit-0.1.0.msi` | the WiX Toolset on `PATH` |

Without `installer`, the same scripts build an app image (a folder with the app and its runtime). The
app image and every installer have two launchers: the window, and `tornado-perf` (the command line; in
`bin/` on Linux, `Contents/MacOS/` on macOS, next to the app's `.exe` on Windows).

- **Linux:** the `.deb` uses the control file and scripts in `java/jpackage/linux`: portable
  dependencies, `tornado-perf` on the PATH through `update-alternatives`, and it installs on servers
  without a desktop. Its release is `<commit count>.git<commit>`, so a newer build installs as an
  upgrade; build from a full clone (a shallow one counts fewer commits). `RELEASE=` sets another.
- **macOS:** jpackage refuses a version that starts with 0 there, so `package.sh` builds the app with
  a stand-in version and writes the real one into `Info.plist`, then signs the app ad hoc. Developer ID
  signing and notarization are not wired up yet: on another Mac, open it the first time with
  right-click → Open.
- **Windows:** the `.msi` adds a Start-menu entry and asks about a desktop shortcut.

The icons are in `packaging/` (`packaging/icons/make_icons.py` makes them from `icon.svg`).

## In CI

`.github/workflows/release.yml` builds the `.deb`, both `.dmg` (Apple silicon, Intel) and the `.msi`,
self-tests the command line of the `.deb` and the macOS app, signs the `.msi` when the
`WINDOWS_CERTIFICATE_PFX` and `WINDOWS_CERTIFICATE_PASSWORD` secrets exist, and builds the TornadoPulse
and TornadoViz wheels. It runs on a version tag (`v1.2.3`: a draft GitHub release), with
**Actions → Release → Run workflow**, or the label `installers` on a pull request (no release).

## Before a release

1. `python3 tools/ci.py` on Linux, and the `javafx` stage on macOS and Windows (CI with "hosted").
2. The hardware checks of docs/VALIDATION.md on the machines that have the GPUs.
3. Tag `v<version>` and review the draft release.

The package version is `VERSION` in `java/package.sh` and `java/package.cmd`.
