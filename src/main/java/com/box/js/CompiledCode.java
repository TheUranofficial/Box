package com.box.js;

import com.box.parser.Node;

/** Immutable per-function constants; generated classes have the same lifetime as their function. */
final class CompiledCode {
    private static final com.box.parser.TokenType[] OPERATORS = com.box.parser.TokenType.values();
    static final class Stop extends RuntimeException {
        private Stop() { super(null, null, false, false); }
    }
    private static final Stop STOP = new Stop();

    static void check(CoreContext context) { if (context.isStopped()) throw STOP; }


    static void validateCallable(Object value, Node node) {
        if (!(value instanceof JsCallable)) throw JsErrorException.notAFunction(node);
        if (value instanceof JsFunctionNode function && function.isClassConstructor) {
            throw JsErrorException.typeError("Class constructor " + function.name + " cannot be invoked without 'new'");
        }
    }
    interface Body {
        Object generic(CompiledCode code, CoreContext context);
        Object numeric(CompiledCode code, CoreContext context);
        Object fast(CompiledCode code, Object[] arguments);
        Object integer(CompiledCode code, CoreContext context);
        Object fastInteger(CompiledCode code, Object[] arguments);
    }

    final Node[] nodes;
    final Object[] constants;
    final int[] parameterSlots;
    final boolean numeric;
    final IntegerAnalysis.Proof integerProof;
    Body body;

    CompiledCode(Node[] nodes, Object[] constants, int[] parameterSlots, boolean numeric, IntegerAnalysis.Proof integerProof) {
        this.nodes = nodes;
        this.constants = constants;
        this.parameterSlots = parameterSlots.clone();
        this.numeric = numeric;
        this.integerProof = integerProof;
    }

    Object fast(Object[] args) {
        return integers(args, false) ? body.fastInteger(this, args) : body.fast(this, args);
    }

    private boolean integers(Object[] values, boolean frame) {
        if (integerProof == null) return false;
        for (int i = 0; i < parameterSlots.length; i++) {
            Object value = values[frame ? parameterSlots[i] : i];
            if (!(value instanceof Integer integer) || integer < integerProof.minimumArgument()
                    || integer > integerProof.maximumArgument()) return false;
        }
        return true;
    }

    boolean canExecute(CoreContext context) {
        return context.frame != null && !context.isStopped() && !Engine.DEBUG
                && context.root.listener == null && context.root.interceptor == null
                && context.root.pointFactory == null && !Interpreter.logger.isTraceEnabled();
    }

    boolean canExecuteFast(CoreContext context, Object[] args) {
        if (!numeric || args.length < parameterSlots.length || Engine.DEBUG || context.root.listener != null
                || context.root.interceptor != null || context.root.pointFactory != null || Interpreter.logger.isTraceEnabled()) return false;
        for (int i = 0; i < parameterSlots.length; i++) {
            Object value = args[i];
            if (!(value instanceof Integer || value instanceof Long || value instanceof Double)) return false;
        }
        return true;
    }

    Object execute(CoreContext context) {
        int level = context.currentLevel;
        try {
            return executeBody(context);
        } finally {
            while (context.currentLevel > level) context.exitScope();
        }
    }

    private Object executeBody(CoreContext context) {
        if (integers(context.frame, true)) return body.integer(this, context);
        if (numeric) {
            boolean numbers = true;
            for (int slot : parameterSlots) {
                Object value = context.frame[slot];
                if (!(value instanceof Integer || value instanceof Long || value instanceof Double)) {
                    numbers = false;
                    break;
                }
            }
            if (numbers) return body.numeric(this, context);
        }
        return body.generic(this, context);
    }

    static Object read(CoreContext context, int slot, Node node) {
        Object value = context.frame[slot];
        return value == SlotTable.TDZ || value == SlotTable.UNDECLARED ? Interpreter.eval(node, context) : value;
    }

    static Object declare(CoreContext context, int slot, Object value) {
        if (value instanceof JsFunction function && (function.name == null || function.name.isEmpty())) {
            function.name = context.frameTable.names[slot];
        }
        context.frame[slot] = value;
        return value;
    }

    static Object assign(CoreContext context, int slot, Object value, Node node) {
        context.updateSlot(slot, value, node);
        return value;
    }

    static void scope(CoreContext context, Node node) {
        context.enterScope(node.type == com.box.parser.NodeType.BLOCK ? ContextScope.BLOCK : ContextScope.LOOP_INIT, node);
        LexicalScope lexical = LexicalScope.of(node);
        if (lexical != LexicalScope.NONE) lexical.instantiate(context);
    }

    static Object compare(Object left, Object right, int op, CoreContext context) {
        return switch (OPERATORS[op]) {
            case EQ_EQ -> Terms.looseEq(left, right, context);
            case EQ_EQ_EQ -> Terms.strictEq(left, right);
            case NOT_EQ -> !Terms.looseEq(left, right, context);
            case NOT_EQ_EQ -> !Terms.strictEq(left, right);
            case LT -> Terms.isLessThan(left, right, true, context) == 1;
            case GT -> Terms.isLessThan(right, left, false, context) == 1;
            case LT_EQ -> Terms.isLessThan(right, left, false, context) == 0;
            case GT_EQ -> Terms.isLessThan(left, right, true, context) == 0;
            default -> throw new IllegalStateException("Unknown comparison");
        };
    }

    static boolean numberTruthy(double value) { return value != 0 && !Double.isNaN(value); }
}
