# Building the applications

How to build the TornadoVM Performance Toolkit for **macOS**, **Linux** and **Windows**, by hand and
in CI, and what to check before a release.

## 1. How the app is put together

The toolkit is a Python program with an HTML/CSS/JavaScript interface. **pywebview** shows that
interface in the operating system's own web engine. Pages load from files; the app starts no web
server.

| | macOS | Windows | Linux |
|---|---|---|---|
| Web engine | WKWebView (part of macOS) | WebView2 / Edge (part of Windows 10/11) | WebKitGTK (from the distribution) |
| Package | `.app` inside a `.dmg` | per-user installer `.exe` | `.tar.gz` bundle with `install.sh` |
| Made with | PyInstaller + `hdiutil` | PyInstaller + Inno Setup | wheels + a virtual environment |
| Python inside | bundled | bundled | the system's Python 3.11+ |
| Separate builds | Apple silicon (arm64) and Intel (x86_64) | x64 | one bundle for all |

Each package must be **built on its own operating system**. PyInstaller cannot cross-build, so a
macOS app is built on a Mac and a Windows installer on Windows. Apple silicon and Intel Macs each
need their own build.

**Linux is not frozen.** GTK and WebKitGTK are LGPL. The toolkit is Apache-2.0 and bundles only
permissively licensed code, so on Linux it uses the distribution's GTK/WebKit through PyGObject.
The bundle carries the toolkit's wheels; `install.sh` installs them into a private virtual
environment.

Files involved:

| File | Purpose |
|---|---|
| `packaging/pyinstaller/tornadovm-perf-toolkit.spec` | PyInstaller build (macOS, Windows): one-folder app; bundles the UI, Plotly, pywebview and the core package's data (compatibility matrix, app recipes) |
| `packaging/pyinstaller/launch.py` | entry point of the frozen app |
| `packaging/macos/make_dmg.sh` | `.app` → `.dmg`; optional signing and notarization |
| `packaging/macos/icon.icns`, `packaging/windows/icon.ico` | app icons (made from `packaging/icons/icon.svg` with `make_icons.py`) |
| `packaging/windows/installer.iss` | Inno Setup script: per-user installer, Start menu entry, optional desktop shortcut |
| `packaging/linux/install.sh`, `uninstall.sh` | Linux install into `~/.local/share/tornadovm-perf-toolkit` and `~/.local/bin`, with a menu entry |
| `tools/check_licenses.py` | fails if anything to be bundled is not permissively licensed |
| `.github/workflows/release.yml` | builds every package in CI (section 6) |

## 2. Common steps (every platform)

You need **Python 3.11 or later**. Release builds use 3.12.

1. Start from a clean checkout of the version to release.
2. Build in a **fresh virtual environment** that holds only the toolkit. Everything installed in it
   is checked by the license check and bundled by PyInstaller. (A runner's own Python once had
   `certifi`, which is MPL-2.0, and failed the check, although the toolkit does not use it.)
3. Install the four packages, run the license check, then build.
4. Self-test the result: `--self-test` checks, without opening a window, that the UI files, Plotly,
   the compatibility matrix and the app recipes are in place.

The version comes from the packages (`app/src/tornadovm_perf_toolkit/__init__.py` and the
`pyproject.toml` files). Release tags look like `v0.1.0`.

## 3. macOS

**Needs:** macOS 11 or later, Xcode command-line tools (`xcode-select --install`), Python 3.11+.
Build on an Apple-silicon Mac for arm64 and on an Intel Mac for x86_64.

Create a clean environment and install:

```bash
python3 -m venv bundle-env
```

```bash
bundle-env/bin/python -m pip install --upgrade pip
```

```bash
bundle-env/bin/python -m pip install ./packages/tornadovm-pulse ./packages/tornadoviz ./packages/tornado-perf-core ./app
```

License check, then the app:

```bash
bundle-env/bin/python tools/check_licenses.py
```

```bash
bundle-env/bin/python -m pip install pyinstaller
```

```bash
bundle-env/bin/python -m PyInstaller packaging/pyinstaller/tornadovm-perf-toolkit.spec --noconfirm
```

Self-test the frozen app, then make the `.dmg`. Its file name includes the architecture, e.g.
`TornadoVM-Performance-Toolkit-0.1.0-macos-arm64.dmg`:

```bash
"dist/TornadoVM Performance Toolkit.app/Contents/MacOS/tornadovm-perf-toolkit" --self-test
```

