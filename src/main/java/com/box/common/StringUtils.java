/*
 * The MIT License
 *
 * Copyright 2025 Karate Labs Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */
package com.box.common;

import com.box.js.JsFunction;
import com.box.js.JsValue;
import com.box.js.JsonParser;
import com.box.js.ObjectLike;
import com.box.js.Terms;

import java.util.*;
import java.util.regex.Pattern;

public final class StringUtils {

    private StringUtils() {
    }

    public static boolean looksLikeJson(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        if (s.charAt(0) == ' ') {
            s = s.trim();
            if (s.isEmpty()) {
                return false;
            }
        }
        return s.charAt(0) == '{' || s.charAt(0) == '[';
    }

    public static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    public static String formatJson(Object o, boolean pretty, boolean lenient, boolean sort) {
        return formatJson(o, pretty, lenient, sort, "  ");
    }

    public static String formatJson(Object o, boolean pretty, boolean lenient, boolean sort, String indent) {
        if (o instanceof String ostring) {
            if (StringUtils.looksLikeJson(ostring)) {
                // strict RFC 8259 — replaces json-smart parseKeepingOrder/parse.
                // The `sort` flag controls Map ordering during formatting below;
                // parse always yields a LinkedHashMap (insertion order).
                o = JsonParser.parse(ostring);
            } else {
                return ostring;
            }
        }
        if (o instanceof List || o instanceof Map || (o != null && o.getClass().isArray())) {
            StringBuilder sb = new StringBuilder();
            // Use IdentityHashMap for circular reference detection (identity, not equals)
            Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            formatRecurse(o, pretty, lenient, sort, indent, sb, 0, visited);
            return sb.toString();
        } else if (o instanceof Number n) {
            return Terms.numberToString(n);
        } else {
            return o + "";
        }
    }

    @SuppressWarnings("unchecked")
    private static void formatRecurse(Object o, boolean pretty, boolean lenient, boolean sort,
                                       String indent, StringBuilder sb, int depth, Set<Object> visited) {
        if (o == null) {
            sb.append("null");
        } else if (o instanceof JsFunction) {
            // JS functions cannot be serialized to JSON
            sb.append("null");
        } else if (o instanceof JsValue jv) {
            // Handles JsUndefined (returns null), JsDate, JsNumber, JsString, JsBoolean, JsUint8Array
            // Unwrap JS wrapper types (JsDate, JsNumber, JsString, JsBoolean) - check BEFORE Map/List
            // because these types extend JsObject which implements Map
            formatRecurse(jv.getJavaValue(), pretty, lenient, sort, indent, sb, depth, visited);
        } else if (o.getClass().isArray()) {
            // An array is a JSON array, not its JVM identity string. Without this every array
            // nested in a payload (a byte[] read from a file, a Uint8Array unwrapped just above,
            // a String[] from Java interop) would render as "[B@1a2b3c".
            // Format each element as a JSON value: numbers for numeric primitives,
            // strings for char[].
            if (visited.contains(o)) {
                sb.append("\"[Circular]\"");
                return;
            }
            visited.add(o);
            try {
                int length = java.lang.reflect.Array.getLength(o);
                sb.append('[');
                if (pretty) {
                    sb.append('\n');
                }
                for (int i = 0; i < length; i++) {
                    if (pretty) {
                        pad(sb, depth + 1, indent);
                    }
                    formatRecurse(java.lang.reflect.Array.get(o, i), pretty, lenient, sort, indent, sb, depth + 1, visited);
                    if (i < length - 1) {
                        sb.append(',');
                    }
                    if (pretty) {
                        sb.append('\n');
                    }
                }
                if (pretty) {
                    pad(sb, depth, indent);
                }
                sb.append(']');
            } finally {
                visited.remove(o);
            }
        } else if (o instanceof List<?> list) {
            // Check for circular reference
            if (visited.contains(o)) {
                sb.append("\"[Circular]\"");
                return;
            }
            visited.add(o);
            try {
                sb.append('[');
                if (pretty) {
                    sb.append('\n');
                }
                Iterator<?> iterator = list.iterator();
                while (iterator.hasNext()) {
                    Object child = iterator.next();
                    if (pretty) {
                        pad(sb, depth + 1, indent);
                    }
                    formatRecurse(child, pretty, lenient, sort, indent, sb, depth + 1, visited);
                    if (iterator.hasNext()) {
                        sb.append(',');
                    }
                    if (pretty) {
                        sb.append('\n');
                    }
                }
                if (pretty) {
                    pad(sb, depth, indent);
                }
                sb.append(']');
            } finally {
                visited.remove(o);
            }
        } else if (o instanceof ObjectLike ol) {
            // Check for circular reference
            if (visited.contains(o)) {
                sb.append("\"[Circular]\"");
                return;
            }
            visited.add(o);
            try {
                // Use toMap() to get raw entries (without auto-unwrap) for ObjectLike types
                // This preserves Terms.UNDEFINED so we can filter it out
                Map<Object, Object> map = (Map<Object, Object>) (Map<?, ?>) ol.toMap();
                if (sort) {
                    map = new TreeMap<>(map);
                }
                // Filter out undefined values and functions (JSON has no undefined/functions)
                List<Map.Entry<Object, Object>> entries = new ArrayList<>();
                for (Map.Entry<Object, Object> entry : map.entrySet()) {
                    Object value = entry.getValue();
                    if (!(value == Terms.UNDEFINED) && !(value instanceof JsFunction)) {
                        entries.add(entry);
                    }
                }
                formatMap(entries, pretty, lenient, sort, indent, sb, depth, visited);
            } finally {
                visited.remove(o);
            }
        } else if (o instanceof Map) {
            // Check for circular reference
            if (visited.contains(o)) {
                sb.append("\"[Circular]\"");
                return;
            }
            visited.add(o);
            try {
                // found a rare case where key was a boolean (not string)
                Map<Object, Object> map = (Map<Object, Object>) o;
                if (sort) {
                    map = new TreeMap<>(map);
                }
                // Filter out undefined values and functions (JSON has no undefined/functions)
                List<Map.Entry<Object, Object>> entries = new ArrayList<>();
                for (Map.Entry<Object, Object> entry : map.entrySet()) {
                    Object value = entry.getValue();
                    if (!(value == Terms.UNDEFINED) && !(value instanceof JsFunction)) {
                        entries.add(entry);
                    }
                }
                formatMap(entries, pretty, lenient, sort, indent, sb, depth, visited);
            } finally {
                visited.remove(o);
            }
        } else if (o instanceof java.util.Date date) {
            // Format Date as ISO 8601 string with milliseconds (matches JavaScript's Date.toISOString())
            java.time.Instant instant = date.toInstant();
            java.time.format.DateTimeFormatter formatter = java.time.format.DateTimeFormatter
                    .ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
                    .withZone(java.time.ZoneOffset.UTC);
            String isoDate = formatter.format(instant);
            sb.append('"').append(isoDate).append('"');
        } else if (o instanceof Number n) {
            sb.append(Terms.numberToString(n));
        } else if (o instanceof Boolean) {
            sb.append(o);
        } else {
            String value = o.toString();
            if (lenient) {
                sb.append('\'').append(escapeJsonValue(value)).append('\'');
            } else {
                sb.append('"').append(escapeJsonValue(value)).append('"');
            }
        }
    }

