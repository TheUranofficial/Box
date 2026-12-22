package com.box.js;

import com.box.common.Resource;
import com.box.parser.JsLexer;
import com.box.parser.Token;
import com.box.parser.TokenType;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class BoxWave0Test {

    // === U-CRIT-10: execution timeout ===

    @Test
    void executionTimeoutValidationAndGetter() {
        Engine engine = new Engine();
        assertNull(engine.getExecutionTimeout());
        assertThrows(IllegalArgumentException.class, () -> engine.setExecutionTimeout(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> engine.setExecutionTimeout(Duration.ofMillis(-1)));
        engine.setExecutionTimeout(Duration.ofMillis(50));
        assertEquals(Duration.ofMillis(50), engine.getExecutionTimeout());
        engine.setExecutionTimeout(null);
        assertNull(engine.getExecutionTimeout());
    }

    @Test
    void executionTimeoutStopsInfiniteLoopWithoutInterruptingCallingThread() {
        Engine engine = new Engine();
        engine.setExecutionTimeout(Duration.ofMillis(40));
        assertFalse(Thread.currentThread().isInterrupted());
        assertThrows(EngineTimeoutException.class, () -> engine.eval("while (true) {}"));
        assertFalse(Thread.currentThread().isInterrupted());
        assertThrows(EngineTimeoutException.class, () -> engine.eval("try { while (true) {} } catch (e) {}"));
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    void executionTimeoutStopsCompiledFunctionLoop() {
        Engine engine = new Engine();
        engine.setExecutionTimeout(Duration.ofMillis(40));
        engine.eval("function spin(n) { let i = 0; while (i < n) { i = i; } return i; }");
        assertTrue(engine.compile("spin"));
        assertThrows(EngineTimeoutException.class, () -> engine.eval("spin(10)"));
        JavaCallable spin = (JavaCallable) engine.get("spin");
        assertThrows(EngineTimeoutException.class, () -> spin.call(null, new Object[]{10}));
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    void executionTimeoutBoundsAsyncDrain() {
        Engine engine = new Engine();
        engine.setExecutionTimeout(Duration.ofMillis(50));
        assertThrows(EngineTimeoutException.class, () -> engine.eval("new Promise(function() {}) && setTimeout(function() {}, 10000);"));
        assertFalse(Thread.currentThread().isInterrupted());
    }

    // === U-CRIT-10: allocation caps ===

    @Test
    void stringRepeatCapsAndRejectsInvalidCounts() {
        Engine engine = new Engine();
        assertEquals("ababab", engine.eval("'ab'.repeat(3)"));
        assertEquals("", engine.eval("'ab'.repeat(0)"));
        assertEquals("RangeError", engine.eval("try { 'a'.repeat(-1); } catch (e) { e.name; }"));
        assertEquals("RangeError", engine.eval("try { 'a'.repeat(NaN); } catch (e) { e.name; }"));
        assertEquals("RangeError", engine.eval("try { 'a'.repeat(Infinity); } catch (e) { e.name; }"));
        assertEquals("RangeError", engine.eval("try { 'a'.repeat(2147483648.0); } catch (e) { e.name; }"));
        assertEquals("RangeError", engine.eval("try { 'ab'.repeat(9000000); } catch (e) { e.name; }"));
    }

    @Test
    void stringPadStartAndPadEndCaps() {
        Engine engine = new Engine();
        assertEquals("0005", engine.eval("'5'.padStart(4, '0')"));
        assertEquals("5000", engine.eval("'5'.padEnd(4, '0')"));
        assertEquals("abc", engine.eval("'abc'.padStart(-1, '0')"));
        assertEquals("RangeError", engine.eval("try { 'a'.padStart(NaN); } catch (e) { e.name; }"));
        assertEquals("RangeError", engine.eval("try { 'a'.padStart(Infinity); } catch (e) { e.name; }"));
        assertEquals("RangeError", engine.eval("try { 'a'.padStart(20000000); } catch (e) { e.name; }"));
        assertEquals("RangeError", engine.eval("try { 'a'.padEnd(2147483648.0); } catch (e) { e.name; }"));
        assertEquals("RangeError", engine.eval("try { 'a'.padEnd(20000000, ''); } catch (e) { e.name; }"));
    }

    @Test
    void uint8ArrayCapsAndRejectsInvalidLengths() {
        Engine engine = new Engine();
        assertEquals(4, engine.eval("new Uint8Array(4).length"));
        assertEquals("RangeError", engine.eval("try { new Uint8Array(-1); } catch (e) { e.name; }"));
        assertEquals("RangeError", engine.eval("try { new Uint8Array(NaN); } catch (e) { e.name; }"));
        assertEquals("RangeError", engine.eval("try { new Uint8Array(Infinity); } catch (e) { e.name; }"));
        assertEquals("RangeError", engine.eval("try { new Uint8Array(2147483648.0); } catch (e) { e.name; }"));
        assertEquals("RangeError", engine.eval("try { new Uint8Array(16 * 1024 * 1024 + 1); } catch (e) { e.name; }"));
        assertThrows(JsErrorException.class, () -> new JsUint8Array(-5));
        assertThrows(JsErrorException.class, () -> new JsUint8Array(JsUint8Array.MAX_LENGTH + 1));
    }

    // === U-CRIT-10: recursion depth caps ===

    @Test
    void jsonParserDepthCapPreventsStackOverflow() {
        String deep = "[".repeat(300) + "0" + "]".repeat(300);
        JsErrorException parseEx = assertThrows(JsErrorException.class, () -> JsonParser.parse(deep));
        assertEquals("SyntaxError", parseEx.payload.getMember("name"));
        JsErrorException spanEx = assertThrows(JsErrorException.class, () -> JsonParser.parseSpans(deep));
        assertEquals("SyntaxError", spanEx.payload.getMember("name"));
        String ok = "[".repeat(100) + "1" + "]".repeat(100);
        assertNotNull(JsonParser.parse(ok));
    }

    @Test
    void structuredCloneDepthCapAndCyclePreservation() {
        Engine engine = new Engine();
        assertEquals(true, engine.eval("const c = { v: 1 }; c.self = c; const d = structuredClone(c); d !== c && d.self === d && d.v === 1;"));
        assertEquals("RangeError", engine.eval("""
                let root = {};
                let cur = root;
                for (let i = 0; i < 300; i++) {
                    cur.next = {};
                    cur = cur.next;
                }
                try { structuredClone(root); 'ok'; } catch (e) { e.name; }
                """));
    }

    // === U-CRIT-10: regex step limit ===

    @Test
    void regexStepLimitStopsCatastrophicBacktracking() {
        Engine engine = new Engine();
        assertEquals(true, engine.eval("/^a+$/.test('aaaa')"));
        assertThrows(EngineTimeoutException.class, () -> engine.eval("/(.*a){20}b/.test('a'.repeat(30) + '!')"));
        assertThrows(EngineTimeoutException.class, () -> engine.eval("try { /(.*a){20}b/.test('a'.repeat(30) + '!'); } catch (e) {}"));
        assertThrows(EngineTimeoutException.class, () -> engine.eval("('a'.repeat(30) + '!').search(/(.*a){20}b/)"));
        assertThrows(EngineTimeoutException.class, () -> engine.eval("('a'.repeat(30) + '!').replace(/(.*a){20}b/, 'x')"));
        assertThrows(EngineTimeoutException.class, () -> engine.eval("('a'.repeat(30) + '!').split(/(.*a){20}b/)"));
        assertThrows(EngineTimeoutException.class, () -> engine.eval("[...('a'.repeat(30) + '!').matchAll(/(.*a){20}b/g)]"));
    }

    // === HIGH-3: generator Cleaner + Engine/AsyncScope teardown ===

    @Test
    void generatorSurvivesNormalEvalAndClosesOnEngineClose() {
        try (Engine engine = new Engine()) {
            engine.eval("function* g() { yield 1; yield 2; yield 3; } var gen = g();");
            assertEquals(1, engine.eval("gen.next().value"));
            assertEquals(2, engine.eval("gen.next().value"));
            assertEquals(1, engine.activeGeneratorsSnapshot().size());
        }
    }

    @Test
    void generatorAbandonedByGcIsCleanedUp() throws InterruptedException {
        Engine engine = new Engine();
        engine.eval("function* g() { yield 1; yield 2; } g().next();");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!engine.activeGeneratorsSnapshot().isEmpty() && System.nanoTime() - deadline < 0) {
            System.gc();
            Thread.sleep(25);
        }
        assertTrue(engine.activeGeneratorsSnapshot().isEmpty(), "Abandoned generator should be cleaned up");
        engine.close();
    }

    @Test
    void cancelledEvalScopeStopsActiveGenerators() {
        Engine engine = new Engine();
        engine.setExecutionTimeout(Duration.ofMillis(40));
        assertThrows(EngineTimeoutException.class, () -> engine.eval("""
                function* g() { yield 1; yield 2; }
                var gen = g();
                gen.next();
                while (true) {}
                """));
        assertTrue(engine.activeGeneratorsSnapshot().isEmpty());
        engine.close();
    }

    // === HIGH-4: JsFunctionNode.call jsLock + Prototype.orphanUserProps ===

    @Test
    void concurrentHostCallsRespectJsLock() throws Exception {
        Engine engine = new Engine();
        engine.eval("let count = 0; function bump() { count = count + 1; return count; }");
        JavaCallable bump = (JavaCallable) engine.get("bump");
        int threads = 4;
        int perThread = 250;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        bump.call(null, new Object[0]);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(threads * perThread, engine.eval("count"));
    }

    @Test
    void concurrentOrphanPrototypeAccessIsThreadSafe() throws Exception {
        assertNull(Engine.current());
        int threads = 4;
        int ops = 200;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                int id = t;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < ops; i++) {
                        String key = "__box_wave0_test_" + id + "_" + i;
                        JsObjectPrototype.INSTANCE.putMember(key, i);
                        assertEquals(i, JsObjectPrototype.INSTANCE.getMember(key));
                        JsObjectPrototype.INSTANCE.toMap();
                        JsObjectPrototype.INSTANCE.removeMember(key);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // === HIGH-5: JavaUtils.toMap cycle guard + ExternalBridge ===

    public static class NodeA {
        public NodeB b;
        public Secret secret;
        public String label;

        public NodeB getB() {
            return b;
        }

        public Secret getSecret() {
            return secret;
        }

        public String getLabel() {
            return label;
        }
    }

    public static class NodeB {
        public NodeA a;

        public NodeA getA() {
            return a;
        }
    }

    public static class Secret {
        private final AtomicBoolean accessed;

        public Secret(AtomicBoolean accessed) {
            this.accessed = accessed;
        }

        public String getToken() {
            accessed.set(true);
            return "TOP_SECRET";
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void beanToMapStopsTwoStepCyclesAndConsultsBridge() {
        NodeA a = new NodeA();
        NodeB b = new NodeB();
        AtomicBoolean secretAccessed = new AtomicBoolean(false);
        a.label = "root";
        a.b = b;
        a.secret = new Secret(secretAccessed);
        b.a = a;

        ExternalBridge bridge = new ExternalBridge() {
            @Override
            public ExternalAccess forInstance(Object object) {
                if (object instanceof Secret) {
                    throw new SecurityException("blocked");
                }
                return new JavaObject(object);
            }
        };

        Map<String, Object> map = (Map<String, Object>) JavaUtils.toMap(a, bridge);
        assertEquals("root", map.get("label"));
        assertFalse(map.containsKey("secret"), "Blocked nested property must be omitted");
        assertFalse(secretAccessed.get(), "Getter on blocked nested object must never be invoked");
        Map<String, Object> nestedB = (Map<String, Object>) map.get("b");
        assertNotNull(nestedB);
        assertTrue(nestedB.containsKey("a"));
        assertNull(nestedB.get("a"));
    }

    // === HIGH-6: JavaUtils.match non-mutating copy + narrowing/widening ===

    public static class InteropTarget {
        public String listThenString(int[] values, String tag) {
            return "int[]+str:" + values.length + ":" + tag;
        }

        public String listThenString(List<?> values, Integer tag) {
            return "list+int:" + values.size() + ":" + tag;
        }

        public float takeFloat(float v) {
            return v;
        }

        public int takeInt(int v) {
            return v;
        }

        public short takeShort(short v) {
            return v;
        }

        public byte takeByte(byte v) {
            return v;
        }

        public double takeDouble(double v) {
            return v;
        }
    }

    @Test
    void javaUtilsMatchDoesNotMutateArgsOnFailedOverload() {
        InteropTarget target = new InteropTarget();
        List<Integer> list = new ArrayList<>(List.of(1, 2, 3));
        Object[] args = new Object[]{list, 42};
        assertEquals("list+int:3:42", JavaUtils.invoke(target, "listThenString", args));
        assertSame(list, args[0], "Caller args array must not be mutated");
    }

    @Test
    void javaUtilsMatchHandlesNumericNarrowingAndWidening() {
        InteropTarget target = new InteropTarget();
        assertEquals(2.5f, JavaUtils.invoke(target, "takeFloat", new Object[]{2.5d}));
        assertEquals(7, JavaUtils.invoke(target, "takeInt", new Object[]{7.9d}));
        assertEquals((short) 12, JavaUtils.invoke(target, "takeShort", new Object[]{12.0d}));
        assertEquals((byte) 5, JavaUtils.invoke(target, "takeByte", new Object[]{5.0d}));
        assertEquals((byte) 9, JavaUtils.invoke(target, "takeByte", new Object[]{9}));
        assertEquals((short) 300, JavaUtils.invoke(target, "takeShort", new Object[]{300}));
        assertEquals(4.0f, JavaUtils.invoke(target, "takeFloat", new Object[]{4}));
        assertEquals(8.0d, JavaUtils.invoke(target, "takeDouble", new Object[]{8}));
    }

    // === HIGH-7: JsReflect.apply restores cc.thisObject ===

    @Test
    void reflectApplyRestoresCallerThisOnReturnAndThrow() {
        Engine engine = new Engine();
        assertEquals("outer|inner|outer|outer", engine.eval("""
                function f() {
                    const a = this.name;
                    const b = Reflect.apply(function() { return this.name; }, { name: 'inner' }, []);
                    const c = this.name;
                    try {
                        Reflect.apply(function() { throw new Error('boom'); }, { name: 'other' }, []);
                    } catch (e) {}
                    const d = this.name;
                    return [a, b, c, d].join('|');
                }
                f.call({ name: 'outer' });
                """));
    }

    // === HIGH-8: Token int fields ===

    @Test
    void tokenSupportsLengthsAndLinesBeyondShortMax() {
        String payload = "x".repeat(40_000);
        String source = "'" + payload + "'";
        List<Token> tokens = JsLexer.getTokens(Resource.text(source));
        Token strToken = tokens.stream().filter(t -> t.type == TokenType.S_STRING).findFirst().orElseThrow();
        assertEquals(40_002, strToken.length);
        assertEquals(source, strToken.getText());

        String multiLine = "\n".repeat(35_000) + "var ok = 1;";
        List<Token> lineTokens = JsLexer.getTokens(Resource.text(multiLine));
        Token varToken = lineTokens.stream().filter(t -> t.type == TokenType.VAR).findFirst().orElseThrow();
        assertEquals(35_000, varToken.line);
        assertEquals("35001:1", varToken.getPositionDisplay());
    }

    // === HIGH-9: AsyncSupport drain timeout ===

    @Test
    void asyncDrainTimeoutFiresWithExplicitDeadline() {
        Engine engine = new Engine();
        engine.setAsyncDrainTimeout(Duration.ofMillis(30));
        assertThrows(EngineTimeoutException.class, () -> engine.eval("setTimeout(function() {}, 10000);"));
    }

    // === MED-3: JS semantics & exception hygiene ===

    @Test
    void postfixIncDecReturnsCoercedNumericValue() {
        Engine engine = new Engine();
        assertEquals("number:5:6", engine.eval("let x = '5'; let r = x++; (typeof r) + ':' + r + ':' + x;"));
        assertEquals("number:5:4", engine.eval("let y = '5'; let r2 = y--; (typeof r2) + ':' + r2 + ':' + y;"));
        assertEquals("number:5:6", engine.eval("let o = { x: '5' }; let r3 = o.x++; (typeof r3) + ':' + r3 + ':' + o.x;"));
        assertEquals("number:5:6", engine.eval("let a = ['5']; let r4 = a[0]++; (typeof r4) + ':' + r4 + ':' + a[0];"));

        engine.eval("function inc(s) { let r = s++; return (typeof r) + ':' + r + ':' + s; }");
        assertTrue(engine.compile("inc"));
        JavaCallable inc = (JavaCallable) engine.get("inc");
        assertEquals("number:5:6", inc.call(null, new Object[]{"5"}));
    }

    @Test
    void functionConstructorPreventsParameterAndBodyInjection() {
        Engine engine = new Engine();
        assertEquals(5, engine.eval("new Function('a', 'b', 'return a + b')(2, 3)"));
        assertEquals("SyntaxError", engine.eval("try { new Function('a){ return 99; }(function(b', 'return 1'); 'ok'; } catch (e) { e.name; }"));
        assertEquals("SyntaxError", engine.eval("try { new Function('a', '}) + 1 + (function(){'); 'ok'; } catch (e) { e.name; }"));
    }

    @Test
    void uriFunctionsFollowSpecAndThrowUriError() {
        Engine engine = new Engine();
        assertEquals("undefined", engine.eval("encodeURIComponent()"));
        assertEquals("undefined", engine.eval("decodeURIComponent()"));
        assertEquals("undefined", engine.eval("encodeURI()"));
        assertEquals("undefined", engine.eval("decodeURI()"));
        assertEquals("+", engine.eval("decodeURIComponent('+')"));
        assertEquals("+", engine.eval("decodeURI('+')"));
        assertEquals("+", engine.eval("decodeURIComponent('%2B')"));
        assertEquals("https://a.b/c?d=1+2&e=f%20g#h", engine.eval("encodeURI('https://a.b/c?d=1+2&e=f g#h')"));
        assertEquals("https://a.b/%2F%3F%23 +", engine.eval("decodeURI('https://a.b/%2F%3F%23%20+')"));
        assertEquals("a%2Bb%20c%2Fd", engine.eval("encodeURIComponent('a+b c/d')"));
        assertEquals("%F0%9F%98%80", engine.eval("encodeURIComponent('\\uD83D\\uDE00')"));
        assertEquals("\uD83D\uDE00", engine.eval("decodeURIComponent('%F0%9F%98%80')"));
        assertEquals("URIError", engine.eval("try { decodeURIComponent('%E0%A4%A'); 'ok'; } catch (e) { e.name; }"));
        assertEquals("URIError", engine.eval("try { decodeURIComponent('%C0%AF'); 'ok'; } catch (e) { e.name; }"));
        assertEquals("URIError", engine.eval("try { decodeURIComponent('%ZZ'); 'ok'; } catch (e) { e.name; }"));
        assertEquals("URIError", engine.eval("try { encodeURIComponent('\\uD800'); 'ok'; } catch (e) { e.name; }"));
    }

    @Test
    void javaTypeAndToValidateArgsWithTypeError() {
        Engine engine = new Engine();
        engine.setExternalBridge(new ExternalBridge() {});
        assertEquals("TypeError", engine.eval("try { Java.type(); 'ok'; } catch (e) { e.name; }"));
        assertEquals("TypeError", engine.eval("try { Java.type(123); 'ok'; } catch (e) { e.name; }"));
        assertEquals("TypeError", engine.eval("try { Java.to(); 'ok'; } catch (e) { e.name; }"));
    }

    @Test
    void propertyAccessPreservesReferenceError() {
        Engine engine = new Engine();
        engine.setExternalBridge(new ExternalBridge() {});
        assertEquals(true, engine.eval("try { missingVar.prop; false; } catch (e) { e instanceof ReferenceError; }"));
    }

}
