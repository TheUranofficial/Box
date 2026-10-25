package com.box.js;

import com.box.parser.Node;
import com.box.parser.NodeType;
import com.box.parser.TokenType;

/** Bounded interval proof for pure numeric functions; no script code is executed. */
final class IntegerAnalysis {
    record Proof(int minimumArgument, int maximumArgument) { }
    private record Range(long low, long high, boolean negativeZero) {
        boolean zero() { return low <= 0 && high >= 0; }
        boolean int32() { return low >= Integer.MIN_VALUE && high <= Integer.MAX_VALUE; }
        boolean single() { return low == high; }
    }
    private static final long SAFE = 9007199254740991L;
    private static final Range INTS = new Range(Integer.MIN_VALUE, Integer.MAX_VALUE, false);
    private static final class Reject extends RuntimeException {
        Reject() { super(null, null, false, false); }
    }
    private static void require(boolean value) { if (!value) throw new Reject(); }

    private final SlotTable table;
    private int remaining = 20000;

    private IntegerAnalysis(SlotTable table) { this.table = table; }

    static Proof analyze(JsFunctionNode function, SlotTable table) {
        for (Proof proof : new Proof[]{new Proof(Integer.MIN_VALUE, Integer.MAX_VALUE), new Proof(-32768, 32767)}) {
            try {
                IntegerAnalysis analysis = new IntegerAnalysis(table);
                Range[] state = new Range[table.size()];
                for (int slot : table.paramSlots) state[slot] = new Range(proof.minimumArgument, proof.maximumArgument, false);
                if (function.body.type == NodeType.BLOCK) analysis.statement(function.body, state);
                else analysis.stored(analysis.expression(function.body, state));
                return proof;
            } catch (Reject | ArithmeticException e) {
                // The ordinary numeric/generic variants remain available.
            }
        }
        return null;
    }

    private void spend() { require(--remaining >= 0); }
    private static Node unwrap(Node node) {
        while (node.type == NodeType.EXPR || (node.type == NodeType.EXPR_LIST && node.size() == 1)
                || node.type == NodeType.PAREN_EXPR) node = node.type == NodeType.PAREN_EXPR ? node.get(1) : node.getFirst();
        return node;
    }
    private int binding(Node node) { return node.slot >= 0 ? node.slot : table.indexOf(node.getText()); }
    private static Range range(long low, long high, boolean negativeZero) {
        require(low >= -SAFE && high <= SAFE && low <= high);
        return new Range(low, high, negativeZero);
    }
    private static Range union(Range a, Range b) {
        return a == null || b == null ? null : new Range(Math.min(a.low, b.low), Math.max(a.high, b.high), a.negativeZero || b.negativeZero);
    }
    private static void merge(Range[] target, Range[] left, Range[] right) {
        for (int i = 0; i < target.length; i++) target[i] = union(left[i], right[i]);
    }
    private Range stored(Range range) { require(range.int32() && !range.negativeZero); return range; }
    private static Range converted(Range value) {
        if (value.single()) {
            int integer = Terms.toInt32((double) value.low);
            return new Range(integer, integer, false);
        }
        return value.int32() ? new Range(value.low, value.high, false) : INTS;
    }

    private Range expression(Node source, Range[] state) {
        spend(); Node node = unwrap(source);
        return switch (node.type) {
            case LIT_EXPR -> {
                require(node.getFirst().isToken() && node.getFirst().token.type == TokenType.NUMBER);
                double value = ((Number) Terms.literalValue(node.getFirst().token)).doubleValue();
                require(Double.isFinite(value) && Math.abs(value) <= SAFE && (long) value == value);
                yield range((long) value, (long) value, Double.doubleToRawLongBits(value) == Long.MIN_VALUE);
            }
            case REF_EXPR -> {
                require(node.slot >= 0 && state[node.slot] != null); yield state[node.slot];
            }
            case MATH_ADD_EXPR, MATH_MUL_EXPR, LOGIC_BIT_EXPR -> {
                Range left = expression(node.getFirst(), state), right = expression(node.get(2), state);
                yield binary(node.get(1).token.type, left, right);
            }
            case ASSIGN_EXPR -> {
                Node ref = unwrap(node.getFirst()); require(ref.type == NodeType.REF_EXPR && ref.slot >= 0);
                TokenType op = node.get(1).token.type;
                Range old = state[ref.slot];
                Range right = expression(node.get(2), state);
                require(op == TokenType.EQ || old != null);
                Range result = op == TokenType.EQ ? right : binary(op, old, right);
                state[ref.slot] = stored(result); yield result;
            }
            case MATH_PRE_EXPR, MATH_POST_EXPR -> {
                boolean post = node.type == NodeType.MATH_POST_EXPR;
                TokenType op = node.get(post ? 1 : 0).token.type;
                Node operand = unwrap(node.get(post ? 0 : 1)); Range old = expression(operand, state);
                if (op == TokenType.PLUS) yield old;
                if (op == TokenType.MINUS) yield range(-old.high, -old.low, old.zero());
                require(op == TokenType.PLUS_PLUS || op == TokenType.MINUS_MINUS);
                long delta = op == TokenType.PLUS_PLUS ? 1 : -1;
                Range value = stored(range(Math.addExact(old.low, delta), Math.addExact(old.high, delta), false));
                state[operand.slot] = value; yield post ? old : value;
            }
            case LOGIC_TERN_EXPR -> {
                condition(node.getFirst(), state);
                Range[] left = state.clone(), right = state.clone();
                Range a = expression(node.get(2), left), b = expression(node.get(4), right);
                merge(state, left, right); yield union(a, b);
            }
            default -> throw new Reject();
        };
    }

