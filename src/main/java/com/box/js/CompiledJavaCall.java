package com.box.js;

import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.MutableCallSite;
import java.util.Arrays;

/** Bounded per-bytecode-site linking. Cached targets never capture a host instance. */
final class CompiledJavaCall extends MutableCallSite {
    static final int MAX_ARITY = 6;
    private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();
    private final int nodeIndex;
    private int links;

    private CompiledJavaCall(MethodType type, int nodeIndex) throws ReflectiveOperationException {
        super(type);
        this.nodeIndex = nodeIndex;
        MethodHandle fallback = LOOKUP.findVirtual(CompiledJavaCall.class, "fallback",
                MethodType.methodType(Object.class, Object[].class)).bindTo(this);
        fallback = fallback.asCollector(Object[].class, type.parameterCount()).asType(type);
        int arity = type.parameterCount() - 4;
        if (arity <= 2) {
            setTarget(fallback);
            return;
        }
        // Non-native callables, object arguments, varargs and arrays use the
        // ordinary one-array boundary without repeated native-link attempts.
        MethodHandle generic = LOOKUP.findVirtual(CompiledJavaCall.class, "invokeGeneric",
                MethodType.methodType(Object.class, CompiledCode.class, CoreContext.class, Object.class, Object.class, Object[].class))
                .bindTo(this).asCollector(Object[].class, arity).asType(type);
        MethodHandle nativeCall = LOOKUP.findStatic(CompiledJavaCall.class, "linkable" + arity,
                type.changeReturnType(boolean.class));
        setTarget(MethodHandles.guardWithTest(nativeCall, fallback, generic));
    }

    public static CallSite bootstrap(MethodHandles.Lookup caller, String name, MethodType type, int nodeIndex)
            throws ReflectiveOperationException {
        return new CompiledJavaCall(type, nodeIndex);
    }

    private Object fallback(Object[] values) throws Throwable {
        CompiledCode code = (CompiledCode) values[0];
        CoreContext context = (CoreContext) values[1];
        Object callable = values[2], receiver = values[3];
        Object[] args = Arrays.copyOfRange(values, 4, values.length);
        MethodHandle linked = link(context, callable, args);
        if (linked != null) return linked.invokeWithArguments(values);
        return Interpreter.invokeEvaluatedCallable(callable, receiver, args, false, code.nodes[nodeIndex], context);
    }

    private Object invokeGeneric(CompiledCode code, CoreContext context, Object callable, Object receiver, Object[] args) {
        return Interpreter.invokeEvaluatedCallable(callable, receiver, args, false, code.nodes[nodeIndex], context);
    }

    private synchronized MethodHandle link(CoreContext context, Object callable, Object[] args)
            throws ReflectiveOperationException {
        // Only link the default bridge. JS functions, custom bridges, varargs and
        // content-dependent array conversions keep the common interpreter boundary.
        if (links < 4 && context.root.listener == null && context.root.interceptor == null
                && context.root.pointFactory == null) {
            MethodHandle target = JavaUtils.linkNative(callable, args.clone());
            if (target != null) {
                int shape = shape(args);
                MethodHandle guard = LOOKUP.findStatic(CompiledJavaCall.class, "guard" + args.length,
                        type().changeReturnType(boolean.class).insertParameterTypes(0, Object.class, int.class));
                guard = MethodHandles.insertArguments(guard, 0, callable, shape);
                target = MethodHandles.dropArguments(target, 0, CompiledCode.class, CoreContext.class, Object.class);
                setTarget(MethodHandles.guardWithTest(guard, target, getTarget()));
                links++;
                MutableCallSite.syncAll(new MutableCallSite[]{this});
                return target;
            }
        }
        return null;
    }

    static int tag(Object value) {
        if (value == null) return 0;
        if (value instanceof Integer) return 1;
        if (value instanceof Long) return 2;
        if (value instanceof Double) return 3;
        if (value instanceof String) return 4;
        if (value instanceof Boolean) return 5;
        return -1;
    }

