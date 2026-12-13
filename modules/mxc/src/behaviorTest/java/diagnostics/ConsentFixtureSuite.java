package io.github.izuloom.korda.mxc.internal.diagnostics;

import static io.github.izuloom.korda.mxc.tests.TestSupport.*;

import io.github.izuloom.korda.mxc.*;
import io.github.izuloom.korda.mxc.internal.errors.NativeStrings;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/** Separately labelled native-thread callback mechanism; actual Linux invokes no presenter. */
@SuppressWarnings({"restricted", "try"})
public final class ConsentFixtureSuite {
    /** Prevents construction of the standalone consent callback fixture runner. */
    private ConsentFixtureSuite() {}
    /**
     * Exercises the native consent presenter upcall and checks the result carried back to the C fixture.
     */
    public static void main(String[] arguments) throws Throwable {
        var lookup = SymbolLookup.libraryLookup(Path.of(System.getenv("MXC_TEST_CONSENT_FIXTURE")), Arena.global());
        MethodHandle invoke = Linker.nativeLinker().downcallHandle(lookup.find("fixture_present").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        String prompt = """
                {"resourceVersion":1,"locale":"en-US",
                "title":{"id":"title","text":"Title"},"body":{"id":"body","text":"Body"},
                "affirmativeLabel":{"id":"yes","text":"Yes"},"negativeLabel":{"id":"no","text":"No"},
                "learnMoreLabel":{"id":"learn","text":"Learn more"},"learnMoreUrl":"https://example.test/privacy"}
                """;
        AtomicInteger count = new AtomicInteger();
        for (ConsentDecision decision : ConsentDecision.values()) {
            for (int nativeThread = 0; nativeThread <= 1; nativeThread++) {
                try (Arena arena = Arena.ofConfined(); var registration = TelemetryAdapter.presentation(Optional.of(value -> {
                    count.incrementAndGet();
                    check(value.resourceVersion() == 1 && value.locale().equals("en-US") && value.title().text().equals("Title"),
                            "Native callback prompt copies all typed fields during its borrow");
                    return decision;
                }), arena)) {
                    MemorySegment text = NativeStrings.input(arena, prompt);
                    int actual = (int) invoke.invokeExact(registration.stub, registration.context, text, nativeThread);
                    int expected = switch (decision) { case YES -> 1; case NO -> 0; case DISMISSED -> 2; };
                    check(actual == expected, "Exact callback decision carrier on caller and foreign native threads");
                }
            }
        }
        check(count.get() == 6, "Fixture callback count is separate from actual Linux zero-callback evidence");
        try (Arena arena = Arena.ofConfined(); var registration = TelemetryAdapter.presentation(Optional.of(value -> {
            throw new AssertionError("controlled presenter failure");
        }), arena)) {
            MemorySegment text = NativeStrings.input(arena, prompt);
            check((int) invoke.invokeExact(registration.stub, registration.context, text, 1) == -1,
                    "Throwable never escapes a native-thread upcall");
            MemorySegment invalid = NativeStrings.input(arena, "{invalid");
            check((int) invoke.invokeExact(registration.stub, registration.context, invalid, 0) == -1,
                    "Malformed callback JSON returns presenter-error carrier");
            registration.close();
            check((int) invoke.invokeExact(registration.stub, registration.context, text, 0) == -1,
                    "Released callback context cannot call a retained presenter");
        }
        try (Arena arena = Arena.ofConfined(); var registration = TelemetryAdapter.presentation(Optional.empty(), arena)) {
            MemorySegment text = NativeStrings.input(arena, prompt);
            check((int) invoke.invokeExact(registration.stub, registration.context, text, 0) == -1,
                    "Headless registration returns a controlled presenter error if called by a fixture");
        }
        passed("Controlled C consent callback mechanism (not Linux engine UI behavior)");
    }
}