    private Range binary(TokenType op, Range a, Range b) {
        return switch (op) {
            case PLUS, PLUS_EQ -> range(Math.addExact(a.low, b.low), Math.addExact(a.high, b.high), a.negativeZero || b.negativeZero);
            case MINUS, MINUS_EQ -> range(Math.subtractExact(a.low, b.high), Math.subtractExact(a.high, b.low), a.negativeZero || b.negativeZero);
            case STAR, STAR_EQ -> {
                long x = Math.multiplyExact(a.low, b.low), y = Math.multiplyExact(a.low, b.high);
                long z = Math.multiplyExact(a.high, b.low), w = Math.multiplyExact(a.high, b.high);
                yield range(Math.min(Math.min(x, y), Math.min(z, w)), Math.max(Math.max(x, y), Math.max(z, w)),
                        a.negativeZero || b.negativeZero || (a.zero() && b.low < 0) || (b.zero() && a.low < 0));
            }
            case SLASH, SLASH_EQ -> {
                require(a.int32() && b.int32() && b.single() && b.low != 0);
                require(b.low == 1 || b.low == -1 || (a.single() && a.low % b.low == 0));
                long x = a.low / b.low, y = a.high / b.low;
                Range result = range(Math.min(x, y), Math.max(x, y), a.negativeZero || (a.zero() && b.low < 0));
                // Java's MIN_VALUE / -1 overflows even when a later bitwise op wraps.
                require(!(a.low == Integer.MIN_VALUE && b.low == -1)); yield result;
            }
            case PERCENT, PERCENT_EQ -> {
                require(a.int32() && b.int32() && b.single() && b.low != 0);
                long max = Math.abs(b.low) - 1;
                yield range(a.low < 0 ? -max : 0, a.high > 0 ? max : 0, a.negativeZero || a.low < 0);
            }
            case AMP, AMP_EQ, PIPE, PIPE_EQ, CARET, CARET_EQ, LT_LT, LT_LT_EQ,
                    GT_GT, GT_GT_EQ, GT_GT_GT, GT_GT_GT_EQ -> bitwise(op, converted(a), converted(b));
            default -> throw new Reject();
        };
    }

    private static Range bitwise(TokenType op, Range a, Range b) {
        if (a.single() && b.single()) {
            int x = (int) a.low, y = (int) b.low;
            long result = switch (op) {
                case AMP, AMP_EQ -> x & y; case PIPE, PIPE_EQ -> x | y; case CARET, CARET_EQ -> x ^ y;
                case LT_LT, LT_LT_EQ -> x << y; case GT_GT, GT_GT_EQ -> x >> y;
                default -> Integer.toUnsignedLong(x >>> y);
            };
            return new Range(result, result, false);
        }
        return switch (op) {
            case AMP, AMP_EQ -> {
                if (b.single() && b.low >= 0) yield new Range(0, b.low, false);
                if (a.single() && a.low >= 0) yield new Range(0, a.low, false);
                yield INTS;
            }
            case GT_GT_GT, GT_GT_GT_EQ -> {
                if (b.single()) {
                    int count = (int) b.low & 31;
                    yield new Range(0, (a.low >= 0 ? a.high : 0xffffffffL) >>> count, false);
                }
                yield new Range(0, 0xffffffffL, false);
            }
            default -> INTS;
        };
    }

    private void condition(Node source, Range[] state) {
        Node node = unwrap(source);
        if (node.type == NodeType.LOGIC_EXPR) {
            require(expression(node.getFirst(), state).int32());
            require(expression(node.get(2), state).int32());
        } else require(expression(node, state).int32());
    }

