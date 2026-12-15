# Contributing

Thank you for helping. This page says how to build and test the toolkit, the rules every change keeps, and, step by
step, where the code changes for the four most common extensions: a profiler, an advisor finding, a command and a
backend. How the code is organised is in [java/README.md](java/README.md); building, packaging, local CI and hardware
validation are in [docs/DEVELOPING.md](docs/DEVELOPING.md).

## Contributor License Agreement

Like TornadoVM, this project asks every contributor to sign a Contributor License Agreement (CLA) once, before a pull
request can be merged. When you open your first pull request, the **license/cla** check links to the agreement on
[CLA Assistant](https://cla-assistant.io/beehive-lab/tornadovm-perf-toolkit); read it and sign with your GitHub account.
Sign with the same email address you commit with (`git config user.email`), so the check can match your commits; if a
commit was made with another address, the check lists it.

## Build and test

```bash
cd java
webview/build.sh                          # once: the window's native library (see DEVELOPING.md for its build tools)
xvfb-run -a mvn package                   # build and every test (without xvfb-run where there is a display)
python3 ../tools/ci.py --stages licenses,java   # what CI runs: strict tests, the window, the packages, license checks
./tornado-perf --debug system             # what the toolkit detects and runs, on stderr
```

The tests use small Python 3 stand-ins for TornadoVM and the vendor tools (`java/testdata`). Without Python or a
display, some tests skip themselves; CI runs Maven with `-Dtornado.perf.strict=true`, where such a skip fails.

## Rules every change keeps

- **Only permissively licensed dependencies** (Apache-2.0, MIT, BSD), and as few as possible.
  `python3 tools/check_java_licenses.py` checks the jars the packages ship, `tools/check_licenses.py` the Python
  packages. A new runtime dependency also goes into `NOTICE`, `THIRD_PARTY_NOTICES.md` and the copyright file that
  `java/dist.sh` writes for the `.deb`.
- **No network server.** The window talks to Java through the web view's bound functions, the agent API over
  stdin/stdout; nothing listens on a port.
- **The `--json` contract stays backward compatible** ([docs/CLI_CONTRACT.md](docs/CLI_CONTRACT.md)). Fields may be
  added, never removed or changed in type: `CliContractTest` compares every command's document with the recorded
  contract-1 paths (`java/cli/src/test/resources/contract/v1-paths.json`).
- **Golden data changes only on purpose.** Many tests compare with recorded results (`expected.json`, `compat.json`,
  `docs/COMPATIBILITY.md`, the contract paths). When a change is meant to change them, run
  `mvn test -Dtornado.perf.updateFixtures=true`, read the `git diff` of those files, and say in the commit message
  why they changed ([parity/README.md](java/core/src/test/resources/parity/README.md)).
- **Words for people.** Messages, findings and docs say what happened and what to do, in plain sentences.

## Add a profiler (e.g. NVIDIA Nsight Compute)

All in `java/core` unless said otherwise. `ToolInfoTest` fails until the first three agree.

1. **Detection:** a `Spec` in `Tools.SPECS` (`Tools.java`): id, name, executables, folders to search per OS,
   version arguments, the systems it runs on.
2. **Description:** a `ToolInfo` in `ToolInfo.ALL` (`ToolInfo.java`), at its place on the System page: its layer
   (`device` for a vendor profiler), the short name findings use, and whether it records each kernel's time
   (`kernelTimes`: the advisor, correlation and the matrix check then read its `kernels` summary), is a profiler the
   *kernels* goal adds for its vendor (`deviceGoal`), or is cross-checked by `hwcheck` (`crossCheck`).
3. **Running it:** an `Adapters.Adapter` in `VendorAdapters.java` (`wrap` the launch, `collect` its files into
   artifacts), added to `VendorAdapters.ALL`; a summarizer registered in `VendorAdapters.register` turns its output
   into the session's summary (`kernels`, `metrics`).
4. **Where it works:** rules in `core/src/main/resources/tornado-perf/compat/matrix.toml` (one per backend or vendor
   where it differs, with `verified = false` until checked on hardware), and install steps in `compat/install_help.toml`.
5. **Tests:** a stand-in tool in `java/testdata` (e.g. `fake_ncu.py`, like `fake_nsys.py`), a sample of its output in
   `core/src/test/resources/parity/vendor/files`, and a case in `VendorParityTest`. Then
   `mvn test -Dtornado.perf.updateFixtures=true` regenerates `docs/COMPATIBILITY.md` and `parity/compat.json`.
6. **Advisor (if it explains kernels):** findings 8–10 (`Advisor.vendorKernelMetrics`) read occupancy, stall and
   bandwidth metrics; name its metrics so `Advisor.explainsKernel` recognises them.
7. **Docs:** the tool lists in `README.md` and `docs/USER_GUIDE.md`, and the *External profiling tools* section of
   `THIRD_PARTY_NOTICES.md` (profilers are detected, never shipped).

## Add an advisor finding

1. **The rule:** a static method `void myFinding(Ctx ctx, List<Finding> findings)` in `Advisor.java`, added to
   `Advisor.RULES` (findings are listed in that order, then sorted by severity and impact). `Ctx` has what rules
   read: the profiler summary, steady-state time, transfer, kernel and dispatch time, executions, thresholds.
   Give the finding an id (kebab-case), a title, a severity (`high`, `medium`, `low`, `info`), its evidence (`ev`),
   a fix, and where it helps a snippet, `tryIt` and documentation.
2. **Thresholds** go into `Advisor.THRESHOLDS` (callers can override them); the goal to run next into
   `Advisor.NEXT_GOAL`.
3. **Agents:** if an agent should react to it in a particular way, add a hint in `AgentHints.java`.
4. **Tests:** a unit test in `AdvisorRulesTest` (a made-up run, above and below the threshold), and a recorded
   session in `core/src/test/resources/parity/advisor/sessions/<name>/` with its expected findings
   (`mvn test -Dtornado.perf.updateFixtures=true`, then check the diff).
5. **Docs:** a row in the findings table of `docs/USER_GUIDE.md` (*Reference → Findings*).

## Add a command to `tornado-perf`

1. **Parser:** `Cli.sub("name", help)` with its options in `Cli.java`, and a `case` in the dispatch `switch`.
2. **What it does:** a method in `CliCommands.java`. With `--json` it prints exactly one document with
   `"contract": 1`; errors use the codes listed in `CLI_CONTRACT.md` (a new code is added there).
3. **Contract:** a row in the table of `docs/CLI_CONTRACT.md` with its output fields. `CliContractTest` runs every
   command in that table (add yours to its run list, or to `NOT_RUN` with the reason) and checks the listed fields;
   `mvn test -Dtornado.perf.updateFixtures=true` records the new command's paths in the contract-1 snapshot and its
   help text in `cli/src/test/resources/parity/cli/expected.json`.
4. **Docs:** the command table in `docs/USER_GUIDE.md` (*Reference → Command line*).
5. **Agents (optional):** the same capability as an agent tool: its schema in
   `core/src/main/resources/tornado-perf/agent/tools.json` and a `case` in `AgentApi.call`, documented in
   `docs/AGENT_API.md`.

## Add a backend (e.g. a new TornadoVM backend)

1. **The name:** a `Backend` in `Backends.ALL` (`Backends.java`): its id, the name in the `Driver:` lines of
   `tornado --devices`, and what it runs. `matrix.toml` rules may then use the id.
2. **Device discovery:** `Devices.java` reads `tornado --devices`; add the backend's driver text where the parser
   needs it, and a sample output in `java/testdata/devices_*.txt` with its expected parse in
   `core/src/test/resources/parity/devices.json` (`CoreParityTest`).
3. **Compatibility:** a column in `CompatTable.COLUMNS` for the generated table, and rules for each tool in
   `matrix.toml`; then `mvn test -Dtornado.perf.updateFixtures=true` regenerates `docs/COMPATIBILITY.md`.
4. **Advice:** if the backend needs its own advice (as Metal does for matrix units), the rules in `Advisor.java`
   that test `backend`.
5. **Hardware:** `tornado-perf hwcheck --expect <backend>` on a machine that has it
   ([DEVELOPING.md](docs/DEVELOPING.md#validating-on-real-hardware)), and `verified = true` on the rules it confirms.

## Pull requests

- Sign the [CLA](#contributor-license-agreement) once; the **license/cla** check on your pull request turns green.
- One topic per pull request, with tests. Say what changed for users and, for golden data, why it changed.
- CI runs when a maintainer adds the label `ci` (and `ci-hosted` for macOS and Windows, `installers` for the
  packages); `python3 tools/ci.py` gives the same answers on your own machine.
- New files start with `SPDX-License-Identifier: Apache-2.0`.
