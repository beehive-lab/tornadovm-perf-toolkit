// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Names on disk. Ids become file and folder names, and some come from files others can send
 * (session zips, GPU servers): a letter or digit first (never '.', '..' or a hidden name), then
 * letters, digits, '.', '_' and '-'.
 */
public final class Names {
    public static final Pattern SAFE_ID = Pattern.compile("[\\p{L}\\p{N}_][\\p{L}\\p{N}_.-]{0,199}");

    private Names() {}

    /** 'My MatMul (GPU)' -> 'my-matmul-gpu'. */
    public static String slug(String text, String fallback, int limit) {
        String out = (text == null ? "" : text).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        if (limit > 0 && out.length() > limit) out = out.substring(0, limit).replaceAll("-+$", "");
        return out.isEmpty() ? fallback : out;
    }

    public static String checkId(String value, String what) {
        if (value == null || !SAFE_ID.matcher(value).matches()) {
            throw new IllegalArgumentException("invalid " + what + ": '" + value + "'");
        }
        return value;
    }
}
