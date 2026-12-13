// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Single advisor rules on a made-up run (the recorded sessions in parity/advisor check them all together). A new
 * finding gets a test like these next to its recorded session.
 */
class AdvisorRulesTest {
    @TempDir
    Path tmp;

    /** A completed GPU run whose TornadoVM profiler measured these times (ns) over 10 executions. */
    Session gpuRun(double kernel, double copyIn, double copyOut, double dispatch) {
        ObjectNode s = Json.object();
        s.put("id", "r").put("kind", "run").put("status", Session.COMPLETED);
        s.putObject("target").put("backend", "ptx").put("device_type", "gpu").put("device_id", "ptx:0:0");
        s.putArray("tools").add("tornado-profiler");
        ObjectNode pulse = s.putObject("summaries").putObject("tornado-profiler");
        pulse.put("executions", 10);
        pulse.putObject("metrics").put("task_graph_time", kernel + copyIn + copyOut + dispatch).put("kernel_time", kernel)
                .put("copy_in_time", copyIn).put("copy_out_time", copyOut).put("dispatch_time", dispatch);
        pulse.putArray("kernels").addObject().put("name", "s0.t0").put("method", "App.compute").put("time_ns", kernel);
        return new Session(s);
    }

    List<String> run(Advisor.Rule rule, Session s, Map<String, Double> overrides) {
        List<Advisor.Finding> out = new ArrayList<>();
        rule.apply(new Advisor.Ctx(s, new SessionStore(tmp), List.of(), overrides), out);
        return out.stream().map(Advisor.Finding::id).toList();
    }

    @Test
    void transfersDominateAboveTheThreshold() {
        assertEquals(List.of("transfers-dominate"), run(Advisor::transfersDominate, gpuRun(4e6, 5e6, 1e6, 0), null));  // 60%
        assertEquals(List.of(), run(Advisor::transfersDominate, gpuRun(7e6, 2e6, 1e6, 0), null));                      // 30%
        assertEquals(List.of("transfers-dominate"), run(Advisor::transfersDominate, gpuRun(7e6, 2e6, 1e6, 0),
                Map.of("transfer_share", 0.25)));  // a lower threshold from the caller
    }

    @Test
    void kernelBoundWhenTheKernelTakesTheTime() {
        assertEquals(List.of("kernel-bound"), run(Advisor::kernelBound, gpuRun(9e6, 4e5, 4e5, 2e5), null));
        assertEquals(List.of(), run(Advisor::kernelBound, gpuRun(3e6, 4e6, 2e6, 1e6), null));
    }
}
