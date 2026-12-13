// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import uk.ac.manchester.tornado.perf.core.Advisor;
import uk.ac.manchester.tornado.perf.core.Baselines;
import uk.ac.manchester.tornado.perf.core.Comparison;
import uk.ac.manchester.tornado.perf.core.Json;
import uk.ac.manchester.tornado.perf.core.PyFormat;
import uk.ac.manchester.tornado.perf.core.Session;
import uk.ac.manchester.tornado.perf.core.SessionStore;
import uk.ac.manchester.tornado.perf.core.Sweeps;
import uk.ac.manchester.tornado.perf.pulse.Charts;

/** Self-contained HTML report of a session (Plotly.js inlined; opens offline, e.g. as a CI artifact). */
public final class Report {
    static final String[] PALETTE = {"#7A5CC0", "#1F9E8F", "#B87A0A", "#D0506A", "#3B7DD8", "#5E9C2E"};
    static final String CSS = """
            body{font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;margin:0;background:#F4F3F5;color:#17151A}
            header{background:#514066;color:#fff;padding:20px 32px}header h1{margin:0;font-size:22px}
            header p{margin:4px 0 0;color:#D9CEDE}main{padding:20px 32px;max-width:1200px}
            section{background:#fff;border:1px solid #D9CEDE;border-radius:10px;padding:16px 20px;margin:0 0 16px}
            h2{font-size:17px;margin:0 0 10px;color:#514066}table{border-collapse:collapse;width:100%;font-size:13px}
            th,td{text-align:left;padding:5px 8px;border-bottom:1px solid #E6E5E7}th{color:#5E5866}
            .f{border-left:4px solid #8A7CA8;padding:6px 12px;margin:8px 0;background:#FAF8FB}.f.high{border-color:#B3261E}
            .f.medium{border-color:#8A5A00}pre{background:#F1ECF3;padding:8px;border-radius:6px;overflow:auto}
            .ok{color:#1E7A45;font-weight:600}.bad{color:#B3261E;font-weight:600}.muted{color:#5E5866}
            """;

    private Report() {}

