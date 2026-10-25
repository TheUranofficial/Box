package com.box.js;

import com.box.parser.Node;
import com.box.parser.TokenType;

import java.util.ArrayList;
import java.util.List;

import static com.box.js.Terms.toInt32;

/** Immutable primitive-number plans for side-effect-free expressions over local slots. */
final class NumericExpression {
    static final Object MISS = new Object();
    private static final boolean ENABLED = !"false".equals(System.getProperty("box.js.numericExpressions"));
    private static final byte CONSTANT = 0, SLOT = 1, ADD = 2, SUBTRACT = 3, MULTIPLY = 4,
            DIVIDE = 5, REMAINDER = 6, AND = 7, OR = 8, XOR = 9,
            LEFT = 10, RIGHT = 11, UNSIGNED_RIGHT = 12, NEGATE = 13, POSITIVE = 14;

    private final SlotTable table;
    private final byte[] operations;
    private final int[] slots;
    private final double[] constants;
    private final int stackSize;

    private NumericExpression(SlotTable table, Builder builder) {
        this.table = table;
        if (builder == null) {
            operations = null;
            slots = null;
            constants = null;
            stackSize = 0;
        } else {
            int count = builder.instructions.size();
            operations = new byte[count];
            slots = new int[count];
            constants = new double[count];
            for (int i = 0; i < count; i++) {
                Instruction instruction = builder.instructions.get(i);
                operations[i] = instruction.operation;
                slots[i] = instruction.slot;
                constants[i] = instruction.constant;
            }
            stackSize = builder.maxDepth;
        }
    }

    static Object tryEvaluate(Node node, CoreContext context) {
        if (!ENABLED || context.frame == null || context.frameTable == null) return MISS;
        // Preserve every debugger/listener event on the ordinary interpreter path.
        if (context.root.listener != null || context.root.interceptor != null
                || context.root.pointFactory != null || context.isError()) return MISS;
        Object cached = node.meta;
        NumericExpression expression;
        if (cached instanceof NumericExpression existing && existing.table == context.frameTable) {
            expression = existing;
        } else {
            Builder builder = new Builder(context);
            boolean supported = builder.compile(node) && builder.operatorCount >= 3;
            expression = new NumericExpression(context.frameTable, supported ? builder : null);
            node.meta = expression;
        }
        return expression.operations == null ? MISS : expression.evaluate(context);
    }

    private Object evaluate(CoreContext context) {
        double[] stack = context.numericStack;
        if (stack == null || stack.length < stackSize) {
            stack = new double[stackSize];
            context.numericStack = stack;
        }
        Object[] frame = context.frame;
        int top = 0;
        for (int i = 0; i < operations.length; i++) {
            byte operation = operations[i];
            if (operation == CONSTANT) {
                stack[top++] = constants[i];
            } else if (operation == SLOT) {
                Object value = frame[slots[i]];
                // Unknown objects, BigInt, uninitialized slots and strings deopt before
                // any observable action. The plan contains no calls, getters or writes.
                if (!(value instanceof Integer || value instanceof Long || value instanceof Double)) return MISS;
                stack[top++] = ((Number) value).doubleValue();
            } else if (operation == NEGATE) {
                stack[top - 1] = -stack[top - 1];
            } else if (operation != POSITIVE) {
                double right = stack[--top];
                double left = stack[top - 1];
                stack[top - 1] = switch (operation) {
                    case ADD -> left + right;
                    case SUBTRACT -> left - right;
                    case MULTIPLY -> left * right;
                    case DIVIDE -> left / right;
                    case REMAINDER -> left % right;
                    case AND -> toInt32(left) & toInt32(right);
                    case OR -> toInt32(left) | toInt32(right);
                    case XOR -> toInt32(left) ^ toInt32(right);
                    case LEFT -> toInt32(left) << toInt32(right);
                    case RIGHT -> toInt32(left) >> toInt32(right);
                    case UNSIGNED_RIGHT -> Integer.toUnsignedLong(toInt32(left) >>> toInt32(right));
                    default -> throw new IllegalStateException("Unknown numeric operation");
                };
            }
        }
        return Terms.narrow(stack[0]);
    }

    private record Instruction(byte operation, int slot, double constant) {}

    private static final class Builder {
        final CoreContext context;
        final List<Instruction> instructions = new ArrayList<>();
        int depth;
        int maxDepth;
        int operatorCount;

        Builder(CoreContext context) {
            this.context = context;
        }

        boolean compile(Node node) {
            if (instructions.size() >= 64) return false;
            return switch (node.type) {
                case EXPR -> compile(node.getFirst());
                case EXPR_LIST -> node.size() == 1 && compile(node.getFirst());
                case PAREN_EXPR -> compile(node.get(1));
                case REF_EXPR -> {
                    if (node.slot < 0) yield false;
                    push(SLOT, node.slot, 0);
                    yield true;
                }
                case LIT_EXPR -> {
                    if (node.getFirst().token.type != TokenType.NUMBER) yield false;
                    Object value = Interpreter.eval(node, context);
                    if (!(value instanceof Number number)) yield false;
                    push(CONSTANT, -1, number.doubleValue());
                    yield true;
                }
                case MATH_ADD_EXPR, MATH_MUL_EXPR, LOGIC_BIT_EXPR -> {
                    byte operation = operation(node.get(1).token.type);
                    if (operation < 0 || !compile(node.get(0)) || !compile(node.get(2))) yield false;
                    instructions.add(new Instruction(operation, -1, 0));
                    depth--;
                    operatorCount++;
                    yield true;
                }
                case MATH_PRE_EXPR -> {
                    TokenType type = node.getFirst().token.type;
                    if (type != TokenType.PLUS && type != TokenType.MINUS) yield false;
                    if (!compile(node.get(1))) yield false;
                    instructions.add(new Instruction(type == TokenType.MINUS ? NEGATE : POSITIVE, -1, 0));
                    operatorCount++;
                    yield true;
                }
                default -> false;
            };
        }

        private void push(byte operation, int slot, double constant) {
            instructions.add(new Instruction(operation, slot, constant));
            maxDepth = Math.max(maxDepth, ++depth);
        }

        private static byte operation(TokenType token) {
            return switch (token) {
                case PLUS -> ADD;
                case MINUS -> SUBTRACT;
                case STAR -> MULTIPLY;
                case SLASH -> DIVIDE;
                case PERCENT -> REMAINDER;
                case AMP -> AND;
                case PIPE -> OR;
                case CARET -> XOR;
                case LT_LT -> LEFT;
                case GT_GT -> RIGHT;
                case GT_GT_GT -> UNSIGNED_RIGHT;
                default -> -1;
            };
        }
    }
}
