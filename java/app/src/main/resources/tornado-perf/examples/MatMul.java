// SPDX-License-Identifier: Apache-2.0
//
// Getting-started example for the TornadoVM Performance Toolkit.
//
//   java/tornado ... MatMul <size> <iterations> [--sequential] [--transfers=every|once]
//
//   --sequential        run plain Java (the baseline for device comparison)
//   --transfers=every   copy the input matrices to the device in every execution (default, naive)
//   --transfers=once    copy them only on the first execution (the fix the advisor suggests)
//
// Task graph "s0", task "t0": place it on a device with -Ds0.t0.device=<driver:device>.

import uk.ac.manchester.tornado.api.ImmutableTaskGraph;
import uk.ac.manchester.tornado.api.TaskGraph;
import uk.ac.manchester.tornado.api.TornadoExecutionPlan;
import uk.ac.manchester.tornado.api.annotations.Parallel;
import uk.ac.manchester.tornado.api.enums.DataTransferMode;
import uk.ac.manchester.tornado.api.types.arrays.FloatArray;

public class MatMul {

    /** C = A x B for square matrices stored row-major. Runs on the device. */
    public static void matrixMultiplication(FloatArray a, FloatArray b, FloatArray c, int size) {
        for (@Parallel int i = 0; i < size; i++) {
            for (@Parallel int j = 0; j < size; j++) {
                float sum = 0.0f;
                for (int k = 0; k < size; k++) {
                    sum += a.get(i * size + k) * b.get(k * size + j);
                }
                c.set(i * size + j, sum);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        int size = args.length > 0 ? Integer.parseInt(args[0]) : 512;
        int iterations = args.length > 1 ? Integer.parseInt(args[1]) : 10;
        boolean sequential = false;
        int transferMode = DataTransferMode.EVERY_EXECUTION;
        for (String arg : args) {
            if (arg.equals("--sequential")) {
                sequential = true;
            } else if (arg.equals("--transfers=once")) {
                transferMode = DataTransferMode.FIRST_EXECUTION;
            }
        }

        FloatArray a = new FloatArray(size * size);
        FloatArray b = new FloatArray(size * size);
        FloatArray c = new FloatArray(size * size);
        for (int i = 0; i < size * size; i++) {
            a.set(i, (i % 7) * 0.5f);
            b.set(i, (i % 5) * 0.25f);
        }

        long start = System.nanoTime();
        if (sequential) {
            for (int it = 0; it < iterations; it++) {
                matrixMultiplication(a, b, c, size);
            }
        } else {
            // Build the task graph and execution plan once; execute them many times.
            TaskGraph taskGraph = new TaskGraph("s0")
                    .transferToDevice(transferMode, a, b)
                    .task("t0", MatMul::matrixMultiplication, a, b, c, size)
                    .transferToHost(DataTransferMode.EVERY_EXECUTION, c);
            ImmutableTaskGraph immutableTaskGraph = taskGraph.snapshot();
            try (TornadoExecutionPlan plan = new TornadoExecutionPlan(immutableTaskGraph)) {
                for (int it = 0; it < iterations; it++) {
                    plan.execute();
                }
            }
        }
        long elapsed = System.nanoTime() - start;
        // The whole result, to compare a run with plain Java (--sequential): every element is exact in float
        // (inputs are multiples of 0.25 and 0.5, sums stay below 2^24), so both must print the same values.
        // matrix_digest weighs each element by its position, so it also catches results in the wrong place.
        double sum = 0, digest = 0;
        for (int i = 0; i < size * size; i++) {
            sum += c.get(i);
            digest += c.get(i) * (i % 1009 + 1);
        }
        System.out.printf("MatMul size=%d iterations=%d mode=%s time=%.3f ms checksum=%.3f matrix_sum=%.3f matrix_digest=%.3f%n",
                size, iterations, sequential ? "java" : "tornadovm", elapsed / 1e6, c.get(size * size / 2 + size / 3), sum, digest);
    }
}
