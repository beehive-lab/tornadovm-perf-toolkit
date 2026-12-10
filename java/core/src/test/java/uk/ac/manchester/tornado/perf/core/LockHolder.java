// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import java.nio.file.Path;

/** Another process for the lock tests: {@code hold ROOT SESSION} takes the lock and keeps it until killed; {@code busy ROOT}
 *  prints who holds it. */
public final class LockHolder {
    private LockHolder() {}

    public static void main(String[] args) throws Exception {
        MeasureLock lock = new MeasureLock(Path.of(args[1]));
        if (args[0].equals("busy")) {
            System.out.println(lock.busy());
            return;
        }
        lock.acquire(args[2], true, null, () -> false);
        System.out.println("locked");
        System.out.flush();
        Thread.sleep(60_000);
    }
}
