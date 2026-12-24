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
import static org.junit.jupiter.api.Assertions.assertNull;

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

    /** TornadoVM 8.3 prints the reason (and the source line) below "Bailout is disabled.": the finding must carry it. */
    @Test
    void aBailoutKeepsItsReason() {
        String[] log = ("Exception in thread \"main\" TornadoBailoutRuntimeException: Bailout is disabled. \n"
                + "Reason: Unable to compile task s0.t0: TC-E1003 field App.LIMIT is not supported in kernels yet\n"
                + "    at App.java:153 (bci 17)\n"
                + "    in compute(Lsome/Type;)V at bci 17\n"
                + "    hint: this call or field is not compiled by TC yet\n"
                + "\tat tornado.runtime/TornadoTaskGraph.scheduleInner(TornadoTaskGraph.java:1281)\n").split("\n", -1);
        assertEquals("Exception in thread \"main\" TornadoBailoutRuntimeException: Bailout is disabled. Reason: Unable to compile task "
                + "s0.t0: TC-E1003 field App.LIMIT is not supported in kernels yet; at App.java:153 (bci 17); hint: this call or field is "
                + "not compiled by TC yet", Advisor.withReason(log, 0));
        assertEquals("Running the sequential implementation.",
                Advisor.withReason(new String[]{"Running the sequential implementation.", "RESULT ok"}, 0));
    }

    /** After a failed run there is nothing to compare with: more launches of the fixed program would not change that. */
    @Test
    void noMoreLaunchesAgainstAFailedRun() {
        assertNull(AgentResults.moreLaunches(Json.parse("{\"before\": \"a\", \"after\": \"b\", \"test\": {\"n\": [0, 3]}}")));
        assertEquals("rerun", AgentResults.moreLaunches(Json.parse("{\"before\": \"a\", \"after\": \"b\", \"test\": {\"n\": [1, 1]}}"))
                .get("tool").asText());
    }

    /** A run without TornadoVM's profiler (goal java) has no kernel time; it did not get "100% better". */
    @Test
    void aMissingToolIsNotAnImprovement() {
        Session profiled = gpuRun(9e6, 4e5, 4e5, 2e5);
        Session javaOnly = gpuRun(9e6, 4e5, 4e5, 2e5);
        ((ObjectNode) javaOnly.json().get("summaries")).remove("tornado-profiler");
        for (com.fasterxml.jackson.databind.JsonNode row : Comparison.diff(profiled, javaOnly).get("rows")) {
            assertEquals("null", row.get("after").toString(), row.toString());
            assertEquals("null", row.get("change").toString(), row.toString());
            assertEquals("null", row.get("verdict").toString(), row.toString());
        }
        assertEquals("better", Comparison.diff(profiled, gpuRun(5e6, 4e5, 4e5, 2e5)).at("/rows/1/verdict").asText());
        assertEquals("Kernel time", Comparison.diff(profiled, gpuRun(5e6, 4e5, 4e5, 2e5)).at("/rows/1/metric").asText());
    }

    /** Reading a TornadoVM array inside a hot loop: the loop is the application's code to accelerate, not the array type. */
    @Test
    void javaProfilesNameTheLoopNotTheArrayType() {
        String frames = "{\"method\": {\"type\": {\"name\": \"%s\"}, \"name\": \"%s\"}}";
        ObjectNode s = Adapters.Jfr.summarize(Json.parse("{\"recording\": {\"events\": [{\"type\": \"jdk.ExecutionSample\", \"values\": "
                + "{\"stackTrace\": {\"frames\": [" + frames.formatted("uk/ac/manchester/tornado/api/types/arrays/TornadoMemorySegment", "getFloatAtIndex")
                + "," + frames.formatted("uk/ac/manchester/tornado/api/types/collections/VectorFloat2", "get") + ","
                + frames.formatted("demo/KMeans", "calculateCentroid") + "]}}}]}}"));
        assertEquals("demo.KMeans.calculateCentroid", s.at("/app_methods/0/method").asText(), s.toString());
        assertEquals("uk.ac.manchester.tornado.api.types.arrays.TornadoMemorySegment.getFloatAtIndex", s.at("/hot_methods/0/method").asText());
    }
}
