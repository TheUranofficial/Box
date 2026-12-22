package com.box.js;

import com.box.parser.Node;
import com.box.parser.NodeType;
import com.box.parser.TokenType;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

import static org.objectweb.asm.Opcodes.*;

/** Explicit whole-function compiler. Unsupported scope/control shapes decline before execution. */
final class BytecodeCompiler {
    private static final String C = "com/box/js/CoreContext", P = "com/box/js/CompiledCode",
            I = "com/box/js/Interpreter", T = "com/box/js/Terms", N = "com/box/parser/Node";
    private static final String OC = "L" + C + ";", OP = "L" + P + ";", ON = "L" + N + ";";
    private static final String O = "Ljava/lang/Object;";
    private static final String NAME = "com/box/js/GeneratedFunction";
    private static final Handle BOOTSTRAP = new Handle(H_INVOKESTATIC, "com/box/js/CompiledJavaCall", "bootstrap",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;I)Ljava/lang/invoke/CallSite;", false);
    private static final class Declined extends RuntimeException {
        Declined() { super("Unsupported function shape"); }
    }
    private static void require(boolean condition) { if (!condition) throw new Declined(); }

    private final JsFunctionNode function;
    private final SlotTable table;
    private final List<Node> nodes = new ArrayList<>();
    private final IdentityHashMap<Node, Integer> indices = new IdentityHashMap<>();
    private final List<Object> constants = new ArrayList<>();
    private final IdentityHashMap<Node, Integer> literals = new IdentityHashMap<>();
    private final IdentityHashMap<Node, Double> numericConstants = new IdentityHashMap<>();
    private BitSet integerCounters = new BitSet();
    private final boolean primitiveStatements = !"false".equals(System.getProperty("box.js.primitiveStatements"));
    private final int javaCallArity = "false".equals(System.getProperty("box.js.extendedJavaCalls")) ? 2 : CompiledJavaCall.MAX_ARITY;

    private Double constantNumber(Node source) {
        Node node = unwrap(source);
        if (numericConstants.containsKey(node)) return numericConstants.get(node);
        Double result = null;
        if (node.type == NodeType.LIT_EXPR && node.getFirst().isToken() && node.getFirst().token.type == TokenType.NUMBER) {
            result = ((Number) Terms.literalValue(node.getFirst().token)).doubleValue();
        } else if (node.type == NodeType.MATH_PRE_EXPR) {
            TokenType op = node.getFirst().token.type;
            if (op == TokenType.PLUS || op == TokenType.MINUS) {
                Double operand = constantNumber(node.get(1));
                if (operand != null) result = op == TokenType.MINUS ? -operand : operand;
            }
        } else if (node.type == NodeType.MATH_ADD_EXPR || node.type == NodeType.MATH_MUL_EXPR || node.type == NodeType.LOGIC_BIT_EXPR) {
            Double a = constantNumber(node.getFirst()), b = constantNumber(node.get(2));
            if (a != null && b != null) {
                result = switch (node.get(1).token.type) {
                    case PLUS -> a + b; case MINUS -> a - b; case STAR -> a * b;
                    case SLASH -> a / b; case PERCENT -> a % b;
                    case AMP -> (double) (Terms.toInt32(a) & Terms.toInt32(b));
                    case PIPE -> (double) (Terms.toInt32(a) | Terms.toInt32(b));
                    case CARET -> (double) (Terms.toInt32(a) ^ Terms.toInt32(b));
                    case LT_LT -> (double) (Terms.toInt32(a) << Terms.toInt32(b));
                    case GT_GT -> (double) (Terms.toInt32(a) >> Terms.toInt32(b));
                    case GT_GT_GT -> (double) Integer.toUnsignedLong(Terms.toInt32(a) >>> Terms.toInt32(b));
                    default -> null;
                };
            }
        }
        numericConstants.put(node, result);
        return result;
    }

    private BytecodeCompiler(JsFunctionNode function, SlotTable table) {
        this.function = function;
        this.table = table;
    }

    static CompiledCode compile(JsFunctionNode function, SlotTable table) {
        try {
            return new BytecodeCompiler(function, table).build();
        } catch (Declined | org.objectweb.asm.MethodTooLargeException e) {
            if (Boolean.getBoolean("box.js.compilerDebug")) e.printStackTrace();
            return null;
        }
    }

