// SPDX-License-Identifier: Apache-2.0
// Test program for attach: keeps the CPU busy and allocates, until killed.
public class Busy {
    public static void main(String[] args) throws Exception {
        long end = System.currentTimeMillis() + Long.parseLong(args.length > 0 ? args[0] : "60000");
        double sink = 0;
        System.out.println("busy started");
        System.out.flush();
        while (System.currentTimeMillis() < end) {
            double[] tmp = new double[10_000];
            for (int i = 0; i < tmp.length; i++) {
                tmp[i] = Math.sqrt(i * 1.5) + sink;
            }
            sink = tmp[tmp.length / 2] * 1e-9;
        }
        System.out.println(sink);
    }
}
