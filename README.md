# box

An embeddable JavaScript engine for the JVM, maintained as a standalone project for our own integrations.

- JavaScript lexer, parser, interpreter, and built-in types.
- Java interop, host bindings, and execution hooks.
- Async functions, promises, timers, and generators.
- Concurrent execution with isolated engine state.
- Optional compilation of loaded functions to JVM bytecode.
- Java 17 bytecode; runs on Java 17, 21, and newer JVMs. Runtime dependencies: SLF4J and ASM.

## Build

Install JDK 17 or newer and use the included Gradle Wrapper. A separate Gradle installation is unnecessary.

```sh
./gradlew clean build
```

On Windows:

```powershell
.\gradlew.bat clean build
```

The build produces the library, sources, and Javadoc JARs in `build/libs/`.

Only `box-1.0.0.jar` belongs in the runtime distribution. The current
Java 17 build is about 571 KiB, or 768 KiB with its two external runtime
dependencies. Sources, Javadoc, Rhino, and JMH are development artifacts.

The default build retains source filenames and line numbers in Java stack
traces, while omitting Java local-variable debug tables. To inspect Java locals
in a debugger, build with `./gradlew build -PfullDebug=true`. JavaScript debugger
locals are maintained by the engine independently. See the
[size and correctness audit](docs/AUDIT.md) for measurements, fixes, and remaining
limitations.

To compile with another installed JDK while retaining Java 17 bytecode:

```sh
./gradlew build -PjavaVersion=25
```

## Usage

```java
import com.box.js.Engine;

Engine engine = new Engine();
engine.put("name", "world");
Object greeting = engine.eval("'Hello, ' + name");
Object result = engine.eval("1 + 2");
```

After version `1.0.0` is published to Maven Central, use it in another Gradle project:

```groovy
repositories {
    mavenCentral()
}

dependencies {
    implementation 'io.github.theuranofficial:box:1.0.0'
}
```

Gradle resolves SLF4J and ASM transitively. For local use before publication, copy
`build/libs/box-1.0.0.jar` into the consuming project's `libs/` directory and use
`implementation files('libs/box-1.0.0.jar')`, with SLF4J `2.0.20` and ASM `9.11.1`
added separately.

See [Publishing to Maven Central](PUBLISHING.md) for account setup, signing, and upload commands.

## Layout

| Path | Purpose |
| --- | --- |
| `src/main/java/com/box/js/` | JavaScript runtime and Java interop |
| `src/main/java/com/box/parser/` | Lexer, parser, and AST |
| `src/main/java/com/box/common/` | Resource, lifecycle, and utility code |
| `docs/JS_ENGINE.md` | Engine architecture and embedding notes |

## Performance

Compile a loaded handler during registration, then reuse its callable:

```java
engine.eval("function onTrigger(tick) { var s=0; for(let i=0;i<128;i++) s+=i+tick; return s; }");
boolean compiled = engine.compile("onTrigger");
com.box.js.JavaCallable handler = (com.box.js.JavaCallable) engine.get("onTrigger");
Object result = handler.call(null, 42);
```

`compile` returns false for unsupported functions and preserves their interpreter behavior. See [JVM compilation](docs/COMPILATION.md) for supported code, Java interop, compatibility, and measurements. Async functions and generators use platform daemon threads on Java 17 and virtual threads on Java 21+.

Use `./gradlew verifyBenchmarks` to check equivalent results and `./gradlew benchmark` to compare repeated trigger handlers with Rhino. See [benchmarks/README.md](benchmarks/README.md) for workloads and measurement settings.

The [optimization report](docs/OPTIMIZATION.md) covers Java calls and loops for frequent mod triggers. The initial [box vs Rhino comparison](docs/PERFORMANCE.md) preserves the baseline measurements.

The [integer arithmetic report](docs/ARITHMETIC.md) covers the guarded integer tier and range analysis. The subsequent [mixed numeric loop report](docs/LOOPS.md) covers integer counters in fractional calculations, removal of unused-result boxing, and Java 17/21 measurements.

The [Java call report](docs/JAVA_CALLS.md) covers compiled calls with up to six arguments, coordinate-style mod workloads, compatibility checks, and measurements against the previous helper path and Rhino.

## Origin and license

Forked from [karate-js](https://github.com/karatelabs/karate/tree/main/karate-js). Distributed under the [MIT License](LICENSE); original copyright and permission notices are retained.