    private CompiledCode build() {
        require(table.size() <= 128);
        for (int slot : table.paramSlots) require(slot >= 0);
        for (Node argument : function.argNodes) {
            require(argument.getFirst().isToken() && argument.getFirst().token.type == TokenType.IDENT);
            require(argument.size() == 1 || (argument.size() == 2 && argument.get(1).token.type == TokenType.COMMA));
        }
        validate(function.body, 0);
        Set<Integer> initialized = new HashSet<>();
        for (int slot : table.paramSlots) initialized.add(slot);
        boolean numeric = numericStatement(function.body, initialized);
        if (numeric && !"false".equals(System.getProperty("box.js.integerCounters")))
            integerCounters = LoopAnalysis.counters(function.body, table, this::constantNumber);
        IntegerAnalysis.Proof integerProof = numeric && !"false".equals(System.getProperty("box.js.integerCompilation"))
                ? IntegerAnalysis.analyze(function, table) : null;
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        // Hidden classes and the runtime both use Java 17 class files.
        writer.visit(V17, ACC_FINAL | ACC_SUPER, NAME, null, "java/lang/Object", new String[]{P + "$Body"});
        MethodVisitor constructor = writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode(); constructor.visitVarInsn(ALOAD, 0);
        constructor.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(RETURN); constructor.visitMaxs(0, 0); constructor.visitEnd();
        new Emitter(writer, false).generate();
        new Emitter(writer, true).generateNumeric(numeric);
        new Emitter(writer, true, true).generateFast(numeric);
        new Emitter(writer, true, false, true).generateInteger(integerProof != null);
        new Emitter(writer, true, true, true).generateInteger(integerProof != null);
        writer.visitEnd();
        CompiledCode code = new CompiledCode(nodes.toArray(Node[]::new), constants.toArray(), table.paramSlots, numeric, integerProof);
        if (Boolean.getBoolean("box.js.compilerDebug")) {
            System.err.println("Compiled " + function.name + ": numeric=" + numeric + ", integer=" + (integerProof != null)
                    + ", integerCounters=" + integerCounters.cardinality());
        }
        try {
            var lookup = MethodHandles.lookup().defineHiddenClass(writer.toByteArray(), true, MethodHandles.Lookup.ClassOption.NESTMATE);
            code.body = (CompiledCode.Body) lookup.findConstructor(lookup.lookupClass(), MethodType.methodType(void.class)).invoke();
            return code;
        } catch (Throwable e) {
            throw new IllegalStateException("Failed to generate JS function " + function.name, e);
        }
    }

    private int index(Node node) {
        Integer index = indices.get(node);
        if (index != null) return index;
        int next = nodes.size(); nodes.add(node); indices.put(node, next); return next;
    }

    private void validate(Node node, int depth) {
        require(depth < 128 && nodes.size() < 2048);
        index(node);
        switch (node.type) {
            case FN_EXPR, FN_ARROW_EXPR, AWAIT_EXPR, YIELD_EXPR, CLASS_EXPR, SUPER_EXPR,
                    TRY_STMT, THROW_STMT, SWITCH_STMT, LABELLED_STMT, DO_WHILE_STMT -> throw new Declined();
            case VAR_DECL -> require(node.getFirst().isToken() && declaredSlot(node.getFirst()) >= 0);
            case FOR_STMT -> require(cStyle(node));
            case BREAK_STMT, CONTINUE_STMT -> require(node.size() == 1);
            case BLOCK -> {
                int[] slots = LexicalScope.of(node).frameSlots(table);
                if (slots != null) for (int slot : slots) require(slot >= 0);
            }
            default -> { }
        }
        for (int i = 0; i < node.size(); i++) validate(node.get(i), depth + 1);
    }

    private int declaredSlot(Node binding) {
        return binding.slot >= 0 ? binding.slot : table.indexOf(binding.getText());
    }

    private static Node unwrap(Node node) {
        while (node.type == NodeType.EXPR || (node.type == NodeType.EXPR_LIST && node.size() == 1)
                || node.type == NodeType.PAREN_EXPR) node = node.type == NodeType.PAREN_EXPR ? node.get(1) : node.getFirst();
        return node;
    }

    private static boolean cStyle(Node node) {
        return node.size() > 3 && (node.get(2).token.type == TokenType.SEMI || node.get(3).token.type == TokenType.SEMI);
    }

    private record ForParts(Node init, Node test, Node update, Node body) { }
    private static ForParts parts(Node node) {
        boolean noInit = node.get(2).token.type == TokenType.SEMI;
        int first = noInit ? 2 : 3;
        Node test = node.get(first + 1).token.type == TokenType.SEMI ? null : node.get(first + 1);
        int second = test == null ? first + 1 : first + 2;
        Node update = node.get(second + 1).token.type == TokenType.R_PAREN ? null : node.get(second + 1);
        return new ForParts(noInit ? null : node.get(2), test, update, node.getLast());
    }

    private boolean writableNumber(Node node, Set<Integer> initialized) {
        node = unwrap(node);
        return node.type == NodeType.REF_EXPR && node.slot >= 0 && initialized.contains((int) node.slot)
                && table.kinds[node.slot] != SlotTable.KIND_CONST && table.kinds[node.slot] != SlotTable.KIND_PARAM;
    }