    private static int shape(Object[] args) {
        int shape = 0;
        for (int i = 0; i < args.length; i++) shape |= tag(args[i]) << (i * 4);
        return shape;
    }

    private static boolean base(Object expected, CoreContext context, Object callable) {
        return expected == callable && context.root.listener == null
                && context.root.interceptor == null && context.root.pointFactory == null;
    }

    private static boolean guard0(Object expected, int shape, CompiledCode code, CoreContext context,
                                  Object callable, Object receiver) {
        return base(expected, context, callable);
    }

    private static boolean guard1(Object expected, int shape, CompiledCode code, CoreContext context,
                                  Object callable, Object receiver, Object a) {
        return base(expected, context, callable) && tag(a) == shape;
    }

    private static boolean guard2(Object expected, int shape, CompiledCode code, CoreContext context,
                                  Object callable, Object receiver, Object a, Object b) {
        return base(expected, context, callable) && tag(a) >= 0 && tag(b) >= 0
                && (tag(a) | (tag(b) << 4)) == shape;
    }

    private static boolean matches(int shape, int argument, Object value) {
        int tag = tag(value);
        return tag >= 0 && tag == ((shape >>> (argument * 4)) & 15);
    }

    private static boolean linkable3(CompiledCode code, CoreContext context, Object callable, Object receiver,
                                    Object a, Object b, Object c) {
        return JavaUtils.isLinkableNative(callable, 3) && tag(a) >= 0 && tag(b) >= 0 && tag(c) >= 0;
    }

    private static boolean linkable4(CompiledCode code, CoreContext context, Object callable, Object receiver,
                                    Object a, Object b, Object c, Object d) {
        return JavaUtils.isLinkableNative(callable, 4) && tag(a) >= 0 && tag(b) >= 0 && tag(c) >= 0 && tag(d) >= 0;
    }

    private static boolean linkable5(CompiledCode code, CoreContext context, Object callable, Object receiver,
                                    Object a, Object b, Object c, Object d, Object e) {
        return JavaUtils.isLinkableNative(callable, 5) && tag(a) >= 0 && tag(b) >= 0 && tag(c) >= 0 && tag(d) >= 0 && tag(e) >= 0;
    }

    private static boolean linkable6(CompiledCode code, CoreContext context, Object callable, Object receiver,
                                    Object a, Object b, Object c, Object d, Object e, Object f) {
        return JavaUtils.isLinkableNative(callable, 6) && tag(a) >= 0 && tag(b) >= 0 && tag(c) >= 0 && tag(d) >= 0 && tag(e) >= 0 && tag(f) >= 0;
    }

    private static boolean guard3(Object expected, int shape, CompiledCode code, CoreContext context,
                                  Object callable, Object receiver, Object a, Object b, Object c) {
        return base(expected, context, callable)
                && matches(shape, 0, a) && matches(shape, 1, b) && matches(shape, 2, c);
    }

    private static boolean guard4(Object expected, int shape, CompiledCode code, CoreContext context,
                                  Object callable, Object receiver, Object a, Object b, Object c, Object d) {
        return base(expected, context, callable)
                && matches(shape, 0, a) && matches(shape, 1, b) && matches(shape, 2, c) && matches(shape, 3, d);
    }

    private static boolean guard5(Object expected, int shape, CompiledCode code, CoreContext context,
                                  Object callable, Object receiver, Object a, Object b, Object c, Object d, Object e) {
        return base(expected, context, callable)
                && matches(shape, 0, a) && matches(shape, 1, b) && matches(shape, 2, c)
                && matches(shape, 3, d) && matches(shape, 4, e);
    }

    private static boolean guard6(Object expected, int shape, CompiledCode code, CoreContext context,
                                  Object callable, Object receiver, Object a, Object b, Object c, Object d, Object e, Object f) {
        return base(expected, context, callable)
                && matches(shape, 0, a) && matches(shape, 1, b) && matches(shape, 2, c)
                && matches(shape, 3, d) && matches(shape, 4, e) && matches(shape, 5, f);
    }
}
