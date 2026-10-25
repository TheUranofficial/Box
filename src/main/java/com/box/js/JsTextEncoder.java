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
package com.box.js;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * JavaScript TextEncoder for encoding strings to byte arrays.
 */
class JsTextEncoder extends JsObject implements JsCallable {

    private final JsBuiltinMethod encode = new JsBuiltinMethod("encode", 0, (context, args) -> {
        Object input = args.length == 0 ? Terms.UNDEFINED : args[0];
        if (input instanceof JsSymbol) throw JsErrorException.typeError("Cannot convert a Symbol value to a string");
        CoreContext cc = context instanceof CoreContext c ? c : null;
        String text = input == Terms.UNDEFINED ? "" : Terms.toStringCoerce(input, cc);
        if (cc != null && cc.isError()) return Terms.UNDEFINED;
        return scalarString(text).getBytes(StandardCharsets.UTF_8);
    });

    // WebIDL USVString replaces isolated UTF-16 surrogates with U+FFFD.
    // String.getBytes alone would encode those as '?' on the JDK.
    private static String scalarString(String text) {
        StringBuilder repaired = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                i++; continue;
            }
            if (Character.isSurrogate(c)) {
                if (repaired == null) repaired = new StringBuilder(text);
                repaired.setCharAt(i, '\uFFFD');
            }
        }
        return repaired == null ? text : repaired.toString();
    }

    @Override
    protected Object resolveOwnIntrinsic(String name) {
        if ("encode".equals(name)) {
            return encode;
        }
        if ("encoding".equals(name)) return "utf-8";
        return null;
    }

    private static final List<String> INTRINSIC_NAMES = List.of("encode", "encoding");

    @Override
    protected Iterable<String> ownIntrinsicNames() {
        return INTRINSIC_NAMES;
    }

    @Override
    public Object call(Context context, Object[] args) {
        return this;
    }

    @Override
    public boolean isConstructable() {
        return true;
    }

}
