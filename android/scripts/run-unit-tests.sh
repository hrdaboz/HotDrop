#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APP="$ROOT/app"
TEST_BUILD="$ROOT/build/test-local"
SHIM_SRC="$TEST_BUILD/shim"
CLASSES="$TEST_BUILD/classes"

KOTLIN_LIB="${KOTLIN_LIB:-$HOME/kotlin-lib}"
KOTLIN_VERSION="${KOTLIN_VERSION:-2.0.21}"
KOTLIN_STDLIB="$KOTLIN_LIB/kotlin-stdlib-$KOTLIN_VERSION.jar"

rm -rf "$TEST_BUILD"
mkdir -p "$SHIM_SRC/org/junit" "$CLASSES"

# Minimal JUnit4-compatible compile/run shim for offline Termux JVM test runs.
# Gradle CI uses real junit:junit:4.13.2 with the exact same test sources.
cat > "$SHIM_SRC/org/junit/Test.java" <<'EOF'
package org.junit;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
@Retention(RetentionPolicy.RUNTIME)
public @interface Test {}
EOF

cat > "$SHIM_SRC/org/junit/Assert.java" <<'EOF'
package org.junit;
import java.util.Objects;
public class Assert {
    public static void assertTrue(boolean cond) {
        if (!cond) throw new AssertionError("Expected true");
    }
    public static void assertTrue(String msg, boolean cond) {
        if (!cond) throw new AssertionError(msg);
    }
    public static void assertFalse(boolean cond) {
        if (cond) throw new AssertionError("Expected false");
    }
    public static void assertFalse(String msg, boolean cond) {
        if (cond) throw new AssertionError(msg);
    }
    public static void assertEquals(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError("Expected <" + expected + "> but was <" + actual + ">");
        }
    }
    public static void assertEquals(long expected, long actual) {
        if (expected != actual) {
            throw new AssertionError("Expected <" + expected + "> but was <" + actual + ">");
        }
    }
    public static void assertNotNull(Object obj) {
        if (obj == null) throw new AssertionError("Expected non-null");
    }
    public static void assertNull(Object obj) {
        if (obj != null) throw new AssertionError("Expected null but was <" + obj + ">");
    }
    public static void fail(String msg) {
        throw new AssertionError(msg);
    }
}
EOF

cat > "$SHIM_SRC/org/junit/Runner.java" <<'EOF'
package org.junit;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
public class Runner {
    public static void main(String[] args) throws Exception {
        int passed = 0;
        int failed = 0;
        for (String clsName : args) {
            Class<?> cls = Class.forName(clsName);
            for (Method m : cls.getDeclaredMethods()) {
                if (m.isAnnotationPresent(Test.class)) {
                    Object instance = cls.getDeclaredConstructor().newInstance();
                    try {
                        m.invoke(instance);
                        System.out.println("PASS " + cls.getSimpleName() + "." + m.getName());
                        passed++;
                    } catch (InvocationTargetException e) {
                        System.err.println("FAIL " + cls.getSimpleName() + "." + m.getName() + ": " + e.getCause());
                        e.getCause().printStackTrace(System.err);
                        failed++;
                    }
                }
            }
        }
        System.out.println("Summary: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
EOF

javac -source 17 -target 17 -d "$CLASSES" \
    "$SHIM_SRC/org/junit/Test.java" \
    "$SHIM_SRC/org/junit/Assert.java" \
    "$SHIM_SRC/org/junit/Runner.java"

KOTLIN_LIBS="$KOTLIN_LIB/kotlin-compiler-embeddable-$KOTLIN_VERSION.jar"
for extra in kotlin-stdlib kotlin-daemon-embeddable kotlin-script-runtime \
    kotlinx-coroutines-core-jvm trove4j annotations; do
    for jar in "$KOTLIN_LIB/$extra-"*.jar; do
        [ -f "$jar" ] && KOTLIN_LIBS="$KOTLIN_LIBS:$jar"
    done
done

find "$APP/src/main/java/com/hotdrop/android/core" \
     "$APP/src/main/java/com/hotdrop/android/server" \
     "$APP/src/main/java/com/hotdrop/android/net/InternetSignalingClient.kt" \
     "$APP/src/test/java" \
     -name '*.kt' > "$TEST_BUILD/sources.txt"

java -Xmx2g -cp "$KOTLIN_LIBS" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -no-stdlib \
    -jvm-target 17 \
    -classpath "$CLASSES:$KOTLIN_STDLIB" \
    -d "$CLASSES" \
    @"$TEST_BUILD/sources.txt"

java -cp "$CLASSES:$KOTLIN_STDLIB" org.junit.Runner \
    com.hotdrop.android.CoreProtocolTest \
    com.hotdrop.android.LocalServerIntegrationTest