```bash
packaging/macos/make_dmg.sh 0.1.0
```

**Signing and notarization (optional).** Without them, Gatekeeper blocks the first start: users
right-click the app and choose **Open**, or run
`xattr -dr com.apple.quarantine "/Applications/TornadoVM Performance Toolkit.app"`. To sign, set
these variables before `make_dmg.sh`:

| Variable | Value |
|---|---|
| `MACOS_SIGN_IDENTITY` | `Developer ID Application: <name> (<team id>)` from your keychain |
| `APPLE_ID`, `APPLE_TEAM_ID`, `APPLE_APP_PASSWORD` | Apple ID, team ID and an app-specific password, for notarization (`notarytool`) and stapling |

This needs an Apple Developer ID (Apple Developer Program).

**macOS specifics already handled by the app:**
- **Environment:** started from the Dock or Finder, the app reads `PATH`, `JAVA_HOME`,
  `TORNADOVM_HOME` and similar from the login shell, as Terminal has them.
- **Menu order:** pywebview adds its own Edit and View menus. The toolkit's navigation menu is
  therefore called **Go**, and **File** is moved next to the application menu.

## 4. Windows

**Needs:** Windows 10/11 x64, Python 3.11+ from python.org, Inno Setup 6
(`choco install innosetup`, or the installer from jrsoftware.org). WebView2 is part of Windows
10/11.

In PowerShell, from the repository root:

```powershell
py -3.12 -m venv bundle-env
```

```powershell
bundle-env\Scripts\python -m pip install --upgrade pip
```

```powershell
bundle-env\Scripts\python -m pip install ./packages/tornadovm-pulse ./packages/tornadoviz ./packages/tornado-perf-core ./app
```

```powershell
bundle-env\Scripts\python tools/check_licenses.py
```

```powershell
bundle-env\Scripts\python -m pip install pyinstaller
```

```powershell
bundle-env\Scripts\python -m PyInstaller packaging/pyinstaller/tornadovm-perf-toolkit.spec --noconfirm
```

Self-test, then the installer. Its file name is
`dist\TornadoVM-Performance-Toolkit-0.1.0-windows-x64-setup.exe`:

```powershell
& "dist\TornadoVM Performance Toolkit\tornadovm-perf-toolkit.exe" --self-test
```

```powershell
& "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe" /DAppVersion=0.1.0 packaging\windows\installer.iss
```

The installer is **per-user**: it needs no administrator rights and installs into
`%LOCALAPPDATA%\Programs\TornadoVM Performance Toolkit`. It adds a Start menu entry and, if chosen,
a desktop shortcut.

**Signing (optional).** Without a code-signing certificate, Windows SmartScreen warns on the first
run. To sign, use `signtool sign /f cert.pfx /p <password> /fd SHA256 /tr http://timestamp.digicert.com /td SHA256 <installer.exe>`
(Windows SDK).

**Windows specifics:**
- **pythonnet:** pywebview uses pythonnet and `clr-loader` to load WebView2. `clr-loader` has no
  license metadata on PyPI; the license check reads its MIT license file instead.
- **Encoding:** text files are read and written as UTF-8.

## 5. Linux

**Needs:** Python 3.11+ with `venv`, and the distribution's PyGObject and WebKitGTK:

| Distribution | Packages |
|---|---|
| Debian, Ubuntu | `python3-venv python3-gi gir1.2-webkit2-4.1` |
| Fedora | `python3-gobject webkit2gtk4.1` |
| Arch | `python-gobject webkit2gtk-4.1` |

Without them, the command-line tools still work; only the window does not open.

**Build the bundle**: the four wheels plus the install scripts:

```bash
python3 -m venv build-env && build-env/bin/pip install --upgrade pip build
```

```bash
for p in packages/tornadovm-pulse packages/tornadoviz packages/tornado-perf-core app; do build-env/bin/python -m build --wheel --outdir dist/wheels "$p"; done
```

```bash
V=0.1.0; mkdir -p "dist/tornadovm-perf-toolkit-$V-linux" && cp dist/wheels/*.whl packaging/linux/install.sh packaging/linux/uninstall.sh LICENSE THIRD_PARTY_NOTICES.md "dist/tornadovm-perf-toolkit-$V-linux/"
```

```bash
tar -C dist -czf "dist/tornadovm-perf-toolkit-$V-linux.tar.gz" "tornadovm-perf-toolkit-$V-linux"
```

