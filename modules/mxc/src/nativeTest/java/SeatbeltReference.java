package acceptance.platform;

import static acceptance.platform.PlatformNative.*;
import static java.lang.foreign.MemorySegment.NULL;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.nio.charset.StandardCharsets.UTF_8;

import acceptance.parity.Observations;
import io.github.izuloom.korda.mxc.config.JsonValue;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Measures Seatbelt with the installed library's raw C ABI. */
@SuppressWarnings("restricted")
public final class SeatbeltReference {
    private static final AtomicInteger PRESENTATIONS = new AtomicInteger();

    /** Prevents construction of the command-line probe. */
    private SeatbeltReference() {}

    /** Verifies runtime and telemetry discovery and emits process observations for SDK comparison. */
    public static void main(String[] args) throws Throwable {
        try (var abi = new PlatformNative(Path.of(args[0]), false)) {
            require(text(abi.pointer("mxc_version", new MemoryLayout[0])).equals(args[3]), "Unexpected native version");
            discovery(abi);
            scenarios(abi, Path.of(args[1]), args[2]);
        }
    }

    /** Verifies both discovery methods and the platform's not-applicable consent behavior. */
    private static void discovery(PlatformNative abi) throws Throwable {
        var support = object(abi.owned(abi.pointer("mxc_platform_support_json", new MemoryLayout[0])));
        var backends = (JsonValue.ArrayValue) JsonValue.parse(abi.owned(
                abi.pointer("mxc_available_backends_json", new MemoryLayout[0])));
        require(((JsonValue.BooleanValue) support.get("isSupported")).value()
                && strings(support.get("availableMethods")).contains("seatbelt")
                && backends.values().stream().anyMatch(item ->
                field(((JsonValue.ObjectValue) item).values(), "backend").equals("seatbelt")),
                "The native discovery surfaces must advertise Seatbelt");
        for (String entry : List.of("consent", "policy")) {
            require(abi.outString("mxc_telemetry_get_" + entry, new MemoryLayout[0]).equals("not-applicable"),
                    "Unexpected native macOS telemetry " + entry);
        }
        var consent = object(abi.outString("mxc_telemetry_get_consent_status", new MemoryLayout[0]));
        require(field(consent, "effectiveState").equals("not-applicable") && field(consent, "policy").equals("not-applicable"),
                "Unexpected native macOS telemetry snapshot");
        var presenter = MethodHandles.lookup().findStatic(SeatbeltReference.class, "present",
                MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class));
        var callback = LINKER.upcallStub(presenter, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS), abi.arena);
        var outcome = object(abi.outString("mxc_telemetry_request_consent",
                new MemoryLayout[] {ADDRESS, ADDRESS, ADDRESS}, NULL, callback, NULL));
        require(field(outcome, "result").equals("notApplicable") && PRESENTATIONS.get() == 0,
                "macOS must not present a consent prompt");
        require(field(object(abi.outString("mxc_telemetry_withdraw_consent", new MemoryLayout[0])),
                "result").equals("notApplicable"), "Unexpected macOS telemetry withdrawal");
        var needsPrompt = abi.arena.allocate(JAVA_INT);
        needsPrompt.set(JAVA_INT, 0, -1);
        requireSuccess(abi.status("mxc_telemetry_needs_consent_prompt", new MemoryLayout[] {ADDRESS}, needsPrompt),
                "mxc_telemetry_needs_consent_prompt");
        require(needsPrompt.get(JAVA_INT, 0) == 0, "macOS returned an unexpected consent prompt");
    }

    /** Counts any unexpected invocation by the non-Windows consent binding. */
    private static int present(MemorySegment prompt, MemorySegment context) {
        PRESENTATIONS.incrementAndGet();
        return -1;
    }

    /** Checks raw bytes, exit codes, PTY resize and file allow/deny behavior. */
    private static void scenarios(PlatformNative abi, Path marker, String readCommand) throws Throwable {
        var separate = abi.capture(request("seatbelt", "/bin/sh -c 'echo out; echo err >&2; exit 7'", 10000), false, EMPTY);
        separate.expect("separate", 7, false, "out\n".getBytes(UTF_8), "err\n".getBytes(UTF_8));
        System.out.println(separate.row("separate"));
        var data = Observations.sequence(131072);
        var binary = abi.capture(request("process", "/bin/cat", 10000), false, data);
        binary.expect("binary", 0, false, data, EMPTY);
        System.out.println(binary.row("binary"));
        var pty = abi.capture(request("seatbelt", "/bin/stty -echo; /bin/stty size; read line; /bin/stty size", 10000),
                true, "x\n".getBytes(UTF_8));
        require(pty.exitCode() == 0 && !pty.timedOut() && pty.stderr().length == 0
                        && new String(pty.stdout(), UTF_8).lines().anyMatch("37 92"::equals),
                "Seatbelt PTY did not observe the requested size");
        System.out.println(pty.row("pty"));
        var timed = abi.capture(request("seatbelt", "/bin/sleep 10", 200), false, EMPTY);
        timed.expect("timeout", -1, true, EMPTY, EMPTY);
        System.out.println(timed.row("timeout"));
        abi.spawn("{}", false, MALFORMED);
        abi.spawn(request("bubblewrap", "/usr/bin/true", 10000), false, UNSUPPORTED);
        for (boolean allow : new boolean[] {true, false}) {
            var name = allow ? "read-allowed" : "read-denied";
            var policy = new java.util.HashMap<>(object(request("process", readCommand, 10000)));
            policy.put("filesystem", Observations.value(Map.of(
                    allow ? "readonlyPaths" : "deniedPaths", List.of(marker.toString()))));
            var result = abi.capture(new JsonValue.ObjectValue(policy).toJson(), false, EMPTY);
            if (allow) result.expect(name, 0, false, Files.readAllBytes(marker), EMPTY);
            else require(result.exitCode() != 0 && !result.timedOut() && result.stdout().length == 0
                    && result.stderr().length > 0, "Seatbelt returned no file denial");
            System.out.println(result.row(name));
        }
    }

    /** Builds the exact request consumed by the raw C ABI. */
    private static String request(String containment, String command, int timeoutMillis) {
        return Observations.value(Map.of(
                "version", "1.0.0", "containment", containment,
                "process", Map.of("commandLine", command, "timeout", timeoutMillis))).toJson();
    }
}