    private boolean numericExpression(Node node, Set<Integer> initialized) {
        node = unwrap(node);
        return switch (node.type) {
            case LIT_EXPR -> node.getFirst().isToken() && node.getFirst().token.type == TokenType.NUMBER;
            case REF_EXPR -> node.slot >= 0 && initialized.contains((int) node.slot);
            case MATH_ADD_EXPR, MATH_MUL_EXPR, LOGIC_BIT_EXPR -> numericExpression(node.get(0), initialized) && numericExpression(node.get(2), initialized);
            case MATH_PRE_EXPR -> node.getFirst().token.type == TokenType.PLUS_PLUS || node.getFirst().token.type == TokenType.MINUS_MINUS
                    ? writableNumber(node.get(1), initialized)
                    : (node.getFirst().token.type == TokenType.PLUS || node.getFirst().token.type == TokenType.MINUS) && numericExpression(node.get(1), initialized);
            case MATH_POST_EXPR -> writableNumber(node.getFirst(), initialized);
            case ASSIGN_EXPR -> writableNumber(node.getFirst(), initialized) && arithmeticAssignment(node.get(1).token.type)
                    && (node.get(1).token.type != TokenType.EQ || normalized(node.get(2)))
                    && numericExpression(node.get(2), initialized);
            case LOGIC_TERN_EXPR -> numericCondition(node.getFirst(), initialized) && numericExpression(node.get(2), initialized) && numericExpression(node.get(4), initialized);
            default -> false;
        };
    }

    // A plain parameter can carry a noncanonical Java wrapper (e.g. Double(2)
    // or Long(1)). Copying it into a primitive local and narrowing it later
    // would change overload selection in the caller. Keep those copies generic.
    private boolean normalized(Node source) {
        Node node = unwrap(source);
        if (node.type == NodeType.REF_EXPR) return node.slot >= 0 && table.kinds[node.slot] != SlotTable.KIND_PARAM;
        if (node.type == NodeType.MATH_PRE_EXPR && node.getFirst().token.type == TokenType.PLUS) return normalized(node.get(1));
        if (node.type == NodeType.LOGIC_TERN_EXPR) return normalized(node.get(2)) && normalized(node.get(4));
        if (node.type == NodeType.ASSIGN_EXPR && node.get(1).token.type == TokenType.EQ) return normalized(node.get(2));
        return true;
    }

    private boolean numericCondition(Node node, Set<Integer> initialized) {
        node = unwrap(node);
        if (node.type == NodeType.LOGIC_EXPR) return numericExpression(node.getFirst(), initialized) && numericExpression(node.get(2), initialized);
        return numericExpression(node, initialized);
    }

    private boolean numericStatement(Node node, Set<Integer> initialized) {
        return switch (node.type) {
            case STATEMENT -> numericStatement(node.getFirst(), initialized);
            case BLOCK -> {
                boolean ok = true;
                for (int i = 0; i < node.size(); i++) if (!node.get(i).isToken() && node.get(i).type != NodeType.EOS)
                    ok &= numericStatement(node.get(i), initialized);
                yield ok;
            }
            case VAR_STMT -> {
                boolean ok = true;
                for (int i = 0; i < node.size(); i++) if (node.get(i).type == NodeType.VAR_DECL) {
                    Node decl = node.get(i);
                    ok &= decl.size() > 2 && normalized(decl.get(2)) && numericExpression(decl.get(2), initialized);
                    initialized.add(declaredSlot(decl.getFirst()));
                }
                yield ok;
            }
            case FOR_STMT -> {
                ForParts loop = parts(node);
                boolean ok = loop.init == null || numericStatement(loop.init, initialized);
                ok &= loop.test == null || numericCondition(loop.test, initialized);
                Set<Integer> inner = new HashSet<>(initialized);
                ok &= numericStatement(loop.body, inner);
                ok &= loop.update == null || numericStatement(loop.update, inner);
                yield ok;
            }
            case WHILE_STMT -> numericCondition(node.get(2), initialized) && numericStatement(node.getLast(), new HashSet<>(initialized));
            case IF_STMT -> {
                Set<Integer> left = new HashSet<>(initialized), right = new HashSet<>(initialized);
                boolean ok = numericCondition(node.get(2), initialized) && numericStatement(node.get(4), left)
                        && (node.size() <= 5 || numericStatement(node.get(6), right));
                left.retainAll(right); initialized.addAll(left); yield ok;
            }
            case RETURN_STMT -> node.size() == 1 || numericCondition(node.get(1), initialized);
            case EXPR_LIST -> {
                boolean ok = true;
                for (int i = 0; i < node.size(); i++) if (!node.get(i).isToken()) ok &= numericStatement(node.get(i), initialized);
                yield ok;
            }
            case EXPR -> numericCondition(node, initialized);
            case BREAK_STMT, CONTINUE_STMT, EOS, TOKEN -> true;
            default -> numericExpression(node, initialized);
        };
    }

    private static boolean arithmeticAssignment(TokenType op) {
        return switch (op) {
            case EQ, PLUS_EQ, MINUS_EQ, STAR_EQ, SLASH_EQ, PERCENT_EQ, AMP_EQ, PIPE_EQ, CARET_EQ, LT_LT_EQ, GT_GT_EQ, GT_GT_GT_EQ -> true;
            default -> false;
        };
    }

