/*
 * The MIT License
 *
 * Copyright 2026 Karate Labs Inc.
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

import com.box.common.Resource;
import com.box.parser.JsParser;
import com.box.parser.Node;
import com.box.parser.NodeType;
import com.box.parser.ParserException;
import com.box.parser.TokenType;

/**
 * The global {@code Function} constructor.
 * <p>
 * {@code new Function('a', 'b', 'return a+b')} compiles a function from
 * source strings — params are all-but-last; the body is the last argument.
 * Implementation defers to {@link Engine#evalRaw} after wrapping the args
 * as a {@code (function anonymous(...) { ... })} expression.
 * <p>
 * {@code Function.prototype} returns the {@link JsFunctionPrototype#INSTANCE}
 * singleton — the same object that {@code Object.getPrototypeOf(someFn)}
 * resolves to for any user or built-in function, satisfying spec identity.
 */
class JsFunctionConstructor extends JsFunction {
    JsFunctionConstructor() {
        this.name = "Function";
        this.length = 1;
        installIntrinsics();
    }

    private void installIntrinsics() {
        defineOwn("prototype", JsFunctionPrototype.INSTANCE, PropertySlot.INTRINSIC);
    }

    @Override
    public Object call(Context context, Object[] args) {
        CoreContext cc = context instanceof CoreContext c ? c : null;
        StringBuilder paramsBuilder = new StringBuilder();
        String body = "";
        if (args.length > 0) {
            for (int i = 0; i < args.length - 1; i++) {
                if (i > 0) paramsBuilder.append(',');
                String param = Terms.toStringCoerce(args[i], cc);
                if (cc != null && cc.isError()) return Terms.UNDEFINED;
                paramsBuilder.append(param);
            }
            body = Terms.toStringCoerce(args[args.length - 1], cc);
            if (cc != null && cc.isError()) return Terms.UNDEFINED;
        }
        String params = paramsBuilder.toString();
        Engine engine = context.getEngine();
        if (engine == null) {
            throw JsErrorException.typeError("Function constructor unavailable: no engine");
        }
        try {
            if (!params.isEmpty()) {
                validateSingleFunction("(function(" + params + "\n) {})", "Invalid function parameter list");
            }
            if (!body.isEmpty()) {
                validateSingleFunction("(function() {\n" + body + "\n})", "Invalid function body");
            }
            String src = "(function anonymous(" + params + "\n) {\n" + body + "\n})";
            return engine.evalRaw(src);
        } catch (ParserException e) {
            // CreateDynamicFunction (§20.2.1.1): an unparsable body is a JS
            // SyntaxError, not a host parse exception
            throw JsErrorException.syntaxError(e.getMessage());
        }
    }

    private static Node unwrapSingle(Node node) {
        Node current = node;
        while ((current.type == NodeType.STATEMENT || current.type == NodeType.EXPR_LIST || current.type == NodeType.EXPR)
                && current.size() >= 1) {
            if (current.type == NodeType.EXPR_LIST && current.size() != 1) {
                return null;
            }
            if (current.type == NodeType.EXPR && current.size() != 1) {
                return null;
            }
            current = current.getFirst();
        }
        return current;
    }

    private static void validateSingleFunction(String source, String errorMessage) {
        Node program = new JsParser(Resource.text(source)).parse();
        Node single = null;
        for (int i = 0; i < program.size(); i++) {
            Node child = program.get(i);
            if (child.type == NodeType.EOS || (child.isToken() && child.token.type == TokenType.EOF)) {
                continue;
            }
            if (single != null) {
                throw JsErrorException.syntaxError(errorMessage);
            }
            single = child;
        }
        if (single == null) {
            throw JsErrorException.syntaxError(errorMessage);
        }
        Node current = unwrapSingle(single);
        if (current == null || current.type != NodeType.PAREN_EXPR || current.size() != 3) {
            throw JsErrorException.syntaxError(errorMessage);
        }
        Node inner = unwrapSingle(current.get(1));
        if (inner == null || inner.type != NodeType.FN_EXPR) {
            throw JsErrorException.syntaxError(errorMessage);
        }
    }

}
