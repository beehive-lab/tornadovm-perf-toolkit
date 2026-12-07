# MatMul: getting-started example

A small TornadoVM program used by the [getting-started guide](../../docs/GETTING_STARTED.md).

- `MatMul <size> <iterations>` multiplies two `size × size` matrices `iterations` times.
- `--sequential` runs plain Java (the baseline).
- `--transfers=every` (default) copies the inputs to the device in every execution, a common mistake.
  `--transfers=once` copies them once (`DataTransferMode.FIRST_EXECUTION`), which is the fix the
  advisor suggests.
- Task graph `s0`, task `t0`.

Build with the TornadoVM API on the classpath. `TORNADO_SDK` must point to the TornadoVM SDK; with
SDKMAN it may not be set, and `tornado-perf --json system | grep '"sdk"'` prints the one the toolkit uses:

```bash
export TORNADO_SDK=/path/to/tornadovm-sdk   # if it is not set
javac -cp "$TORNADO_SDK/share/java/tornado/*" -d classes MatMul.java
```

If your TornadoVM SDK keeps its JARs elsewhere, point `-cp` at the folder that contains
`tornado-api-*.jar`.