    private static String operation(TokenType op) {
        return switch (op) {
            case PLUS, PLUS_EQ -> "add"; case MINUS, MINUS_EQ -> "min";
            case STAR, STAR_EQ -> "mul"; case SLASH, SLASH_EQ -> "div"; case PERCENT, PERCENT_EQ -> "mod";
            case AMP, AMP_EQ -> "bitAnd"; case PIPE, PIPE_EQ -> "bitOr"; case CARET, CARET_EQ -> "bitXor";
            case LT_LT, LT_LT_EQ -> "bitShiftLeft"; case GT_GT, GT_GT_EQ -> "bitShiftRight";
            case GT_GT_GT, GT_GT_GT_EQ -> "bitShiftRightUnsigned";
            default -> throw new Declined();
        };
    }

    private final class Emitter {
        private final MethodVisitor mv;
        private final boolean primitive;
        private final boolean fast;
        private final boolean ints;
        private record Target(Label label, int scopeDepth) { }
        private final ArrayDeque<Target> breaks = new ArrayDeque<>(), continues = new ArrayDeque<>();
        private int scopeDepth;
        private int nextLocal;
        private final int codeLocal = 1, contextLocal = 2, statementLocal = 3;
        private final int numberBase = 4;

        Emitter(ClassWriter writer, boolean primitive) {
            this(writer, primitive, false);
        }

        Emitter(ClassWriter writer, boolean primitive, boolean fast) {
            this(writer, primitive, fast, false);
        }

        Emitter(ClassWriter writer, boolean primitive, boolean fast, boolean ints) {
            this.primitive = primitive;
            this.fast = fast;
            this.ints = ints;
            nextLocal = numberBase + (primitive ? table.size() * 2 : 0);
            String method = ints ? (fast ? "fastInteger" : "integer") : fast ? "fast" : primitive ? "numeric" : "generic";
            mv = writer.visitMethod(ACC_PUBLIC, method, "(" + OP + (fast ? "[" + O : OC) + ")" + O, null, null);
        }

        void generateInteger(boolean supported) {
            if (supported) { generate(); return; }
            mv.visitCode(); mv.visitVarInsn(ALOAD, 0); mv.visitVarInsn(ALOAD, codeLocal); context();
            mv.visitMethodInsn(INVOKEVIRTUAL, NAME, fast ? "fast" : "numeric", "(" + OP + (fast ? "[" + O : OC) + ")" + O, false);
            mv.visitInsn(ARETURN); mv.visitMaxs(0, 0); mv.visitEnd();
        }

        void generateFast(boolean supported) {
            if (supported) { generate(); return; }
            mv.visitCode(); mv.visitInsn(ACONST_NULL); mv.visitInsn(ARETURN); mv.visitMaxs(0, 0); mv.visitEnd();
        }

        private void parameter(int slot) {
            if (fast) {
                int argument = 0; while (table.paramSlots[argument] != slot) argument++;
                mv.visitVarInsn(ALOAD, contextLocal); integer(argument); mv.visitInsn(AALOAD);
            } else {
                context(); mv.visitFieldInsn(GETFIELD, C, "frame", "[" + O); integer(slot); mv.visitInsn(AALOAD);
            }
        }

        private boolean integerLocal(int slot) { return ints || integerCounters.get(slot); }

        private void storeNumber(int slot) {
            if (!ints && integerLocal(slot)) mv.visitInsn(D2I);
            mv.visitVarInsn(integerLocal(slot) ? ISTORE : DSTORE, numberBase + slot * 2);
        }

        void generateNumeric(boolean supported) {
            if (supported) { generate(); return; }
            mv.visitCode(); mv.visitVarInsn(ALOAD, 0); mv.visitVarInsn(ALOAD, codeLocal); context();
            mv.visitMethodInsn(INVOKEVIRTUAL, NAME, "generic", "(" + OP + OC + ")" + O, false);
            mv.visitInsn(ARETURN); mv.visitMaxs(0, 0); mv.visitEnd();
        }

        void generate() {
            mv.visitCode(); integer(index(function.body)); mv.visitVarInsn(ISTORE, statementLocal);
            Label start = new Label(), end = new Label(), handler = new Label();
            mv.visitTryCatchBlock(start, end, handler, "java/lang/RuntimeException"); mv.visitLabel(start);
            if (primitive) {
                for (int slot = 0; slot < table.size(); slot++) {
                    if (table.kinds[slot] == SlotTable.KIND_PARAM) {
                        parameter(slot);
                        mv.visitTypeInsn(CHECKCAST, "java/lang/Number");
                        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Number", ints ? "intValue" : "doubleValue", ints ? "()I" : "()D", false);
                    } else mv.visitInsn(integerLocal(slot) ? ICONST_0 : DCONST_0);
                    mv.visitVarInsn(integerLocal(slot) ? ISTORE : DSTORE, numberBase + slot * 2);
                }
            }
            if (function.body.type == NodeType.BLOCK) {
                statement(function.body); undefined(); mv.visitInsn(ARETURN);
            } else { object(function.body); mv.visitInsn(ARETURN); }
            mv.visitLabel(end); mv.visitLabel(handler);
            int exception = temp(); mv.visitVarInsn(ASTORE, exception);
            Label ordinary = new Label(); mv.visitVarInsn(ALOAD, exception);
            mv.visitTypeInsn(INSTANCEOF, P + "$Stop"); mv.visitJumpInsn(IFEQ, ordinary); undefined(); mv.visitInsn(ARETURN); mv.visitLabel(ordinary);
            mv.visitVarInsn(ALOAD, codeLocal); mv.visitFieldInsn(GETFIELD, P, "nodes", "[" + ON);
            mv.visitVarInsn(ILOAD, statementLocal); mv.visitInsn(AALOAD); mv.visitVarInsn(ALOAD, exception);
            invoke(I, "statementError", "(" + ON + "Ljava/lang/Exception;)Ljava/lang/RuntimeException;");
            mv.visitInsn(ATHROW); mv.visitMaxs(0, 0); mv.visitEnd();
        }

