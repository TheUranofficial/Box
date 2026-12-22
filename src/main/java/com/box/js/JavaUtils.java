/*
 * The MIT License
 *
 * Copyright 2024 Karate Labs Inc.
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

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

import java.lang.reflect.*;
import java.util.*;

public class JavaUtils {

    static String jsTypeName(Class<?> clazz) {
        if (clazz == null) return "Object";
        if (Map.class.isAssignableFrom(clazz)) return "Object";
        if (List.class.isAssignableFrom(clazz)) return "Array";
        if (clazz.isArray()) return "Array";
        if (clazz == String.class) return "String";
        if (Number.class.isAssignableFrom(clazz) || clazz == int.class
                || clazz == double.class || clazz == long.class
                || clazz == float.class || clazz == short.class
                || clazz == byte.class) return "Number";
        if (clazz == Boolean.class || clazz == boolean.class) return "Boolean";
        if (clazz == Character.class || clazz == char.class) return "String";
        if (Set.class.isAssignableFrom(clazz)) return "Set";
        return clazz.getSimpleName();
    }

    private static final class MatchedConstructor {
        final Constructor<?> constructor;
        final Object[] args;

        MatchedConstructor(Constructor<?> constructor, Object[] args) {
            this.constructor = constructor;
            this.args = args;
        }
    }

    private static final class MatchedMethod {
        final MethodPlan plan;
        final Object[] args;

        MatchedMethod(MethodPlan plan, Object[] args) {
            this.plan = plan;
            this.args = args;
        }
    }

    static Object construct(Class<?> clazz, Object[] args) {
        MatchedConstructor matched = findConstructor(clazz, args);
        try {
            return matched.constructor.newInstance(matched.args);
        } catch (InvocationTargetException e) {
            // a throwing constructor body is the Java code's own error, not a
            // construction failure — surface it exactly as invokeStatic does
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(cause == null ? e.getMessage() : cause.getMessage(), cause);
        } catch (IllegalArgumentException e) {
            throw noMatchingConstructor(clazz, args);
        } catch (ReflectiveOperationException e) {
            throw JsErrorException.typeError(jsTypeName(clazz) + " is not a constructor");
        }
    }

    private static JsErrorException noMatchingConstructor(Class<?> clazz, Object[] args) {
        StringBuilder sb = new StringBuilder();
        for (Object arg : args) {
            if (!sb.isEmpty()) sb.append(", ");
            sb.append(arg == null ? "null" : jsTypeName(arg.getClass()));
        }
        return JsErrorException.typeError(jsTypeName(clazz) + " has no constructor matching (" + sb + ")");
    }

    static Object invokeStatic(Class<?> clazz, String name, Object[] args) {
        MatchedMethod matched = findMatchedMethod(clazz, name, args);
        if (matched == null) {
            throw JsErrorException.typeError("." + name + " is not a function (called on " + jsTypeName(clazz) + ")");
        }
        try {
            return invoke(null, matched.plan, matched.args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(cause == null ? e.getMessage() : cause.getMessage(), cause);
        } catch (IllegalAccessException e) {
            throw JsErrorException.typeError("." + name + " is not accessible (on " + jsTypeName(clazz) + ")");
        }
    }

    static Object invoke(Object object, String name, Object[] args) {
        MatchedMethod matched = findMatchedMethod(object.getClass(), name, args);
        if (matched == null) {
            throw JsErrorException.typeError("." + name + " is not a function (called on " + jsTypeName(object.getClass()) + ")");
        }
        try {
            return invoke(object, matched.plan, matched.args);
        } catch (InvocationTargetException e) {
            // Unwrap so the underlying Java exception (and its message) reaches the caller
            // and can become a JS-catchable JsError at the host-function boundary.
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(cause == null ? e.getMessage() : cause.getMessage(), cause);
        } catch (IllegalAccessException e) {
            throw JsErrorException.typeError("." + name + " is not accessible (on " + jsTypeName(object.getClass()) + ")");
        }
    }

    static Object getStatic(Class<?> clazz, String name) {
        try {
            Field field = clazz.getField(name);
            return field.get(null);
        } catch (Exception e) {
            if (clazz != null) {
                // Try getter method first (e.g., Base64.encoder -> Base64.getEncoder())
                Method getter = findStaticGetter(clazz, name);
                if (getter != null) {
                    try {
                        return getter.invoke(null, EMPTY);
                    } catch (Exception ex) {
                        throw JsErrorException.typeError("." + name + " is not a function (called on " + jsTypeName(clazz) + ")");
                    }
                }
                // Fall back to method reference
                for (Method m : clazz.getMethods()) {
                    if (m.getName().equals(name)) {
                        JavaType jc = new JavaType(clazz);
                        return jc.getMethod(name);
                    }
                }
                // Static nested class / enum: e.g. Foo.Bar where Bar is a member type
                for (Class<?> nested : clazz.getClasses()) {
                    if (nested.getSimpleName().equals(name)) {
                        return new JavaType(nested);
                    }
                }
            }
            throw JsErrorException.typeError("." + name + " is not a property (on " + jsTypeName(clazz) + ")");
        }
    }

    private static Method findStaticGetter(Class<?> clazz, String name) {
        String getterSuffix = name.substring(0, 1).toUpperCase() + name.substring(1);
        Method method = findStaticMethod(clazz, "get" + getterSuffix);
        if (method == null) {
            method = findStaticMethod(clazz, "is" + getterSuffix);
        }
        return method;
    }

    private static Method findStaticMethod(Class<?> clazz, String name) {
        for (Method method : clazz.getMethods()) {
            if (method.getName().equals(name) && Modifier.isStatic(method.getModifiers())
                    && method.getParameterCount() == 0) {
                return method;
            }
        }
        return null;
    }

    static void setStatic(Class<?> clazz, String name, Object value) {
        try {
            Field field = clazz.getField(name);
            field.set(null, value);
        } catch (Exception e) {
            throw JsErrorException.typeError("cannot set ." + name + " (on " + jsTypeName(clazz) + ")");
        }
    }

    /**
     * Returned by {@link #getOrNotFound} when a Java object has no member of that name — the
     * <em>expected</em> outcome of a JS property read that misses, which is why it is a value
     * and not an exception. Never escapes into JS: the one caller
     * ({@code PropertyAccess.accessViaBridge}) turns it into {@code undefined}.
     */
    static final Object NOT_FOUND = new Object();

    /** A member that is a method, not a getter or field — resolved to a callable on read. */
    private static final Object METHOD_MARKER = new Object();

    /**
     * Per-class resolution of a property name to the getter / field / method that serves it,
     * or {@link #NOT_FOUND}. Every entry here — the misses above all — used to be recomputed on
     * every read, and computing one costs up to three {@code Class.getMethods()} array copies
     * and two JDK reflection exceptions. A miss is not exceptional: JS reads absent properties
     * constantly ({@code box.properties['x'] || 'default'}), and a Map key that is not in the
     * Map arrives here too.
     * <p>
     * {@link ClassValue} rather than a static Map so an unloaded class takes its entry with it.
     * Keyed by concrete class, so a class redefined at runtime keeps its old resolution — Box
     * is not a hot-swap host, and the alternative is paying the lookup forever.
     */
    private static final ClassValue<Map<String, Object>> MEMBERS = new ClassValue<>() {
        @Override
        protected Map<String, Object> computeValue(Class<?> type) {
            return new java.util.concurrent.ConcurrentHashMap<>();
        }
    };

    /**
     * A pathological script — {@code pojo[key]} over unbounded generated keys — would otherwise
     * grow the negative cache without limit. Past this, resolution still works, it just is not
     * remembered.
     */
    private static final int MEMBERS_LIMIT = 1024;

    private static Object resolveMember(Class<?> clazz, String name) {
        Map<String, Object> cache = MEMBERS.get(clazz);
        Object found = cache.get(name);
        if (found != null) {
            return found;
        }
        Object resolved = lookupMember(clazz, name);
        if (cache.size() < MEMBERS_LIMIT) {
            cache.put(name, resolved);
        }
        return resolved;
    }

    private static Object lookupMember(Class<?> clazz, String name) {
        Method getter = findGetter(clazz, name);
        if (getter != null) {
            return getter;
        }
        try {
            return clazz.getField(name);
        } catch (Exception e) {
            // no public field of that name — fall through to the method scan
        }
        for (Method m : clazz.getMethods()) {
            if (m.getName().equals(name)) {
                return METHOD_MARKER;
            }
        }
        return NOT_FOUND;
    }

    static Object get(Object object, String name) {
        Object result = getOrNotFound(object, name);
        if (result == NOT_FOUND) {
            throw JsErrorException.typeError("no instance property: " + name);
        }
        return result;
    }

    /**
     * {@link #get} for callers that treat "no such property" as an ordinary answer rather than
     * an error — the JS bridge, which turns it into {@code undefined}. Building a TypeError for
     * that, stack trace and all, was pure cost on a path that discards it. A getter that throws
     * still raises, because that is a real failure.
     */
    static Object getOrNotFound(Object object, String name) {
        Object member = resolveMember(object.getClass(), name);
        if (member == NOT_FOUND) {
            return NOT_FOUND;
        }
        if (member == METHOD_MARKER) {
            return new JavaObject(object).getMethod(name);
        }
        try {
            if (member instanceof Field field) {
                return field.get(object);
            }
            return ((Method) member).invoke(object, EMPTY);
        } catch (Exception e) {
            throw JsErrorException.typeError("cannot get ." + name + " (on " + jsTypeName(object.getClass()) + ")");
        }
    }

    static void set(Object object, String name, Object value) {
        String setterName = "set" + name.substring(0, 1).toUpperCase() + name.substring(1);
        Object[] args = new Object[]{value};
        try {
            MatchedMethod matched = findMatchedMethod(object.getClass(), setterName, args);
            if (matched == null) {
                throw new RuntimeException("no such method: " + setterName);
            }
            matched.plan.method.invoke(object, matched.args);
        } catch (Exception e) {
            throw JsErrorException.typeError("cannot set ." + name + " (on " + jsTypeName(object.getClass()) + ")");
        }
    }

    //==================================================================================================================
    //
    static final Object[] EMPTY = new Object[0];

    private static Class<?>[] paramTypes(Object[] args) {
        Class<?>[] paramTypes = new Class[args.length];
        for (int i = 0; i < args.length; i++) {
            Object arg = args[i];
            paramTypes[i] = arg == null ? Object.class : arg.getClass();
        }
        return paramTypes;
    }

    private static Object invoke(Object object, MethodPlan plan, Object[] args) throws InvocationTargetException, IllegalAccessException {
        Class<?>[] paramTypes = plan.parameterTypes;
        if (plan.varArgs) {
            int fixedCount = paramTypes.length - 1;
            Class<?> varArgArrayType = paramTypes[fixedCount];
            // if caller already passed the correct array type, use standard invocation
            if (args.length == paramTypes.length && args[fixedCount] != null
                    && varArgArrayType.isAssignableFrom(args[fixedCount].getClass())) {
                return plan.invokePrepared(object, args);
            }
            // pack individual args into varargs array
            Object[] invokeArgs = new Object[paramTypes.length];
            for (int i = 0; i < fixedCount; i++) {
                invokeArgs[i] = args[i];
            }
            Class<?> componentType = varArgArrayType.getComponentType();
            int varArgCount = Math.max(0, args.length - fixedCount);
            Object varArgArray = Array.newInstance(componentType, varArgCount);
            for (int i = 0; i < varArgCount; i++) {
                Array.set(varArgArray, i, args[fixedCount + i]);
            }
            invokeArgs[fixedCount] = varArgArray;
            return plan.invokePrepared(object, invokeArgs);
        }
        if (paramTypes.length > 0 && paramTypes[paramTypes.length - 1].equals(Object[].class)) {
            List<Object> argsList = new ArrayList<>();
            for (int i = 0; i < (paramTypes.length - 1); i++) {
                argsList.add(args[i]);
            }
            List<Object> lastArg = new ArrayList<>();
            for (int i = paramTypes.length - 1; i < args.length; i++) {
                lastArg.add(args[i]);
            }
            argsList.add(lastArg.toArray());
            return plan.invokePrepared(object, argsList.toArray());
        } else {
            return plan.invokePrepared(object, args);
        }
    }

    private static Method findGetter(Class<?> clazz, String name) {
        if (name.isEmpty()) {
            return null;
        }
        String getterSuffix = name.substring(0, 1).toUpperCase() + name.substring(1);
        Method method = findMethod(clazz, "get" + getterSuffix, EMPTY);
        if (method == null) {
            method = findMethod(clazz, "is" + getterSuffix, EMPTY);
        }
        return method;
    }

    private static MatchedConstructor findConstructor(Class<?> clazz, Object[] args) {
        if (clazz.isInterface() || java.lang.reflect.Modifier.isAbstract(clazz.getModifiers())
                || clazz.getConstructors().length == 0) {
            throw JsErrorException.typeError(jsTypeName(clazz) + " is not a constructor");
        }
        try {
            return new MatchedConstructor(clazz.getConstructor(paramTypes(args)), args);
        } catch (Exception e) {
            Constructor<?>[] constructors = clazz.getConstructors();
            for (Constructor<?> constructor : constructors) {
                Object[] converted = match(constructor.getParameterTypes(), args, false);
                if (converted != null) {
                    return new MatchedConstructor(constructor, converted);
                }
            }
            for (Constructor<?> constructor : constructors) {
                Object[] converted = match(constructor.getParameterTypes(), args, true);
                if (converted != null) {
                    return new MatchedConstructor(constructor, converted);
                }
            }
        }
        throw noMatchingConstructor(clazz, args);
    }

    /**
     * Public method groups belong to the target class, rather than argument classes
     * observed at runtime. ClassValue allows plugin classes to unload and the cache
     * cannot grow with arbitrary argument types or missing method names.
     */
    private static final ClassValue<Map<String, MethodPlan[]>> METHODS = new ClassValue<>() {
        @Override
        protected Map<String, MethodPlan[]> computeValue(Class<?> type) {
            Map<String, List<MethodPlan>> groups = new HashMap<>();
            for (Method original : type.getMethods()) {
                Method method;
                try {
                    // Preserve Class.getMethod's covariant-return/bridge selection.
                    method = type.getMethod(original.getName(), original.getParameterTypes());
                } catch (NoSuchMethodException e) {
                    method = original;
                }
                Class<?> declaringClass = method.getDeclaringClass();
                if (!Modifier.isPublic(declaringClass.getModifiers()) || isModuleRestricted(declaringClass)) {
                    Method accessible = findAccessibleMethod(type, method.getName(), method.getParameterTypes());
                    if (accessible != null) {
                        method = accessible;
                    }
                }
                groups.computeIfAbsent(original.getName(), key -> new ArrayList<>()).add(new MethodPlan(method));
            }
            Map<String, MethodPlan[]> result = new HashMap<>();
            groups.forEach((name, methods) -> result.put(name, methods.toArray(MethodPlan[]::new)));
            return Collections.unmodifiableMap(result);
        }
    };

    private static final class MethodPlan {
        final Method method;
        final Class<?>[] parameterTypes;
        final boolean varArgs;
        final boolean primitiveParameters;
        final MethodHandle invoker;

        MethodPlan(Method method) {
            this.method = method;
            this.parameterTypes = method.getParameterTypes();
            this.varArgs = method.isVarArgs();
            boolean primitive = false;
            for (Class<?> parameter : parameterTypes) primitive |= parameter.isPrimitive();
            this.primitiveParameters = primitive;
            MethodHandle handle;
            try {
                handle = MethodHandles.publicLookup().unreflect(method).asFixedArity();
                if (Modifier.isStatic(method.getModifiers())) {
                    handle = MethodHandles.dropArguments(handle, 0, Object.class);
                }
                handle = handle.asSpreader(Object[].class, parameterTypes.length)
                        .asType(MethodType.methodType(Object.class, Object.class, Object[].class));
            } catch (IllegalAccessException | RuntimeException e) {
                // Caller-sensitive or inaccessible members keep reflection's access checks.
                handle = null;
            }
            this.invoker = handle;
        }

        Object invokePrepared(Object receiver, Object[] args) throws InvocationTargetException, IllegalAccessException {
            if (invoker == null) return method.invoke(receiver, args);
            if (primitiveParameters) {
                for (int i = 0; i < args.length; i++) {
                    if (args[i] == null && parameterTypes[i].isPrimitive()) {
                        return method.invoke(receiver, args);
                    }
                }
            }
            try {
                return (Object) invoker.invokeExact(receiver, args);
            } catch (Throwable cause) {
                throw new InvocationTargetException(cause);
            }
        }

        boolean exact(Object[] args) {
            if (parameterTypes.length != args.length) return false;
            for (int i = 0; i < args.length; i++) {
                Class<?> actual = args[i] == null ? Object.class : args[i].getClass();
                if (parameterTypes[i] != actual) return false;
            }
            return true;
        }
    }

    // A bound engine-owned method needs no JS activation or `this` binding. It is
    // deliberately distinct from user JavaInvokable implementations, whose call()
    // overrides may inspect or mutate a Context.
    static final class NativeMethod implements JavaInvokable {
        private final Class<?> type;
        private final Object receiver;
        private final String name;
        private final MethodPlan[] methods;
        private final boolean unbound;
        private final int linkableArities;

        NativeMethod(Class<?> type, Object receiver, String name) {
            this(type, receiver, name, false);
        }

        private NativeMethod(Class<?> type, Object receiver, String name, boolean unbound) {
            this.type = type;
            this.receiver = receiver;
            this.name = name;
            this.methods = METHODS.get(type).get(name);
            this.unbound = unbound;
            int arities = 0;
            if (unbound && methods != null) for (MethodPlan method : methods) {
                if (method.varArgs || method.invoker == null || method.parameterTypes.length > CompiledJavaCall.MAX_ARITY) continue;
                boolean array = false;
                for (Class<?> parameter : method.parameterTypes) array |= parameter.isArray();
                if (!array) arities |= 1 << method.parameterTypes.length;
            }
            this.linkableArities = arities;
        }

        @Override
        public Object call(Context context, Object[] args) {
            return invokeOnReceiver(context == null ? null : context.getThisObject(), args);
        }

        Object invokeOnReceiver(Object callReceiver, Object[] args) {
            if (!unbound) return invoke(args);
            if (callReceiver instanceof JavaType) return invokeTarget(null, args);
            Object target = callReceiver instanceof ExternalAccess access ? access.getJavaValue() : callReceiver;
            if (target instanceof JsValue value && value.getOriginalJavaValue() != null) {
                target = value.getOriginalJavaValue();
            }
            return invokeTarget(target, args);
        }

        @Override
        public Object invoke(Object... args) {
            return invokeTarget(receiver, args);
        }

        private Object invokeTarget(Object target, Object[] args) {
            MatchedMethod matched = selectMatchedMethod(methods, args);
            if (matched == null) {
                throw JsErrorException.typeError("." + name + " is not a function (called on " + jsTypeName(type) + ")");
            }
            try {
                return convertIfArray(JavaUtils.invoke(target, matched.plan, matched.args));
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException re) throw re;
                if (cause instanceof Error error) throw error;
                throw new RuntimeException(cause == null ? e.getMessage() : cause.getMessage(), cause);
            } catch (IllegalAccessException e) {
                throw JsErrorException.typeError("." + name + " is not accessible (on " + jsTypeName(type) + ")");
            }
        }
    }

    // Direct member calls already carry their receiver separately. Reuse the
    // descriptor without allocating a bound closure on every loop iteration.
    // Only real public method names are cached, and no host instance is retained.
    private static final ClassValue<Map<String, NativeMethod>> CALLABLES = new ClassValue<>() {
        @Override
        protected Map<String, NativeMethod> computeValue(Class<?> type) {
            Map<String, NativeMethod> result = new HashMap<>();
            METHODS.get(type).keySet().forEach(name -> result.put(name, new NativeMethod(type, null, name, true)));
            return Collections.unmodifiableMap(result);
        }
    };

    static JavaInvokable directMethod(Class<?> type, String name) {
        NativeMethod method = CALLABLES.get(type).get(name);
        return method == null ? new NativeMethod(type, null, name, true) : method;
    }

    private static final ClassValue<Boolean> DEFAULT_BRIDGE = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try { return type.getMethod("forInstance", Object.class).getDeclaringClass() == ExternalBridge.class; }
            catch (NoSuchMethodException e) { return false; }
        }
    };

    private static final ClassValue<Boolean> PLAIN_JAVA = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            return !type.isArray() && !ObjectLike.class.isAssignableFrom(type) && !ExternalAccess.class.isAssignableFrom(type)
                    && !JsCallable.class.isAssignableFrom(type) && !JsValue.class.isAssignableFrom(type)
                    && !Map.class.isAssignableFrom(type) && !List.class.isAssignableFrom(type)
                    && !Number.class.isAssignableFrom(type) && type != String.class && type != Boolean.class
                    && !java.util.Date.class.isAssignableFrom(type) && !java.time.temporal.TemporalAccessor.class.isAssignableFrom(type)
                    && !org.w3c.dom.Node.class.isAssignableFrom(type);
        }
    };

    static boolean directJava(Object object, ExternalBridge bridge) {
        return object != null && bridge != null && DEFAULT_BRIDGE.get(bridge.getClass()) && PLAIN_JAVA.get(object.getClass());
    }

    /** Whether the native linker can specialize this callable without capturing its receiver. */
    static boolean isLinkableNative(Object callable, int arity) {
        return callable instanceof NativeMethod method && method.unbound && (method.linkableArities & (1 << arity)) != 0;
    }

    /** A fixed-arity target for a guarded compiled call site; no argument array on hits. */
    static MethodHandle linkNative(Object callable, Object[] args) {
        if (!(callable instanceof NativeMethod nativeMethod) || !nativeMethod.unbound) return null;
        for (Object arg : args) if (CompiledJavaCall.tag(arg) < 0) return null;
        MatchedMethod matched = selectMatchedMethod(nativeMethod.methods, args);
        if (matched == null) return null;
        MethodPlan plan = matched.plan;
        if (plan.varArgs || plan.parameterTypes.length != args.length) return null;
        for (int i = 0; i < args.length; i++) {
            if (plan.parameterTypes[i].isArray() || (args[i] == null && plan.parameterTypes[i].isPrimitive())) return null;
            if (plan.parameterTypes[i].isPrimitive() && !exactPrimitiveWrapper(plan.parameterTypes[i], args[i])) return null;
        }
        try {
            var lookup = MethodHandles.lookup();
            MethodHandle target = MethodHandles.publicLookup().unreflect(plan.method).asFixedArity();
            if (Modifier.isStatic(plan.method.getModifiers())) target = MethodHandles.dropArguments(target, 0, Object.class);
            Class<?>[] parameters = new Class<?>[args.length + 1];
            java.util.Arrays.fill(parameters, Object.class);
            target = target.asType(MethodType.methodType(Object.class, parameters));
            target = MethodHandles.filterArguments(target, 0,
                    lookup.findStatic(JavaUtils.class, "compiledReceiver", MethodType.methodType(Object.class, Object.class)));
            target = MethodHandles.catchException(target, Throwable.class,
                    lookup.findStatic(JavaUtils.class, "compiledFailure", MethodType.methodType(Object.class, Throwable.class)));
            return MethodHandles.filterReturnValue(target,
                    lookup.findStatic(JavaUtils.class, "compiledReturn", MethodType.methodType(Object.class, Object.class)));
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static Object compiledReceiver(Object receiver) {
        if (receiver instanceof JavaType) return null;
        if (receiver instanceof ExternalAccess access) receiver = access.getJavaValue();
        if (receiver instanceof JsValue value && value.getOriginalJavaValue() != null) return value.getOriginalJavaValue();
        return receiver;
    }

    private static Object compiledFailure(Throwable cause) {
        if (cause instanceof RuntimeException exception) throw exception;
        if (cause instanceof Error error) throw error;
        throw new RuntimeException(cause.getMessage(), cause);
    }

    private static Object compiledReturn(Object value) {
        if (AsyncActivation.anyAsync) AsyncSupport.hostReturnFence();
        return convertIfArray(value);
    }

    private static MatchedMethod findMatchedMethod(Class<?> clazz, String name, Object[] args) {
        return selectMatchedMethod(METHODS.get(clazz).get(name), args);
    }

    private static MatchedMethod selectMatchedMethod(MethodPlan[] methods, Object[] args) {
        if (methods == null) return null;
        // Exact reference-type overloads must precede primitive widening and varargs,
        // just as the former Class.getMethod(name, argumentTypes) lookup did.
        for (MethodPlan method : methods) {
            if (method.exact(args)) return new MatchedMethod(method, args);
        }
        for (MethodPlan method : methods) {
            Object[] converted = match(method.parameterTypes, args, false);
            if (converted != null) return new MatchedMethod(method, converted);
        }
        for (MethodPlan method : methods) {
            Object[] converted = match(method.parameterTypes, args, true);
            if (converted != null) return new MatchedMethod(method, converted);
        }
        return null;
    }

    private static Method findMethod(Class<?> clazz, String name, Object[] args) {
        MatchedMethod matched = findMatchedMethod(clazz, name, args);
        return matched == null ? null : matched.plan.method;
    }

    private static boolean isModuleRestricted(Class<?> clazz) {
        // Check if the class is in a module that restricts reflective access
        // Internal JDK classes like ImmutableCollections$ListN are in java.base but not exported
        Module module = clazz.getModule();
        if (module == null || !module.isNamed()) {
            return false;
        }
        String packageName = clazz.getPackageName();
        // If the package is not exported to our module, it's restricted
        return !module.isExported(packageName, JavaUtils.class.getModule());
    }

    private static Method findAccessibleMethod(Class<?> clazz, String name, Class<?>[] paramTypes) {
        // First try interfaces (most common case: List, Map, Set, etc.)
        for (Class<?> iface : clazz.getInterfaces()) {
            try {
                Method method = iface.getMethod(name, paramTypes);
                if (Modifier.isPublic(iface.getModifiers())) {
                    return method;
                }
            } catch (NoSuchMethodException e) {
                // Continue to next interface
            }
        }
        // Then try superclass chain
        Class<?> superclass = clazz.getSuperclass();
        while (superclass != null && superclass != Object.class) {
            if (Modifier.isPublic(superclass.getModifiers()) && !isModuleRestricted(superclass)) {
                try {
                    return superclass.getMethod(name, paramTypes);
                } catch (NoSuchMethodException e) {
                    // Continue to parent
                }
            }
            // Also check interfaces of superclass
            for (Class<?> iface : superclass.getInterfaces()) {
                try {
                    Method method = iface.getMethod(name, paramTypes);
                    if (Modifier.isPublic(iface.getModifiers())) {
                        return method;
                    }
                } catch (NoSuchMethodException e) {
                    // Continue
                }
            }
            superclass = superclass.getSuperclass();
        }
        return null;
    }

    private static boolean exactPrimitiveWrapper(Class<?> type, Object arg) {
        if (type == int.class) return arg instanceof Integer;
        if (type == long.class) return arg instanceof Long;
        if (type == double.class) return arg instanceof Double;
        if (type == float.class) return arg instanceof Float;
        if (type == short.class) return arg instanceof Short;
        if (type == byte.class) return arg instanceof Byte;
        if (type == boolean.class) return arg instanceof Boolean;
        if (type == char.class) return arg instanceof Character;
        return false;
    }

    private static boolean isJsNumeric(Object arg) {
        return arg instanceof Byte || arg instanceof Short || arg instanceof Integer
                || arg instanceof Long || arg instanceof Float || arg instanceof Double;
    }

    private static boolean matchSingle(Class<?> type, Object arg, boolean allowNarrowing) {
        if (arg == null) {
            return true;
        }
        if (type.isPrimitive()) {
            if (type == boolean.class) return arg instanceof Boolean;
            if (type == char.class) return arg instanceof Character;
            if (allowNarrowing) {
                return isJsNumeric(arg);
            }
            if (type == byte.class) return arg instanceof Byte;
            if (type == short.class) return arg instanceof Short || arg instanceof Byte;
            if (type == int.class) return arg instanceof Integer || arg instanceof Short || arg instanceof Byte;
            if (type == long.class) return arg instanceof Long || arg instanceof Integer || arg instanceof Short || arg instanceof Byte;
            if (type == float.class) return arg instanceof Float;
            if (type == double.class) return arg instanceof Number;
            return false;
        }
        return type.isAssignableFrom(arg.getClass());
    }

    private static Object convertNumeric(Class<?> type, Object arg) {
        if (!type.isPrimitive() || !(arg instanceof Number n)) {
            return arg;
        }
        if (type == byte.class) return arg instanceof Byte ? arg : n.byteValue();
        if (type == short.class) return arg instanceof Short ? arg : n.shortValue();
        if (type == int.class) return arg instanceof Integer ? arg : n.intValue();
        if (type == long.class) return arg instanceof Long ? arg : n.longValue();
        if (type == float.class) return arg instanceof Float ? arg : n.floatValue();
        if (type == double.class) return arg instanceof Double ? arg : n.doubleValue();
        return arg;
    }

    private static Object[] ensureCopy(Object[] original, Object[] copy) {
        return copy != null ? copy : original.clone();
    }

    private static Object[] match(Class<?>[] types, Object[] args, boolean allowNarrowing) {
        boolean lastIsArray = types.length > 0 && types[types.length - 1].isArray();
        Object[] converted = null;
        for (int i = 0; i < types.length; i++) {
            if (i >= args.length) {
                // allow zero varargs elements
                return (lastIsArray && i == types.length - 1) ? (converted != null ? converted : args) : null;
            }
            Object arg = args[i];
            Class<?> argType = types[i];
            if (argType.isArray()) {
                if (arg instanceof List<?> list) {
                    // Convert list into a fresh array without mutating caller's args.
                    Class<?> arrayType = argType.getComponentType();
                    int count = list.size();
                    Object result = Array.newInstance(arrayType, count);
                    for (int j = 0; j < count; j++) {
                        Object elem = list.get(j);
                        if (!matchSingle(arrayType, elem, allowNarrowing)) {
                            return null;
                        }
                        Array.set(result, j, convertNumeric(arrayType, elem));
                    }
                    converted = ensureCopy(args, converted);
                    converted[i] = result;
                } else if (arg != null) {
                    if (argType.isAssignableFrom(arg.getClass())) {
                        // already the correct array type
                    } else if (i == types.length - 1 && matchSingle(argType.getComponentType(), arg, allowNarrowing)) {
                        Class<?> componentType = argType.getComponentType();
                        Object value = convertNumeric(componentType, arg);
                        if (value != arg) {
                            converted = ensureCopy(args, converted);
                            converted[i] = value;
                        }
                    } else {
                        return null;
                    }
                }
                if (i == (types.length - 1)) { // var args
                    Class<?> componentType = argType.getComponentType();
                    for (int k = i + 1; k < args.length; k++) {
                        if (!matchSingle(componentType, args[k], allowNarrowing)) {
                            return null;
                        }
                        Object value = convertNumeric(componentType, args[k]);
                        if (value != args[k]) {
                            converted = ensureCopy(args, converted);
                            converted[k] = value;
                        }
                    }
                    return converted != null ? converted : args;
                }
                continue;
            }
            if (!matchSingle(argType, arg, allowNarrowing)) {
                return null;
            }
            Object value = convertNumeric(argType, arg);
            if (value != arg) {
                converted = ensureCopy(args, converted);
                converted[i] = value;
            }
        }
        return types.length == args.length ? (converted != null ? converted : args) : null;
    }

    /**
     * Deliberately thin Java-bean → Map conversion. Used by
     * {@link JavaObject#toMap()} when JS code does {@code Object.keys(bean)}
     * or {@code JSON.stringify(bean)} against a host object.
     *
     * <p>Pass-through for the JSON-shape types (Map, List/Array, String,
     * Number, Boolean, null). For anything else, a shallow public-getter +
     * public-field walk produces a {@link LinkedHashMap}. This is enough for
     * debugging/inspection of plain POJOs; it does NOT replicate the json-smart
     * ASM bean unpacker's full surface (Lombok beans, JPA entities with
     * side-effecting getters, JDK temporals, Optional, Enum/BigDecimal coercion,
     * {@code byte[]} → base64, etc.).
     *
     * <p>Consumers needing richer serialization should convert Java objects to Map/List at the
     * bind boundary before they reach box, rather than expanding this
     * stub.
     */
    private static final int MAX_TO_MAP_DEPTH = 128;

    private static ExternalBridge currentBridge() {
        Engine engine = Engine.current();
        return engine == null ? null : engine.root().bridge;
    }

    private static boolean allowByBridge(Object value, ExternalBridge bridge) {
        if (value == null || value instanceof String || value instanceof Number
                || value instanceof Boolean || value instanceof Character) {
            return true;
        }
        if (bridge == null || DEFAULT_BRIDGE.get(bridge.getClass())) {
            return true;
        }
        try {
            return bridge.forInstance(value) != null;
        } catch (SecurityException e) {
            return false;
        }
    }

    static Object toMap(Object object) {
        return toMap(object, currentBridge(), new IdentityHashMap<>(), 0);
    }

    static Object toMap(Object object, ExternalBridge bridge) {
        return toMap(object, bridge, new IdentityHashMap<>(), 0);
    }

    @SuppressWarnings("unchecked")
    private static Object toMap(Object object, ExternalBridge bridge, IdentityHashMap<Object, Boolean> visited, int depth) {
        Engine.checkCurrentTimeout();
        if (object == null) {
            return null;
        }
        if (object instanceof String || object instanceof Number || object instanceof Boolean
                || object instanceof Character) {
            return object;
        }
        if (depth > MAX_TO_MAP_DEPTH || visited.containsKey(object) || !allowByBridge(object, bridge)) {
            return null;
        }
        visited.put(object, Boolean.TRUE);
        try {
            if (object instanceof Map) {
                Map<Object, Object> map = (Map<Object, Object>) object;
                Map<Object, Object> result = new LinkedHashMap<>();
                for (Map.Entry<Object, Object> entry : map.entrySet()) {
                    result.put(entry.getKey(), toMap(entry.getValue(), bridge, visited, depth + 1));
                }
                return result;
            }
            if (object instanceof List) {
                List<Object> list = (List<Object>) object;
                List<Object> result = new ArrayList<>(list.size());
                for (Object v : list) {
                    result.add(toMap(v, bridge, visited, depth + 1));
                }
                return result;
            }
            if (object.getClass().isArray()) {
                int n = Array.getLength(object);
                List<Object> result = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    result.add(toMap(Array.get(object, i), bridge, visited, depth + 1));
                }
                return result;
            }
            return beanToMap(object, bridge, visited, depth + 1);
        } finally {
            visited.remove(object);
        }
    }

    private static Map<String, Object> beanToMap(Object object, ExternalBridge bridge, IdentityHashMap<Object, Boolean> visited, int depth) {
        Map<String, Object> result = new LinkedHashMap<>();
        Class<?> clazz = object.getClass();
        // public getters (getXxx / isXxx — exclude getClass)
        for (Method m : clazz.getMethods()) {
            if (m.getParameterCount() != 0) continue;
            if (Modifier.isStatic(m.getModifiers())) continue;
            if (m.getDeclaringClass() == Object.class) continue;
            String name = m.getName();
            String prop;
            if (name.startsWith("get") && name.length() > 3 && !"getClass".equals(name)) {
                prop = decapitalize(name.substring(3));
            } else if (name.startsWith("is") && name.length() > 2
                    && (m.getReturnType() == boolean.class || m.getReturnType() == Boolean.class)) {
                prop = decapitalize(name.substring(2));
            } else {
                continue;
            }
            try {
                Object value = m.invoke(object);
                if (!allowByBridge(value, bridge)) {
                    continue;
                }
                result.put(prop, visited.containsKey(value) ? null : toMap(value, bridge, visited, depth));
            } catch (Exception e) {
                if (e instanceof EngineInterruptedException eie) {
                    throw eie;
                }
                // skip getters that fail — keep the walk best-effort
            }
        }
        // public fields (e.g. final public fields not covered by a getter)
        for (Field f : clazz.getFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            String name = f.getName();
            if (result.containsKey(name)) continue;
            try {
                Object value = f.get(object);
                if (!allowByBridge(value, bridge)) {
                    continue;
                }
                result.put(name, visited.containsKey(value) ? null : toMap(value, bridge, visited, depth));
            } catch (Exception e) {
                if (e instanceof EngineInterruptedException eie) {
                    throw eie;
                }
                // skip
            }
        }
        return result;
    }

    private static String decapitalize(String s) {
        if (s.isEmpty()) return s;
        // matches java.beans.Introspector.decapitalize: leave "URL" / "FOO" alone
        if (s.length() > 1 && Character.isUpperCase(s.charAt(1)) && Character.isUpperCase(s.charAt(0))) {
            return s;
        }
        return Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    static Object convertIfArray(Object o) {
        // byte[] is binary, not a generic array: wrap it as JsUint8Array (the same
        // special-case Terms.toJsValue / toJsArray already make) so a Java method
        // returning byte[] round-trips back to byte[] at the external-call boundary,
        // instead of degrading to a List<Byte> that no longer reads as binary.
        if (o instanceof byte[]) {
            return Terms.toJsValue(o);
        }
        if (o != null && o.getClass().isArray()) {
            List<Object> list = new ArrayList<>();
            int count = Array.getLength(o);
            for (int i = 0; i < count; i++) {
                list.add(Array.get(o, i));
            }
            return list;
        } else {
            return o;
        }
    }

}
