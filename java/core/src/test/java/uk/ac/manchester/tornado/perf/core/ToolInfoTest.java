// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A tool's facts live in several places; this keeps them in step (see CONTRIBUTING.md, "Add a profiler"). */
class ToolInfoTest {
    @Test
    void everyToolIsDescribedDetectedAndHasAnAdapter() {
        Adapters.init();
        Set<String> detected = new TreeSet<>(Tools.names().keySet());
        detected.remove("jmh");  // a data source without a card on the System page
        assertEquals(detected, new TreeSet<>(ToolInfo.ids()), "Tools (detection) and ToolInfo name the same tools");
        List<String> problems = new ArrayList<>();
        for (ToolInfo t : ToolInfo.ALL) {
            if (!Adapters.ALL.containsKey(t.id())) problems.add(t.id() + ": no adapter (Adapters, VendorAdapters)");
            if (!List.of("tornadovm", "jvm", "device").contains(t.layer())) problems.add(t.id() + ": layer " + t.layer());
            if ((t.kernelTimes() || t.crossCheck()) && !t.layer().equals("device")) problems.add(t.id() + ": kernel times from a non-device tool");
            if (t.crossCheck() && !t.kernelTimes()) problems.add(t.id() + ": cross-checked kernel times it does not record");
        }
        assertEquals(List.of(), problems);
    }

    @Test
    void theMatrixNamesOnlyKnownTools() {
        Set<String> known = new TreeSet<>(Tools.names().keySet());
        List<String> unknown = new ArrayList<>();
        for (var rule : Compat.rules()) {
            String tool = rule.path("tool").asText("*");
            if (!tool.equals("*") && !known.contains(tool)) unknown.add(tool);
        }
        assertEquals(List.of(), unknown);
        assertTrue(ToolInfo.kernelTimeTools().contains("nsight-systems"));
    }
}