        private int temp() { return nextLocal++; }
        private void context() { mv.visitVarInsn(ALOAD, contextLocal); }
        private void invoke(String owner, String name, String desc) { mv.visitMethodInsn(INVOKESTATIC, owner, name, desc, false); }
        private void integer(int value) { mv.visitLdcInsn(value); }
        private void node(Node node) {
            mv.visitVarInsn(ALOAD, codeLocal); mv.visitFieldInsn(GETFIELD, P, "nodes", "[" + ON);
            integer(index(node)); mv.visitInsn(AALOAD);
        }
        private void undefined() { mv.visitFieldInsn(GETSTATIC, T, "UNDEFINED", "Lcom/box/js/JsUndefined;"); }
        private void check() { context(); invoke(P, "check", "(" + OC + ")V"); }
        private void mark(Node node) { integer(index(node)); mv.visitVarInsn(ISTORE, statementLocal); }
        private void resetScope(Node node) {
            if (!primitive) { context(); node(node); invoke(P, "scope", "(" + OC + ON + ")V"); scopeDepth++; }
        }
        private void exitScope() {
            if (!primitive) { emitExit(); scopeDepth--; }
        }
        private void emitExit() { context(); mv.visitMethodInsn(INVOKEVIRTUAL, C, "exitScope", "()V", false); }
        private void jump(Target target) {
            for (int i = scopeDepth; i > target.scopeDepth; i--) emitExit();
            mv.visitJumpInsn(GOTO, target.label);
        }

        private void statement(Node node) {
            switch (node.type) {
                case STATEMENT -> { mark(node.getFirst()); statement(node.getFirst()); }
                case BLOCK -> {
                    resetScope(node);
                    for (int i = 0; i < node.size(); i++) if (!node.get(i).isToken() && node.get(i).type != NodeType.EOS) statement(node.get(i));
                    exitScope();
                }
                case VAR_STMT -> {
                    for (int i = 0; i < node.size(); i++) if (node.get(i).type == NodeType.VAR_DECL) {
                        Node decl = node.get(i); int slot = declaredSlot(decl.getFirst());
                        if (primitive) { number(decl.get(2)); storeNumber(slot); }
                        else {
                            context(); integer(slot);
                            if (decl.size() > 2) object(decl.get(2)); else undefined();
                            invoke(P, "declare", "(" + OC + "I" + O + ")" + O); mv.visitInsn(POP); check();
                        }
                    }
                }
                case RETURN_STMT -> {
                    if (!fast) context(); if (node.size() > 1) object(node.get(1)); else undefined();
                    if (!fast) mv.visitMethodInsn(INVOKEVIRTUAL, C, "stopAndReturn", "(" + O + ")" + O, false);
                    mv.visitInsn(ARETURN);
                }
                case IF_STMT -> {
                    Label otherwise = new Label(), after = new Label(); branch(node.get(2), otherwise, false);
                    statement(node.get(4)); mv.visitJumpInsn(GOTO, after); mv.visitLabel(otherwise);
                    if (node.size() > 5) statement(node.get(6)); mv.visitLabel(after);
                }
                case FOR_STMT -> {
                    ForParts loop = parts(node); resetScope(node); if (loop.init != null) statement(loop.init);
                    int iteration = temp(); integer(-1); mv.visitVarInsn(ISTORE, iteration);
                    Label test = new Label(), update = new Label(), after = new Label();
                    breaks.push(new Target(after, scopeDepth)); continues.push(new Target(update, scopeDepth)); mv.visitLabel(test); mark(node);
                    mv.visitIincInsn(iteration, 1);
                    if (ints && Boolean.getBoolean("box.js.integerBatchChecks")) {
                        Label checked = new Label(); mv.visitVarInsn(ILOAD, iteration); integer(63); mv.visitInsn(IAND);
                        mv.visitJumpInsn(IFNE, checked); invoke(I, "checkInterrupted", "()V"); mv.visitLabel(checked);
                    } else invoke(I, "checkInterrupted", "()V");
                    if (!fast) { context(); mv.visitVarInsn(ILOAD, iteration); mv.visitFieldInsn(PUTFIELD, C, "iteration", "I"); }
                    if (loop.test != null) branch(loop.test, after, false);
                    statement(loop.body); mv.visitLabel(update); mark(node);
                    if (loop.update != null) statement(loop.update);
                    mv.visitJumpInsn(GOTO, test); mv.visitLabel(after); breaks.pop(); continues.pop(); exitScope();
                }
                case WHILE_STMT -> {
                    resetScope(node);
                    Label test = new Label(), after = new Label(); breaks.push(new Target(after, scopeDepth)); continues.push(new Target(test, scopeDepth));
                    mv.visitLabel(test); mark(node); invoke(I, "checkInterrupted", "()V");
                    branch(node.get(2), after, false); statement(node.getLast());
                    mv.visitJumpInsn(GOTO, test); mv.visitLabel(after); breaks.pop(); continues.pop(); exitScope();
                }
                case BREAK_STMT -> { require(!breaks.isEmpty()); jump(breaks.peek()); }
                case CONTINUE_STMT -> { require(!continues.isEmpty()); jump(continues.peek()); }
                case EXPR_LIST -> {
                    for (int i = 0; i < node.size(); i++) if (!node.get(i).isToken()) discard(node.get(i));
                }
                case EOS, TOKEN -> { }
                default -> discard(node);
            }
        }

