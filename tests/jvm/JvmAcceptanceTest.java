package acceptance.jvm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.dev.MxcDev;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** JUnit 6 composition of independently owned product behavior and fault suites. */
public final class JvmAcceptanceTest {
    @Test
    void realPackagedIdentityAndClosedQueries() {
        Mxc client = Mxc.create();
        var runtime = client.runtimeInfo();
        try (client) {
            assertEquals("1.1.0", runtime.nativeVersion());
            client.availableBackends();
            client.platformSupport();
            client.telemetry().consentStatus();
            MxcDev.attach(client);
        }
        assertEquals(runtime, client.runtimeInfo());
        assertEquals(ErrorCode.CLOSED, assertThrows(MxcException.class, client::platformSupport).code());
        assertEquals(ErrorCode.CLOSED, assertThrows(MxcException.class, client::availableBackends).code());
        assertEquals(ErrorCode.CLOSED, assertThrows(MxcException.class, () -> MxcDev.attach(client)).code());
    }

    @TestFactory
    Stream<DynamicTest> completeOwnedJvmMatrix() {
        List<DynamicTest> tests = new ArrayList<>();
        tests.add(dynamicTest("public declarations and values", () -> command("tests/api/check.py")));
        tests.add(dynamicTest("all Schema rows and bounded codecs", () -> command("tests/schema/check.py", "--jvm-only")));
        tests.add(dynamicTest("explicit Dev scope and borrowed client", () -> command("tests/dev/check.py", "--jvm-only")));
        for (String suite : List.of("ownership", "errors", "platform", "telemetry", "streams", "async", "pty", "container", "process", "policy"))
            tests.add(dynamicTest("owned JVM suite " + suite, () -> command("tests/lifetime/run_suite.py", "--suite", suite)));
        return tests.stream();
    }

    private static void command(String... arguments) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(System.getProperty("mxc.python"));
        command.addAll(List.of(arguments));
        int result = new ProcessBuilder(command).directory(Path.of(System.getProperty("mxc.root")).toFile())
                .inheritIO().start().waitFor();
        if (result == 2) throw new BlockedGate("Required host/backend prerequisite unavailable: " + String.join(" ", arguments));
        assertEquals(0, result, "Owned test driver failed: " + String.join(" ", arguments));
    }

    /** Explicit prerequisite absence remains a failed acceptance result, not a skipped test. */
    static final class BlockedGate extends AssertionError {
        private static final long serialVersionUID = 1L;
        BlockedGate(String reason) { super(reason); }
    }
}
