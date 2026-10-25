package com.box.js;

import com.box.parser.Node;
import com.box.parser.NodeType;
import com.box.parser.TokenType;

import java.util.BitSet;
import java.util.function.Function;

/** Proves scoped induction variables independently of the rest of a numeric function. */
final class LoopAnalysis {
    private LoopAnalysis() { }

    static BitSet counters(Node body, SlotTable table, Function<Node, Double> constant) {
        BitSet result = new BitSet(table.size());
        collect(body, table, constant, result);
        return result;
    }

    private static Node unwrap(Node node) {
        while (node.type == NodeType.EXPR || (node.type == NodeType.EXPR_LIST && node.size() == 1)
                || node.type == NodeType.PAREN_EXPR) node = node.type == NodeType.PAREN_EXPR ? node.get(1) : node.getFirst();
        return node;
    }

    private static boolean integer(Double value) {
        return value != null && value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE
                && value == Math.rint(value) && Double.doubleToRawLongBits(value) != Long.MIN_VALUE;
    }

    private static void collect(Node node, SlotTable table, Function<Node, Double> constant, BitSet result) {
        if (node.type == NodeType.FOR_STMT) {
            int slot = counter(node, table, constant);
            if (slot >= 0) result.set(slot);
        }
        for (int i = 0; i < node.size(); i++) collect(node.get(i), table, constant, result);
    }

    private static int counter(Node loop, SlotTable table, Function<Node, Double> constant) {
        // A unique for-let binding cannot be assigned later outside this loop.
        Node init = loop.get(2);
        if (init.type != NodeType.VAR_STMT || loop.get(4).token.type == TokenType.SEMI) return -1;
        Node declaration = null;
        for (int i = 0; i < init.size(); i++) if (init.get(i).type == NodeType.VAR_DECL) {
            if (declaration != null) return -1;
            declaration = init.get(i);
        }
        if (declaration == null || declaration.size() <= 2) return -1;
        int slot = declaration.getFirst().slot;
        if (slot < 0 || table.kinds[slot] != SlotTable.KIND_LET || table.isFunctionScoped(slot)) return -1;
        Double initial = constant.apply(declaration.get(2));
        if (!integer(initial)) return -1;
        Node test = unwrap(loop.get(4));
        if (test.type != NodeType.LOGIC_EXPR || unwrap(test.getFirst()).type != NodeType.REF_EXPR
                || unwrap(test.getFirst()).slot != slot) return -1;
        Double bound = constant.apply(test.get(2));
        if (!integer(bound)) return -1;
        if (loop.get(6).token.type == TokenType.R_PAREN) return -1;
        Node update = unwrap(loop.get(6));
        long step;
        if (update.type == NodeType.MATH_POST_EXPR || update.type == NodeType.MATH_PRE_EXPR) {
            boolean post = update.type == NodeType.MATH_POST_EXPR;
            if (unwrap(update.get(post ? 0 : 1)).slot != slot) return -1;
            TokenType op = update.get(post ? 1 : 0).token.type;
            if (op != TokenType.PLUS_PLUS && op != TokenType.MINUS_MINUS) return -1;
            step = op == TokenType.PLUS_PLUS ? 1 : -1;
        } else if (update.type == NodeType.ASSIGN_EXPR && unwrap(update.getFirst()).slot == slot) {
            TokenType op = update.get(1).token.type;
            if (op != TokenType.PLUS_EQ && op != TokenType.MINUS_EQ) return -1;
            Double stride = constant.apply(update.get(2));
            if (!integer(stride)) return -1;
            step = op == TokenType.PLUS_EQ ? stride.longValue() : -stride.longValue();
        } else return -1;
        TokenType comparison = test.get(1).token.type;
        long count;
        if (step > 0 && (comparison == TokenType.LT || comparison == TokenType.LT_EQ)) {
            long end = bound.longValue() - (comparison == TokenType.LT ? 1 : 0);
            count = initial > end ? 0 : (end - initial.longValue()) / step + 1;
        } else if (step < 0 && (comparison == TokenType.GT || comparison == TokenType.GT_EQ)) {
            long end = bound.longValue() + (comparison == TokenType.GT ? 1 : 0);
            count = initial < end ? 0 : (initial.longValue() - end) / -step + 1;
        } else return -1;
        long last = initial.longValue() + count * step;
        if (last < Integer.MIN_VALUE || last > Integer.MAX_VALUE || writes(loop.getLast(), slot)) return -1;
        return slot;
    }

    private static boolean writes(Node node, int slot) {
        if ((node.type == NodeType.ASSIGN_EXPR || node.type == NodeType.MATH_POST_EXPR)
                && unwrap(node.getFirst()).slot == slot) return true;
        if (node.type == NodeType.MATH_PRE_EXPR && (node.getFirst().token.type == TokenType.PLUS_PLUS
                || node.getFirst().token.type == TokenType.MINUS_MINUS) && unwrap(node.get(1)).slot == slot) return true;
        if (node.type == NodeType.VAR_DECL && node.getFirst().slot == slot) return true;
        for (int i = 0; i < node.size(); i++) if (writes(node.get(i), slot)) return true;
        return false;
    }
}