        private void discard(Node node) {
            if (primitive && primitiveStatements) {
                if (unwrap(node).type == NodeType.LOGIC_EXPR) { condition(node); mv.visitInsn(POP); }
                else { number(node); mv.visitInsn(ints ? POP : POP2); }
            } else { object(node); mv.visitInsn(POP); }
        }

        private void literal(Node node) {
            Integer literal = literals.get(node);
            if (literal == null) { literal = constants.size(); constants.add(Interpreter.eval(node, function.declaredContext)); literals.put(node, literal); }
            mv.visitVarInsn(ALOAD, codeLocal); mv.visitFieldInsn(GETFIELD, P, "constants", "[" + O); integer(literal); mv.visitInsn(AALOAD);
        }

        private void interpreted(Node node) { node(node); context(); invoke(I, "eval", "(" + ON + OC + ")" + O); check(); }
        private void read(Node node) { context(); integer(node.slot); node(node); invoke(P, "read", "(" + OC + "I" + ON + ")" + O); check(); }
        private void write(Node node, int value) {
            context(); integer(node.slot); mv.visitVarInsn(ALOAD, value); node(node);
            invoke(P, "assign", "(" + OC + "I" + O + ON + ")" + O); check();
        }

        private void object(Node source) {
            Node node = unwrap(source);
            if (primitive) {
                if (node.type == NodeType.MATH_PRE_EXPR && node.getFirst().token.type == TokenType.PLUS) {
                    object(node.get(1));
                } else if (node.type == NodeType.LOGIC_TERN_EXPR) {
                    Label right = new Label(), after = new Label(); branch(node.getFirst(), right, false);
                    object(node.get(2)); mv.visitJumpInsn(GOTO, after); mv.visitLabel(right); object(node.get(4)); mv.visitLabel(after);
                } else if (node.type == NodeType.REF_EXPR && table.kinds[node.slot] == SlotTable.KIND_PARAM) {
                    parameter(node.slot);
                } else if (node.type == NodeType.LOGIC_EXPR) {
                    condition(node); invoke("java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;");
                } else {
                    number(node);
                    if (ints) invoke("java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;");
                    else invoke(T, "narrow", "(D)Ljava/lang/Number;");
                }
                return;
            }
            switch (node.type) {
                case REF_EXPR -> { if (node.slot >= 0) read(node); else interpreted(node); }
                case LIT_EXPR -> { if (node.getFirst().isToken()) literal(node); else interpreted(node); }
                case MATH_ADD_EXPR, MATH_MUL_EXPR, LOGIC_BIT_EXPR -> {
                    object(node.get(0)); object(node.get(2)); context();
                    invoke(T, operation(node.get(1).token.type), "(" + O + O + OC + ")" + O); check();
                }
                case LOGIC_EXPR -> {
                    object(node.get(0)); object(node.get(2)); integer(node.get(1).token.type.ordinal()); context();
                    invoke(P, "compare", "(" + O + O + "I" + OC + ")" + O); check();
                }
                case ASSIGN_EXPR -> {
                    Node lhs = unwrap(node.getFirst()); TokenType op = node.get(1).token.type;
                    if (lhs.type != NodeType.REF_EXPR || lhs.slot < 0 || !arithmeticAssignment(op)) { interpreted(node); break; }
                    if (op != TokenType.EQ) read(lhs);
                    object(node.get(2));
                    if (op != TokenType.EQ) { context(); invoke(T, operation(op), "(" + O + O + OC + ")" + O); check(); }
                    int value = temp(); mv.visitVarInsn(ASTORE, value); write(lhs, value);
                }
                case MATH_POST_EXPR, MATH_PRE_EXPR -> {
                    boolean post = node.type == NodeType.MATH_POST_EXPR;
                    TokenType op = node.get(post ? 1 : 0).token.type; Node ref = unwrap(node.get(post ? 0 : 1));
                    if ((op != TokenType.PLUS_PLUS && op != TokenType.MINUS_MINUS) || ref.type != NodeType.REF_EXPR || ref.slot < 0) { interpreted(node); break; }
                    read(ref); int old = temp(); mv.visitVarInsn(ASTORE, old); mv.visitVarInsn(ALOAD, old);
                    if (post) {
                        context(); invoke(T, "toNumeric", "(" + O + OC + ")" + O); check();
                        mv.visitVarInsn(ASTORE, old); mv.visitVarInsn(ALOAD, old);
                    }
                    integer(op == TokenType.PLUS_PLUS ? 1 : 0); context(); invoke(T, "incDec", "(" + O + "Z" + OC + ")" + O); check();
                    int value = temp(); mv.visitVarInsn(ASTORE, value); write(ref, value);
                    if (post) { mv.visitInsn(POP); mv.visitVarInsn(ALOAD, old); }
                }
                case FN_CALL_EXPR -> call(node);
                case EXPR_LIST -> {
                    boolean any = false;
                    for (int i = 0; i < node.size(); i++) if (!node.get(i).isToken()) {
                        if (any) mv.visitInsn(POP); object(node.get(i)); any = true;
                    }
                    if (!any) undefined();
                }
                default -> interpreted(node);
            }
        }