    private void statement(Node node, Range[] state) {
        spend();
        switch (node.type) {
            case STATEMENT -> statement(node.getFirst(), state);
            case BLOCK, EXPR_LIST -> {
                for (int i = 0; i < node.size(); i++) if (!node.get(i).isToken() && node.get(i).type != NodeType.EOS) statement(node.get(i), state);
            }
            case VAR_STMT -> {
                for (int i = 0; i < node.size(); i++) if (node.get(i).type == NodeType.VAR_DECL) {
                    Node decl = node.get(i); require(decl.size() > 2);
                    state[binding(decl.getFirst())] = stored(expression(decl.get(2), state));
                }
            }
            case RETURN_STMT -> {
                if (node.size() > 1) {
                    Node result = unwrap(node.get(1));
                    if (result.type == NodeType.LOGIC_EXPR) condition(result, state); else stored(expression(result, state));
                }
            }
            case IF_STMT -> {
                condition(node.get(2), state);
                Range[] left = state.clone(), right = state.clone();
                statement(node.get(4), left); if (node.size() > 5) statement(node.get(6), right);
                merge(state, left, right);
            }
            case FOR_STMT -> loop(node, state);
            case EOS, TOKEN -> { }
            default -> {
                Node expr = unwrap(node);
                if (expr.type == NodeType.LOGIC_EXPR) condition(expr, state); else expression(expr, state);
            }
        }
    }

    private static boolean constant(Node source) {
        Node node = unwrap(source);
        return switch (node.type) {
            case LIT_EXPR -> node.getFirst().isToken() && node.getFirst().token.type == TokenType.NUMBER;
            case MATH_ADD_EXPR, MATH_MUL_EXPR, LOGIC_BIT_EXPR -> constant(node.getFirst()) && constant(node.get(2));
            case MATH_PRE_EXPR -> (node.getFirst().token.type == TokenType.PLUS || node.getFirst().token.type == TokenType.MINUS) && constant(node.get(1));
            default -> false;
        };
    }

    private void bodySafe(Node node, int counter) {
        spend();
        require(node.type != NodeType.BREAK_STMT && node.type != NodeType.CONTINUE_STMT && node.type != NodeType.RETURN_STMT);
        if (node.type == NodeType.ASSIGN_EXPR) require(unwrap(node.getFirst()).slot != counter);
        if (node.type == NodeType.MATH_POST_EXPR) require(unwrap(node.getFirst()).slot != counter);
        if (node.type == NodeType.MATH_PRE_EXPR && (node.getFirst().token.type == TokenType.PLUS_PLUS || node.getFirst().token.type == TokenType.MINUS_MINUS))
            require(unwrap(node.get(1)).slot != counter);
        if (node.type == NodeType.VAR_DECL) require(binding(node.getFirst()) != counter);
        for (int i = 0; i < node.size(); i++) bodySafe(node.get(i), counter);
    }

    private void loop(Node node, Range[] state) {
        boolean noInit = node.get(2).token.type == TokenType.SEMI;
        int first = noInit ? 2 : 3;
        require(node.get(first + 1).token.type != TokenType.SEMI);
        Node test = unwrap(node.get(first + 1)); require(test.type == NodeType.LOGIC_EXPR);
        Node ref = unwrap(test.getFirst()); require(ref.type == NodeType.REF_EXPR && ref.slot >= 0);
        int counter = ref.slot;
        Node bound = test.get(2); require(constant(bound));
        Range limit = stored(expression(bound, state)); require(limit.single());
        TokenType op = test.get(1).token.type;
        Node update = unwrap(node.get(first + 3));
        long step;
        if (update.type == NodeType.MATH_POST_EXPR || update.type == NodeType.MATH_PRE_EXPR) {
            boolean post = update.type == NodeType.MATH_POST_EXPR;
            require(unwrap(update.get(post ? 0 : 1)).slot == counter);
            TokenType token = update.get(post ? 1 : 0).token.type;
            require(token == TokenType.PLUS_PLUS || token == TokenType.MINUS_MINUS);
            step = token == TokenType.PLUS_PLUS ? 1 : -1;
        } else {
            require(update.type == NodeType.ASSIGN_EXPR && unwrap(update.getFirst()).slot == counter);
            TokenType token = update.get(1).token.type; require(token == TokenType.PLUS_EQ || token == TokenType.MINUS_EQ);
            require(constant(update.get(2))); Range stride = stored(expression(update.get(2), state)); require(stride.single());
            step = token == TokenType.PLUS_EQ ? stride.low : -stride.low;
        }
        require(step != 0);
        if (!noInit) statement(node.get(2), state);
        Range initial = state[counter]; require(initial != null && initial.single());
        long end, count;
        if (step > 0) {
            require(op == TokenType.LT || op == TokenType.LT_EQ);
            end = limit.low - (op == TokenType.LT ? 1 : 0);
            count = initial.low > end ? 0 : (end - initial.low) / step + 1;
        } else {
            require(op == TokenType.GT || op == TokenType.GT_EQ);
            end = limit.low + (op == TokenType.GT ? 1 : 0);
            count = initial.low < end ? 0 : (initial.low - end) / -step + 1;
        }
        require(count <= 4096); bodySafe(node.getLast(), counter);
        for (long iteration = 0; iteration < count; iteration++) {
            condition(test, state); statement(node.getLast(), state); expression(update, state);
        }
        condition(test, state);
    }
}