    private static void formatMap(List<Map.Entry<Object, Object>> entries, boolean pretty, boolean lenient,
                                   boolean sort, String indent, StringBuilder sb, int depth, Set<Object> visited) {
        sb.append('{');
        if (pretty) {
            sb.append('\n');
        }
        Iterator<Map.Entry<Object, Object>> iterator = entries.iterator();
        while (iterator.hasNext()) {
            Map.Entry<Object, Object> entry = iterator.next();
            Object key = entry.getKey();
            if (pretty) {
                pad(sb, depth + 1, indent);
            }
            if (lenient) {
                String escaped = escapeJsonValue(key == null ? null : key.toString());
                if (escaped != null && isValidJsonKey(escaped)) {
                    sb.append(key);
                } else {
                    sb.append('\'').append(escaped).append('\'');
                }
            } else {
                sb.append('"').append(escapeJsonValue(key == null ? null : key.toString())).append('"');
            }
            sb.append(':');
            if (pretty) {
                sb.append(' ');
            }
            formatRecurse(entry.getValue(), pretty, lenient, sort, indent, sb, depth + 1, visited);
            if (iterator.hasNext()) {
                sb.append(',');
            }
            if (pretty) {
                sb.append('\n');
            }
        }
        if (pretty) {
            pad(sb, depth, indent);
        }
        sb.append('}');
    }

    private static void pad(StringBuilder sb, int depth, String indent) {
        sb.append(indent.repeat(depth));
    }

    private static final Pattern JS_IDENTIFIER_PATTERN = Pattern.compile("^[A-Za-z_$][A-Za-z0-9_$]*$");

    private static boolean isValidJsonKey(String key) {
        return JS_IDENTIFIER_PATTERN.matcher(key).matches();
    }

    /**
     * Quote and escape a String as a strict-JSON string literal. The
     * {@link #formatJson} entry points treat a bare String argument as text
     * that is already formatted, so a caller that needs {@code JSON.stringify}
     * semantics for a String value comes here instead.
     */
    public static String formatJsonString(String raw) {
        return '"' + escapeJsonValue(raw) + '"';
    }

    // Strict JSON string escape, matching the surface json-smart's
    // JSONStyle.LT_COMPRESS produced for box:
    //   " and \ → escaped; 0x08/09/0A/0C/0D → named escapes b/t/n/f/r;
    //   other 0x00..0x1F → four-hex u-escape (uppercase);
    //   0x7F and 0x80..0x9F → four-hex u-escape;
    //   U+2028 / U+2029 → four-hex u-escape (these break JS string literals
    //   if left raw, even though they're valid in JSON itself).
    // Note: contrary to the legacy name, LT_COMPRESS does NOT escape < > or /.
    private static String escapeJsonValue(String raw) {
        if (raw == null) {
            return null;
        }
        int len = raw.length();
        // fast path: scan to find first char that needs escaping
        int i = 0;
        while (i < len) {
            char c = raw.charAt(i);
            if (c < 0x20 || c == '"' || c == '\\' || (c >= 0x7F && c <= 0x9F) || c == 0x2028 || c == 0x2029) {
                break;
            }
            i++;
        }
        if (i == len) {
            return raw;
        }
        StringBuilder sb = new StringBuilder(len + 16);
        sb.append(raw, 0, i);
        for (; i < len; i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                default:
                    if (c < 0x20 || (c >= 0x7F && c <= 0x9F) || c == 0x2028 || c == 0x2029) {
                        sb.append(String.format("\\u%04X", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

}