        private void call(Node node) {
            if (node.size() != 4 || node.get(1).token.type != TokenType.L_PAREN || optional(node.getFirst())) { interpreted(node); return; }
            Node arguments = node.get(2); int count = arguments.size();
            if (count > javaCallArity) { interpreted(node); return; }
            for (int i = 0; i < count; i++) if (arguments.get(i).getFirst().isToken()) { interpreted(node); return; }
            node(node.getFirst()); context(); invoke("com/box/js/PropertyAccess", "getCallable", "(" + ON + OC + ")" + O); check();
            int callable = temp(), receiver = temp(); mv.visitVarInsn(ASTORE, callable);
            context(); mv.visitFieldInsn(GETFIELD, C, "callReceiver", O); mv.visitVarInsn(ASTORE, receiver);
            mv.visitVarInsn(ALOAD, callable); node(node.getFirst()); invoke(P, "validateCallable", "(" + O + ON + ")V");
            mv.visitVarInsn(ALOAD, codeLocal); context(); mv.visitVarInsn(ALOAD, callable); mv.visitVarInsn(ALOAD, receiver);
            for (int i = 0; i < count; i++) object(arguments.get(i).getFirst());
            mv.visitInvokeDynamicInsn("javaCall", "(" + OP + OC + O.repeat(count + 2) + ")" + O, BOOTSTRAP, index(node.getFirst())); check();
        }

        private boolean optional(Node node) {
            if (node.token.type == TokenType.QUES_DOT) return true;
            for (int i = 0; i < node.size(); i++) if (optional(node.get(i))) return true;
            return false;
        }

        private void condition(Node source) {
            Node node = unwrap(source);
            if (!primitive) { object(node); invoke(T, "isTruthy", "(" + O + ")Z"); return; }
            if (node.type != NodeType.LOGIC_EXPR) {
                number(node); if (ints) return; invoke(P, "numberTruthy", "(D)Z"); return;
            }
            Label yes = new Label(), after = new Label(); branch(node, yes, true);
            integer(0); mv.visitJumpInsn(GOTO, after); mv.visitLabel(yes); integer(1); mv.visitLabel(after);
        }

        private void branch(Node source, Label target, boolean whenTrue) {
            Node node = unwrap(source);
            if (!primitive || node.type != NodeType.LOGIC_EXPR) {
                condition(node); mv.visitJumpInsn(whenTrue ? IFNE : IFEQ, target); return;
            }
            boolean integerComparison = ints || (integerOperand(node.getFirst()) && integerOperand(node.get(2)));
            if (integerComparison && !ints) { intOperand(node.getFirst()); intOperand(node.get(2)); }
            else { number(node.getFirst()); number(node.get(2)); }
            TokenType op = node.get(1).token.type;
            boolean highNaN = op == TokenType.LT || op == TokenType.LT_EQ;
            if (!integerComparison) mv.visitInsn(highNaN ? DCMPG : DCMPL);
            int jump = switch (op) {
                case LT -> IFLT; case LT_EQ -> IFLE; case GT -> IFGT; case GT_EQ -> IFGE;
                case EQ_EQ, EQ_EQ_EQ -> IFEQ; case NOT_EQ, NOT_EQ_EQ -> IFNE;
                default -> throw new Declined();
            };
            if (integerComparison) jump = switch (jump) {
                case IFLT -> IF_ICMPLT; case IFLE -> IF_ICMPLE; case IFGT -> IF_ICMPGT; case IFGE -> IF_ICMPGE;
                case IFEQ -> IF_ICMPEQ; case IFNE -> IF_ICMPNE; default -> throw new Declined();
            };
            // Each JVM conditional opcode is paired with its opposite.
            if (!whenTrue) jump = ((jump - IFEQ) ^ 1) + IFEQ;
            mv.visitJumpInsn(jump, target);
        }