**Install and check**, as a user would. `install.sh` creates a virtual environment with the
system's site packages (for PyGObject), links `tornadovm-perf-toolkit`, `tornado-perf`,
`tornadovm-pulse` and `tornadoviz` into `~/.local/bin`, and adds an application-menu entry:

```bash
./install.sh
```

```bash
~/.local/bin/tornado-perf system
```

```bash
~/.local/bin/tornadovm-perf-toolkit --self-test
```

`./uninstall.sh` removes the app; sessions and settings stay.

**Linux specifics:**
- **WebKitGTK version:** distributions ship WebKitGTK 4.0 or 4.1; `install.sh` accepts both and says
  what is missing.
- **Menu labels:** GTK rejects some characters in menu labels, such as `(`, `)` and `:`, and the
  window does not start. Keep menu labels plain.
- **Started from the menu:** the app reads `PATH`, `JAVA_HOME` and `TORNADOVM_HOME` from the login
  shell, as on macOS.

## 6. Building in CI (GitHub Actions)

`.github/workflows/release.yml` builds every package on GitHub's runners. It runs **only when
asked**: macOS minutes cost 10× and Windows minutes 2×.

| Trigger | Result |
|---|---|
| Label **`installers`** on a pull request | builds and self-tests every package; no release |
| **Actions → Release → Run workflow** | the same, on the chosen branch |
| A version tag `v1.2.3` | the same, plus a **draft GitHub release** with all packages attached |

Jobs:
- `wheels-and-linux` (Ubuntu): wheels, license check, Linux bundle, install smoke test.
- `desktop`: Windows, macOS Apple silicon (`macos-latest`) and macOS Intel (`macos-15-intel`).
  Each builds in a clean `bundle-env`, runs the license check, PyInstaller and the self-test, then
  makes the `.dmg` or the installer.
- `publish` (tags only): creates the draft release.

The packages appear as **Artifacts** of the run. Signing happens only when these repository
secrets exist:

| Secret | Used for |
|---|---|
| `MACOS_CERTIFICATE_P12` (base64), `MACOS_CERTIFICATE_PASSWORD`, `MACOS_SIGN_IDENTITY` | signing the `.app` and `.dmg` |
| `APPLE_ID`, `APPLE_TEAM_ID`, `APPLE_APP_PASSWORD` | notarization |
| `WINDOWS_CERTIFICATE_PFX` (base64), `WINDOWS_CERTIFICATE_PASSWORD` | signing the installer |

To make a release: merge, then tag `v0.1.0` and push the tag. Check the draft release's files,
edit its notes, and publish it.

## 7. Before a release

- [ ] Tests pass on all three systems. Add the label `ci` to the pull request, or use **Actions →
      CI → Run workflow**.
- [ ] Packages build and self-test: label `installers`, or **Actions → Release → Run workflow**.
- [ ] **Open the window by hand on each system.** The UI tests run in Chromium, not in WKWebView,
      WebView2 or WebKitGTK; engine-specific problems only show up in the real window. Check:
  - the menus and the theme switch;
  - Home and both profiling pages;
  - Setup → System lists the devices;
  - a Java profiling run;
  - a TornadoVM profiling run on a real GPU, if the machine has one.
- [ ] Version numbers updated; `THIRD_PARTY_NOTICES.md` up to date (`tools/check_licenses.py`
      prints every bundled package and its license).
- [ ] Signing certificates in place, or a note in the release text on how to open unsigned builds.

## 8. Troubleshooting

| Problem | Cause and fix |
|---|---|
| License check fails for a package the toolkit does not use | The environment is not clean: build in a fresh virtual environment (section 2). |
| License check reports `UNKNOWN` | The package has no license metadata; the check falls back to its license file. If it has none, review the license by hand and add the package to `REVIEWED` in `tools/check_licenses.py`, with the reason. |
| `--self-test` reports missing files | A data file was not bundled: check the `collect_data_files` lines in the PyInstaller spec. |
| macOS: "cannot be opened because the developer cannot be verified" | Unsigned build: right-click → Open, or sign and notarize (section 3). |
| Windows: SmartScreen warning | Unsigned installer: sign it (section 4). |
| Linux: the window does not open; the command-line tools work | PyGObject or WebKitGTK missing: install the distribution packages (section 5). |
| The app finds no TornadoVM or JDK when started from the Dock or menu, but does from a terminal | The login shell does not set `TORNADOVM_HOME` / `JAVA_HOME`: set them there, or choose the folders in **Settings**. |
