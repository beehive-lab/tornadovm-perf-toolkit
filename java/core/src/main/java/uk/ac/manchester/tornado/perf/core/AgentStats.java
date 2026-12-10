// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Is a before/after change real or noise? Welch's t-test on the logarithms of the measured wall times (a port of
 * agent/stats.py): it compares the ratio after/before, does not assume equal variances, and works with the few
 * repetitions a profile has.
 */
public final class AgentStats {
    private AgentStats() {}

    static double betacf(double a, double b, double x) {
        double tiny = 1e-300, qab = a + b, qap = a + 1, qam = a - 1, c = 1, d = 1 - qab * x / qap;
        d = 1 / (Math.abs(d) > tiny ? d : tiny);
        double h = d;
        for (int m = 1; m < 300; m++) {
            int m2 = 2 * m;
            double aa = m * (b - m) * x / ((qam + m2) * (a + m2));
            d = 1 + aa * d;
            d = 1 / (Math.abs(d) > tiny ? d : tiny);
            c = 1 + aa / c;
            c = Math.abs(c) > tiny ? c : tiny;
            h *= d * c;
            aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2));
            d = 1 + aa * d;
            d = 1 / (Math.abs(d) > tiny ? d : tiny);
            c = 1 + aa / c;
            c = Math.abs(c) > tiny ? c : tiny;
            double delta = d * c;
            h *= delta;
            if (Math.abs(delta - 1) < 1e-12) break;
        }
        return h;
    }

    static double lgamma(double x) {  // Lanczos approximation
        double[] g = {676.5203681218851, -1259.1392167224028, 771.32342877765313, -176.61502916214059, 12.507343278686905,
                -0.13857109526572012, 9.9843695780195716e-6, 1.5056327351493116e-7};
        if (x < 0.5) return Math.log(Math.PI / Math.abs(Math.sin(Math.PI * x))) - lgamma(1 - x);
        x -= 1;
        double a = 0.99999999999980993, t = x + 7.5;
        for (int i = 0; i < g.length; i++) a += g[i] / (x + i + 1);
        return 0.5 * Math.log(2 * Math.PI) + (x + 0.5) * Math.log(t) - t + Math.log(a);
    }

    /** Regularized incomplete beta function I_x(a, b). */
    public static double betainc(double a, double b, double x) {
        if (x <= 0) return 0;
        if (x >= 1) return 1;
        double front = Math.exp(lgamma(a + b) - lgamma(a) - lgamma(b) + a * Math.log(x) + b * Math.log1p(-x));
        if (x < (a + 1) / (a + b + 2)) return front * betacf(a, b, x) / a;
        return 1 - front * betacf(b, a, 1 - x) / b;
    }

    /** Cumulative distribution of Student's t. */
    public static double tCdf(double t, double df) {
        double tail = 0.5 * betainc(df / 2, 0.5, df / (df + t * t));
        return t >= 0 ? 1 - tail : tail;
    }

    static double tQuantile(double p, double df) {
        double lo = -1e3, hi = 1e3;
        for (int i = 0; i < 200; i++) {
            double mid = (lo + hi) / 2;
            if (tCdf(mid, df) < p) lo = mid; else hi = mid;
        }
        return (lo + hi) / 2;
    }

    /** Welch's t-test of mean(after) - mean(before): {t, df, p, difference, lo, hi}; null with fewer than 2 values on a side. */
    public static double[] welch(List<Double> a, List<Double> b) {
        if (a.size() < 2 || b.size() < 2) return null;
        double ma = a.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double mb = b.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double va = a.stream().mapToDouble(x -> (x - ma) * (x - ma)).sum() / (a.size() - 1);
        double vb = b.stream().mapToDouble(x -> (x - mb) * (x - mb)).sum() / (b.size() - 1);
        double sa = va / a.size(), sb = vb / b.size(), se2 = sa + sb, diff = mb - ma;
        if (se2 == 0) {
            return new double[]{diff != 0 ? Double.POSITIVE_INFINITY : 0, a.size() + b.size() - 2, diff != 0 ? 0 : 1, diff, diff, diff};
        }
        double se = Math.sqrt(se2);
        double df = se2 * se2 / (sa * sa / (a.size() - 1) + sb * sb / (b.size() - 1));
        double t = diff / se;
        double p = Math.max(0, Math.min(1, 2 * (1 - tCdf(Math.abs(t), df))));
        double q = tQuantile(0.975, df);
        return new double[]{t, df, p, diff, diff - q * se, diff + q * se};
    }

    static double round(double v, int digits) {
        double f = Math.pow(10, digits);
        return Math.round(v * f) / f;
    }

    /**
     * Wall times before and after: the ratio after/before with its 95% interval, the p-value, and whether the change is
     * real (p < alpha) and large enough to matter (at least {@code minChange}).
     */
    public static ObjectNode compareTimes(List<Double> before, List<Double> after, double minChange, double alpha) {
        List<Double> b = new ArrayList<>(), a = new ArrayList<>();
        for (Double x : before) if (x != null && x > 0) b.add(x);
        for (Double x : after) if (x != null && x > 0) a.add(x);
        ObjectNode out = Json.object();
        out.putArray("n").add(b.size()).add(a.size());
        double[] test = welch(b.stream().map(Math::log).toList(), a.stream().map(Math::log).toList());
        if (test == null) {
            out.put("method", "none").putNull("significant");
            out.put("note", "Needs 2 or more measured launches on each side (repeat >= 3 recommended).");
            return out;
        }
        double ratio = Math.exp(test[3]);
        out.put("method", "welch-t on log wall times").put("ratio", round(ratio, 4));
        out.putArray("ci95").add(round(Math.exp(test[4]), 4)).add(round(Math.exp(test[5]), 4));
        out.put("p_value", round(test[2], 4)).put("significant", test[2] < alpha && Math.abs(ratio - 1) >= minChange);
        if (Math.min(b.size(), a.size()) < 3) out.put("note", "Few launches: use repeat >= 3 for a reliable answer.");
        return out;
    }
}