        private boolean integerOperand(Node source) {
            Node node = unwrap(source);
            if (node.type == NodeType.REF_EXPR) return integerLocal(node.slot);
            Double value = constantNumber(node);
            return value != null && value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE && value == Math.rint(value);
        }

        private void intOperand(Node source) {
            Node node = unwrap(source);
            if (node.type == NodeType.REF_EXPR) mv.visitVarInsn(ILOAD, numberBase + node.slot * 2);
            else integer(constantNumber(node).intValue());
        }

        private void number(Node source) {
            Node node = unwrap(source);
            Double constant = constantNumber(node);
            if (constant != null) {
                if (ints) integer(Terms.toInt32(constant)); else mv.visitLdcInsn(constant);
                return;
            }
            switch (node.type) {
                case LIT_EXPR -> {
                    double value = ((Number) Interpreter.eval(node, function.declaredContext)).doubleValue();
                    if (ints) integer(Terms.toInt32(value)); else mv.visitLdcInsn(value);
                }
                case REF_EXPR -> {
                    mv.visitVarInsn(integerLocal(node.slot) ? ILOAD : DLOAD, numberBase + node.slot * 2);
                    if (!ints && integerLocal(node.slot)) mv.visitInsn(I2D);
                }
                case MATH_ADD_EXPR, MATH_MUL_EXPR, LOGIC_BIT_EXPR -> {
                    number(node.getFirst()); number(node.get(2)); binary(node.get(1).token.type);
                }
                case ASSIGN_EXPR -> {
                    Node ref = unwrap(node.getFirst()); TokenType op = node.get(1).token.type;
                    if (op != TokenType.EQ) number(ref);
                    number(node.get(2)); if (op != TokenType.EQ) binary(op);
                    mv.visitInsn(ints ? DUP : DUP2); storeNumber(ref.slot);
                }
                case MATH_PRE_EXPR, MATH_POST_EXPR -> {
                    boolean post = node.type == NodeType.MATH_POST_EXPR; TokenType op = node.get(post ? 1 : 0).token.type;
                    Node operand = unwrap(node.get(post ? 0 : 1)); number(operand);
                    if (op == TokenType.MINUS) mv.visitInsn(ints ? INEG : DNEG);
                    else if (op == TokenType.PLUS_PLUS || op == TokenType.MINUS_MINUS) {
                        if (integerLocal(operand.slot)) {
                            if (!post) mv.visitInsn(ints ? POP : POP2);
                            mv.visitIincInsn(numberBase + operand.slot * 2, op == TokenType.PLUS_PLUS ? 1 : -1);
                            if (!post) {
                                mv.visitVarInsn(ILOAD, numberBase + operand.slot * 2);
                                if (!ints) mv.visitInsn(I2D);
                            }
                        } else {
                            if (post) mv.visitInsn(DUP2); mv.visitInsn(DCONST_1); mv.visitInsn(op == TokenType.PLUS_PLUS ? DADD : DSUB);
                            if (!post) mv.visitInsn(DUP2); mv.visitVarInsn(DSTORE, numberBase + operand.slot * 2);
                        }
                    }
                }
                case LOGIC_TERN_EXPR -> {
                    Label right = new Label(), after = new Label(); branch(node.getFirst(), right, false);
                    number(node.get(2)); mv.visitJumpInsn(GOTO, after); mv.visitLabel(right); number(node.get(4)); mv.visitLabel(after);
                }
                default -> throw new Declined();
            }
        }

        private void binary(TokenType token) {
            String op = operation(token);
            if (ints) {
                mv.visitInsn(switch (op) {
                    case "add" -> IADD; case "min" -> ISUB; case "mul" -> IMUL; case "div" -> IDIV; case "mod" -> IREM;
                    case "bitAnd" -> IAND; case "bitOr" -> IOR; case "bitXor" -> IXOR;
                    case "bitShiftLeft" -> ISHL; case "bitShiftRight" -> ISHR; case "bitShiftRightUnsigned" -> IUSHR;
                    default -> throw new Declined();
                });
                return;
            }
            int instruction = switch (op) {
                case "add" -> DADD; case "min" -> DSUB; case "mul" -> DMUL; case "div" -> DDIV; case "mod" -> DREM;
                default -> -1;
            };
            if (instruction >= 0) { mv.visitInsn(instruction); return; }
            int right = nextLocal; nextLocal += 2; mv.visitVarInsn(DSTORE, right);
            invoke(T, "toInt32", "(D)I"); mv.visitVarInsn(DLOAD, right); invoke(T, "toInt32", "(D)I");
            mv.visitInsn(switch (op) {
                case "bitAnd" -> IAND; case "bitOr" -> IOR; case "bitXor" -> IXOR;
                case "bitShiftLeft" -> ISHL; case "bitShiftRight" -> ISHR; case "bitShiftRightUnsigned" -> IUSHR;
                default -> throw new Declined();
            });
            if (op.equals("bitShiftRightUnsigned")) { mv.visitInsn(I2L); mv.visitLdcInsn(0xffffffffL); mv.visitInsn(LAND); mv.visitInsn(L2D); }
            else mv.visitInsn(I2D);
        }
    }
}