    /** html.escape(str(v)) */
    static String e(Object v) {
        String s = String.valueOf(v);
        StringBuilder b = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            switch (c) {
                case '&' -> b.append("&amp;");
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '"' -> b.append("&quot;");
                case '\'' -> b.append("&#x27;");
                default -> b.append(c);
            }
        }
        return b.toString();
    }

    private static String cell(JsonNode v) {
        return v == null || v.isNull() || v.isMissingNode() ? "–" : v.isTextual() ? v.asText() : v.toString();
    }

    static String table(List<ObjectNode> rows, String[][] cols) {
        StringBuilder head = new StringBuilder(), body = new StringBuilder();
        for (String[] c : cols) head.append("<th>").append(e(c[1])).append("</th>");
        for (ObjectNode r : rows) {
            body.append("<tr>");
            for (String[] c : cols) body.append("<td>").append(e(cell(r.get(c[0])))).append("</td>");
            body.append("</tr>");
        }
        return "<table><thead><tr>" + head + "</tr></thead><tbody>" + body + "</tbody></table>";
    }

    static String ms(JsonNode ns) {
        return ns == null || !ns.isNumber() || ns.asDouble() == 0 ? "–" : PyFormat.grouped(ns.asDouble() / 1e6, 3) + " ms";
    }

    private static String signedPct1(double v) {
        return (v >= 0 ? "+" : "") + PyFormat.pct1(v);
    }

    static String findings(ObjectNode advice) {
        StringBuilder out = new StringBuilder();
        JsonNode runs = advice.path("runs");
        for (JsonNode run : runs) {
            List<JsonNode> items = new ArrayList<>();
            for (JsonNode f : run.path("findings")) if (!"info".equals(f.path("severity").asText())) items.add(f);
            if (items.isEmpty()) continue;
            if (runs.size() > 1) out.append("<h3>").append(e(run.path("target").asText())).append("</h3>");
            for (JsonNode f : items) {
                JsonNode share = f.get("impact_share");
                String impact = share != null && share.isNumber() && share.asDouble() != 0 ? " — " + PyFormat.pct0(share.asDouble()) + " of time" : "";
                out.append("<div class='f ").append(f.path("severity").asText()).append("'><strong>").append(e(f.path("title").asText()))
                        .append("</strong><span class='muted'> [").append(e(f.path("severity").asText())).append(e(impact)).append("]</span><p>")
                        .append(e(f.path("explanation").asText())).append("</p><p><strong>Fix:</strong> ").append(e(f.path("fix").asText())).append("</p>");
                String snippet = f.path("snippet").asText("");
                if (!snippet.isEmpty() && !f.path("snippet").isNull()) out.append("<pre>").append(e(snippet)).append("</pre>");
                out.append("</div>");
            }
        }
        return out.isEmpty() ? "<p class='ok'>No bottleneck found by the advisor rules.</p>" : out.toString();
    }

    static String diffHtml(ObjectNode d) {
        List<ObjectNode> rows = new ArrayList<>();
        for (JsonNode r : d.path("rows")) {
            String unit = r.path("unit").asText();
            Function<JsonNode, String> fmt = "ns".equals(unit) ? Report::ms
                    : v -> v == null || !v.isNumber() ? "–" : PyFormat.grouped(v.asDouble(), 3) + " " + unit;
            ObjectNode o = Json.object();
            o.put("metric", r.path("metric").asText()).put("before", fmt.apply(r.get("before"))).put("after", fmt.apply(r.get("after")))
                    .put("change", r.path("change").isNumber() ? signedPct1(r.get("change").asDouble()) : "–")
                    .put("verdict", r.path("verdict").isTextual() ? r.get("verdict").asText() : "");
            rows.add(o);
        }
        return "<p><strong>" + e(d.path("summary").asText()) + "</strong></p>"
                + table(rows, new String[][]{{"metric", "Metric"}, {"before", "Before"}, {"after", "After"}, {"change", "Change"}, {"verdict", ""}});
    }

    private static ObjectNode row(Object... kv) {
        ObjectNode o = Json.object();
        for (int i = 0; i < kv.length; i += 2) o.put((String) kv[i], String.valueOf(kv[i + 1]));
        return o;
    }

    public static String renderSession(SessionStore store, String sessionId, Session baseline) throws IOException {
        Session s = store.get(sessionId);
        List<ObjectNode> figs = new ArrayList<>();
        List<String> sections = new ArrayList<>();
        JsonNode pulse = s.summaries().path("tornado-profiler").path("metrics");
        JsonNode env = s.json().path("environment");
        List<String[]> meta = new ArrayList<>(List.of(
                new String[]{"Kind", s.kind()}, new String[]{"Status", s.status()}, new String[]{"Target", s.target().path("label").asText("–")},
                new String[]{"Tools", s.tools().isEmpty() ? "–" : String.join(", ", s.tools())},
                new String[]{"TornadoVM", env.path("tornado_version").asText("–")}, new String[]{"JDK", env.path("jdk").asText("–")},
                new String[]{"Created", s.created()}));
        Double wall = s.wallTime();
        if (wall != null && wall != 0) {
            Double cv = s.wallTimeCv();
            String cvText = cv != null ? " (±" + PyFormat.pct0(cv) + " over " + s.wallTimes().size() + " runs)" : "";
            meta.add(new String[]{"Wall time (median)", PyFormat.fixed(wall, 3) + " s" + cvText});
        }
        if (!env.path("remote_host").asText("").isEmpty()) meta.add(new String[]{"Captured on", env.get("remote_host").asText()});
        StringBuilder overview = new StringBuilder("<section><h2>Overview</h2><table>");
        for (String[] m : meta) overview.append("<tr><th>").append(e(m[0])).append("</th><td>").append(e(m[1])).append("</td></tr>");
        sections.add(overview + "</table></section>");

        String kind = baseline != null ? "baseline" : "";
        Session before = baseline;
        boolean runLike = s.kind().equals("run") || s.kind().equals("trace");
        if (before == null && runLike) {
            Object[] ref = Baselines.referenceFor(store, s);
            before = (Session) ref[0];
            kind = (String) ref[1];
        }
        if (before != null && runLike) {
            String title = kind.equals("baseline") ? "Against the baseline" : "Since the previous run";
            sections.add("<section><h2>" + title + "</h2>" + diffHtml(Comparison.diff(before, s)) + "</section>");
        }

        sections.add("<section><h2>Findings</h2>" + findings(Advisor.adviseSession(store, sessionId, null)) + "</section>");

        if (pulse.isObject() && !pulse.isEmpty()) {
            String[][] parts = {{"Kernel", "kernel_time"}, {"Copy-In", "copy_in_time"}, {"Copy-Out", "copy_out_time"},
                {"Dispatch", "dispatch_time"}, {"Compilation", "compile_time"}};
            ObjectNode fig = Json.object();
            ObjectNode bar = fig.putArray("data").addObject().put("type", "bar");
            ArrayNode x = bar.putArray("x"), y = bar.putArray("y"), colors = bar.putObject("marker").putArray("color");
            for (int i = 0; i < parts.length; i++) {
                x.add(parts[i][0]);
                y.add(pulse.path(parts[i][1]).asDouble(0) / 1e6);
                colors.add(PALETTE[i]);
            }
            ObjectNode layout = fig.putObject("layout");
            layout.putObject("title").put("text", "TornadoVM time by component (ms)");
            layout.put("height", 360);
            figs.add(fig);
            List<ObjectNode> kernels = new ArrayList<>();
            for (JsonNode k : s.summaries().path("tornado-profiler").path("kernels")) {
                kernels.add(row("task", k.path("name").asText(), "method", k.path("method").asText(""), "time", ms(k.get("time_ns"))));
            }
            sections.add("<section><h2>TornadoVM tasks</h2>"
                    + table(kernels, new String[][]{{"task", "Task"}, {"method", "Java method"}, {"time", "Kernel time"}}) + "</section>");
        }

        if (s.kind().equals("comparison")) {
            List<Session> children = new ArrayList<>();
            for (String c : s.children()) children.add(store.get(c));
            ObjectNode cmp = Comparison.compare(children);
            List<ObjectNode> rows = new ArrayList<>();
            for (JsonNode r : cmp.path("rows")) {
                double transfers = r.path("copy_in_time_ns").asDouble(0) + r.path("copy_out_time_ns").asDouble(0);
                JsonNode wt = r.get("wall_time_s"), sp = r.get("speedup");
                rows.add(row("label", r.path("label").asText(), "status", r.path("status").asText(),
                        "wall", wt != null && wt.isNumber() && wt.asDouble() != 0 ? PyFormat.fixed(wt.asDouble(), 3) + " s" : "–",
                        "speedup", sp != null && sp.isNumber() && sp.asDouble() != 0 ? PyFormat.fixed(sp.asDouble(), 2) + "x" : "–",
                        "kernel", ms(r.get("kernel_time_ns")), "transfers", ms(com.fasterxml.jackson.databind.node.DoubleNode.valueOf(transfers))));
            }
            StringBuilder hints = new StringBuilder();
            for (JsonNode h : cmp.path("hints")) hints.append("<p>").append(e(h.path("text").asText())).append("</p>");
            sections.add("<section><h2>Devices</h2>" + table(rows, new String[][]{{"label", "Target"}, {"status", "Status"}, {"wall", "Wall time"},
                {"speedup", "Speedup vs Java"}, {"kernel", "Kernel"}, {"transfers", "Transfers"}}) + hints + "</section>");
        }
        if (s.kind().equals("sweep")) {
            List<Session> children = new ArrayList<>();
            for (String c : s.children()) children.add(store.get(c));
            ObjectNode sw = Sweeps.result(s, children);
            String param = sw.path("spec").path("parameter").asText();
            ObjectNode fig = Json.object();
            ArrayNode data = fig.putArray("data");
            int i = 0;
            for (JsonNode t : sw.path("targets")) {
                ObjectNode tr = data.addObject().put("type", "scatter").put("name", t.path("label").asText()).put("mode", "lines+markers");
                tr.set("x", sw.get("values"));
                ArrayNode y = tr.putArray("y");
                for (JsonNode r : sw.path("rows")) y.add(r.path("times").path(t.path("key").asText()));
                tr.putObject("line").put("color", PALETTE[i++ % PALETTE.length]).put("width", 2);
            }
            ObjectNode layout = fig.putObject("layout");
            layout.putObject("title").put("text", "Wall time by " + param + " (s)");
            layout.put("height", 400);
            layout.putObject("xaxis").put("type", "category");
            figs.add(fig);
            StringBuilder summary = new StringBuilder();
            for (JsonNode line : sw.path("summary")) summary.append("<p><strong>").append(e(line.asText())).append("</strong></p>");
            sections.add("<section><h2>Sweep: " + e(param) + "</h2>" + summary + "</section>");
        }

        // Charts go in one section at the end so Plotly.js is inlined only once.
        StringBuilder plots = new StringBuilder();
        for (int i = 0; i < figs.size(); i++) {
            if (i == 0) plots.append("<script>").append(plotlyJs()).append("</script>");
            ObjectNode fig = Charts.themed(figs.get(i), "light");
            String json = fig.toString().replace("</", "<\\/");
            plots.append("<div id=\"plot").append(i).append("\" style=\"height:").append(fig.path("layout").path("height").asInt(400))
                    .append("px;width:100%\"></div><script>(function(f){Plotly.newPlot(\"plot").append(i)
                    .append("\",f.data,f.layout,{responsive:true});})(").append(json).append(");</script>");
        }
        String stamp = ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) + " UTC";
        return "<!doctype html><html lang='en'><head><meta charset='utf-8'><meta name='viewport' "
                + "content='width=device-width,initial-scale=1'>"
                + "<title>" + e(s.name()) + "</title><style>" + CSS + "</style></head><body>"
                + "<header><h1>" + e(s.name()) + "</h1><p>TornadoVM Performance Toolkit report · " + stamp + "</p></header><main>"
                + String.join("", sections) + (figs.isEmpty() ? "" : "<section><h2>Charts</h2>" + plots + "</section>")
                + "</main></body></html>";
    }

    /** Plotly.js in its WebJar (MIT): the charts of the HTML report and of the desktop app. */
    public static final String PLOTLY = "/META-INF/resources/webjars/plotly.js-dist-min/" + uk.ac.manchester.tornado.perf.core.Version.PLOTLY
            + "/plotly.min.js";

    private static volatile String plotly;

    static String plotlyJs() {
        if (plotly == null) {
            try (InputStream in = Report.class.getResourceAsStream(PLOTLY)) {
                if (in == null) throw new IllegalStateException("plotly.min.js is missing from the app");
                plotly = new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("</script", "<\\/script");
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        }
        return plotly;
    }
}
