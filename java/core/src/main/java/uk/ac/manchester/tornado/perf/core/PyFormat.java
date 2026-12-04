// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Python's number formats and repr(), so texts read the same as in the Python edition. */
public final class PyFormat {
    private PyFormat() {}

    /** f"{v:.0%}" */
    public static String pct0(double v) { return fixed(v * 100, 0) + "%"; }

    /** f"{v:.1%}" */
    public static String pct1(double v) { return fixed(v * 100, 1) + "%"; }

    /** f"{v:.Nf}" (round half to even on the exact binary value, as Python). */
    public static String fixed(double v, int digits) {
        if (Double.isNaN(v)) return "nan";
        if (Double.isInfinite(v)) return v > 0 ? "inf" : "-inf";
        return new BigDecimal(v).setScale(digits, RoundingMode.HALF_EVEN).toPlainString();
    }

    /** f"{v:,.Nf}" */
    public static String grouped(double v, int digits) {
        String plain = fixed(Math.abs(v), digits);
        String[] parts = plain.split("\\.");
        StringBuilder sb = new StringBuilder();
        String intPart = parts[0];
        for (int i = 0; i < intPart.length(); i++) {
            if (i > 0 && (intPart.length() - i) % 3 == 0) sb.append(',');
            sb.append(intPart.charAt(i));
        }
        return (v < 0 && !plain.matches("[0.]+") ? "-" : "") + sb + (parts.length > 1 ? "." + parts[1] : "");
    }

    /** f"{v:.3g}" (also for other precisions): fixed or scientific, trailing zeros removed. */
    public static String g(double v, int precision) {
        if (Double.isNaN(v)) return "nan";
        if (Double.isInfinite(v)) return v > 0 ? "inf" : "-inf";
        if (v == 0) return (1 / v < 0) ? "-0" : "0";
        BigDecimal r = new BigDecimal(v).round(new MathContext(precision, RoundingMode.HALF_EVEN));
        int exp = r.precision() - r.scale() - 1;
        if (exp < -4 || exp >= precision) {
            BigDecimal mant = r.movePointLeft(exp);
            String m = strip(mant.toPlainString());
            return m + "e" + (exp < 0 ? "-" : "+") + String.format(Locale.ROOT, "%02d", Math.abs(exp));
        }
        return strip(r.toPlainString());
    }

    private static String strip(String s) {
        if (!s.contains(".")) return s;
        s = s.replaceAll("0+$", "");
        return s.endsWith(".") ? s.substring(0, s.length() - 1) : s;
    }

    /** ms as in _ms(): f"{ns / 1e6:,.2f} ms" */
    public static String ms(double ns) { return grouped(ns / 1e6, 2) + " ms"; }

    /** repr() of strings, numbers, booleans, None, lists and dicts. */
    public static String repr(Object v) {
        if (v == null) return "None";
        if (v instanceof String s) {
            String q = s.contains("'") && !s.contains("\"") ? "\"" : "'";
            String body = s.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t").replace("\r", "\\r");
            if (q.equals("'")) body = body.replace("'", "\\'");
            return q + body + q;
        }
        if (v instanceof Boolean b) return b ? "True" : "False";
        if (v instanceof Double d) return floatRepr(d);
        if (v instanceof Float f) return floatRepr(f.doubleValue());
        if (v instanceof Number n) return n.toString();
        if (v instanceof List<?> l) {
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < l.size(); i++) sb.append(i > 0 ? ", " : "").append(repr(l.get(i)));
            return sb.append(']').toString();
        }
        if (v instanceof Map<?, ?> m) {
            StringBuilder sb = new StringBuilder("{");
            int i = 0;
            for (Map.Entry<?, ?> e : m.entrySet()) sb.append(i++ > 0 ? ", " : "").append(repr(e.getKey())).append(": ").append(repr(e.getValue()));
            return sb.append('}').toString();
        }
        return v.toString();
    }

    /** repr(float): the shortest round-trip form, as Python prints it. */
    static String floatRepr(double d) {
        if (Double.isNaN(d)) return "nan";
        if (Double.isInfinite(d)) return d > 0 ? "inf" : "-inf";
        String s = Double.toString(d);  // shortest round-trip digits (JDK 19+)
        if (!s.contains("E")) return s;
        BigDecimal b = new BigDecimal(s);
        int exp = b.precision() - b.scale() - 1;
        if (exp >= -4 && exp < 16) return strip(b.toPlainString()) + (b.scale() <= 0 ? ".0" : "");
        String mant = strip(b.movePointLeft(exp).toPlainString());
        return mant + "e" + (exp < 0 ? "-" : "+") + String.format(Locale.ROOT, "%02d", Math.abs(exp));
    }
}
