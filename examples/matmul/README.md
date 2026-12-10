# MatMul: getting-started example

A small TornadoVM program used by the [getting-started guide](../../docs/USER_GUIDE.md#getting-started).

- `MatMul <size> <iterations>` multiplies two `size × size` matrices `iterations` times.
- `--sequential` runs plain Java (the baseline).
- `--transfers=every` (default) copies the inputs to the device in every execution, a common mistake.
  `--transfers=once` copies them once (`DataTransferMode.FIRST_EXECUTION`), which is the fix the
  advisor suggests.
- Task graph `s0`, task `t0`.
- The output line ends with `checksum=` (one element of the result), `matrix_sum=` and `matrix_digest=`
  (the whole result, the digest weighted by position). Every element is exact in float, so a run on a
  device and `--sequential` must print the same `matrix_sum` and `matrix_digest`: that checks the
  whole matrix, e.g. after changing the kernel.

Build with the TornadoVM API on the classpath. `TORNADO_SDK` must point to the TornadoVM SDK; with
SDKMAN it may not be set, and `tornado-perf --json system | grep '"sdk"'` prints the one the toolkit uses:

```bash
export TORNADO_SDK=/path/to/tornadovm-sdk   # if it is not set
javac -cp "$TORNADO_SDK/share/java/tornado/*" -d classes MatMul.java
```

If your TornadoVM SDK keeps its JARs elsewhere, point `-cp` at the folder that contains
`tornado-api-*.jar`.
