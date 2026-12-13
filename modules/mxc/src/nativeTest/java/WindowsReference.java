package acceptance.platform;

import static acceptance.platform.PlatformNative.*;
import static java.lang.foreign.MemorySegment.NULL;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;
import static java.nio.charset.StandardCharsets.UTF_8;

import acceptance.parity.Observations;
import io.github.izuloom.korda.mxc.config.JsonValue;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Observes Windows ProcessContainer behavior through the installed library's unwrapped C ABI. */
@SuppressWarnings("restricted")
public final class WindowsReference {
    private static final List<String> SCENARIOS = List.of(
            "separate", "binary", "timeout", "timeout-exact", "read-allowed", "read-denied");
    private static final String SEPARATE_OUT = "out\r\n";
    private static final String SEPARATE_ERR = "err\r\n";
    private final Path fixtures;
    private final PlatformNative abi;
    private final List<String> observed = new ArrayList<>();
    private final List<String> presented = new ArrayList<>();
    private final List<Long> contexts = new ArrayList<>();

    /** Uses the caller's already verified DLL and deterministic C workload directory. */
    private WindowsReference(Path fixtures, PlatformNative abi) {
        this.fixtures = fixtures;
        this.abi = abi;
    }

    /** Records native discovery, errors, consent and process observations for SDK comparison. */
    public static void main(String[] args) throws Throwable {
        try (var abi = new PlatformNative(Path.of(args[0]), true)) {
            require(text(abi.pointer("mxc_version", new MemoryLayout[0])).equals(args[2]), "Unexpected native version");
            var suite = new WindowsReference(Path.of(args[1]), abi);
            suite.observe();
            suite.observed.forEach(System.out::println);
        }
    }

    /** Checks exact and default probes and selects positive cases according to the native result. */
    private void observe() throws Throwable {
        var support = object(abi.owned(abi.pointer("mxc_platform_support_json", new MemoryLayout[0])));
        var methods = strings(support.get("availableMethods"));
        boolean supported = ((JsonValue.BooleanValue) support.get("isSupported")).value();
        observed.add("support " + supported + " " + String.join(",", methods));
        var backends = (JsonValue.ArrayValue) JsonValue.parse(
                abi.owned(abi.pointer("mxc_available_backends_json", new MemoryLayout[0])));
        List<String> processCapabilities = List.of();
        boolean processListed = false;
        boolean sessionListed = false;
        for (JsonValue value : backends.values()) {
            var record = ((JsonValue.ObjectValue) value).values();
            var capabilities = strings(record.get("capabilities"));
            var backend = field(record, "backend");
            var tier = record.get("tier") instanceof JsonValue.StringValue item ? item.value() : "-";
            if (backend.equals("processcontainer")) {
                processListed = true;
                processCapabilities = capabilities;
            }
            if (backend.equals("isolation_session")) sessionListed = true;
            observed.add("backend " + backend + " " + tier + " " + String.join(",", capabilities));
        }
        var fallback = probe(null, SUCCESS);
        var control = document("separate");
        var exact = probe(control, SUCCESS);
        var foreign = control.replace("\"containment\":\"processcontainer\"", "\"containment\":\"bubblewrap\"");
        require(!foreign.equals(control), "The native control must explicitly select ProcessContainer");
        probe("{}", MALFORMED);
        probe(foreign, UNSUPPORTED);
        require(JsonValue.parse(fallback).equals(JsonValue.parse(
                abi.owned(abi.pointer("mxc_probe_request_json", new MemoryLayout[] {ADDRESS}, NULL)))),
                "Default C ABI probe differs from its compatibility entry point");
        require(processListed == methods.contains("processcontainer"), "Native discovery surfaces disagree");
        boolean available = object(exact).get("tier") instanceof JsonValue.StringValue;
        telemetry();
        abi.spawn("{}", false, MALFORMED);
        abi.spawn(foreign, false, UNSUPPORTED);
        observed.add("foreign-backend UNSUPPORTED_CONTAINMENT");
        if (available) {
            require(processListed && supported, "The available ProcessContainer must be discoverable");
            for (String scenario : SCENARIOS) {
                if (scenario.equals("read-denied") && !processCapabilities.contains("filesystemDeniedPaths")) continue;
                runScenario(scenario);
            }
            abi.spawn(control, true, UNSUPPORTED);
            observed.add("pty-unsupported UNSUPPORTED_CONTAINMENT");
            timeoutContract();
            captured("mxc_run_json", control, SUCCESS);
            opaqueStreams(document("binary"));
        } else {
            require(object(exact).get("error") instanceof JsonValue.StringValue reason && !reason.value().isBlank(),
                    "Unavailable ProcessContainer must expose a native reason");
            abi.spawn(control, false, UNAVAILABLE);
            observed.add("backend-unavailable BACKEND_UNAVAILABLE");
        }
        checkLifecycle(sessionListed);
        captured("mxc_run_json", "{}", MALFORMED);
    }

    /** Verifies status, result shape and ownership for the structured C probe. */
    private String probe(String document, int expected) throws Throwable {
        var output = abi.arena.allocate(ADDRESS);
        var detail = abi.arena.allocate(32, 8);
        var request = abi.request(document);
        try {
            int status = abi.status("mxc_probe_request_json_with_error", new MemoryLayout[] {ADDRESS, ADDRESS, ADDRESS},
                    request, output, detail);
            require(status == expected, "Probe returned " + status + ", expected " + expected + ": " + error(detail));
            var value = output.get(ADDRESS, 0);
            if (status != SUCCESS) {
                require(value.equals(NULL) && !error(detail).isEmpty(), "Rejected C probe omitted its structured error");
                require(abi.pointer("mxc_probe_request_json", new MemoryLayout[] {ADDRESS}, request).equals(NULL),
                        "Rejected legacy probe must return null");
                return "";
            }
            var json = abi.owned(value);
            var record = object(json);
            require(record.get("probes") instanceof JsonValue.ObjectValue
                            && record.get("warnings") instanceof JsonValue.ArrayValue,
                    "Native probe changed its record shape");
            clearedDetail(detail);
            return json;
        } finally {
            abi.release("mxc_error_detail_free", detail);
            clearedDetail(detail);
        }
    }

    /** Reads the exact request passed to both native C and SDK Dev calls. */
    private String document(String name) throws Exception {
        return Files.readString(fixtures.resolve(name + ".json"));
    }

    /** Validates a workload's literal behavior before emitting its native observation row. */
    private void runScenario(String scenario) throws Throwable {
        var input = scenario.equals("binary") ? Observations.sequence(131072) : EMPTY;
        var result = abi.capture(document(scenario), false, input);
        switch (scenario) {
            case "separate" -> result.expect(scenario, 7, false, SEPARATE_OUT.getBytes(UTF_8), SEPARATE_ERR.getBytes(UTF_8));
            case "binary" -> result.expect(scenario, 0, false, input, EMPTY);
            case "timeout", "timeout-exact" -> result.expect(scenario, -1, true, EMPTY, EMPTY);
            case "read-allowed" -> result.expect(scenario, 0, false, "mxc-windows-policy-control\r\n".getBytes(UTF_8), EMPTY);
            case "read-denied" -> result.expect(scenario, 5, false, EMPTY, "open failed\r\n".getBytes(UTF_8));
            default -> throw new AssertionError("Unexpected scenario " + scenario);
        }
        observed.add(result.row(scenario));
    }

    /** Verifies that a poll beyond the request deadline does not by itself kill a Windows child. */
    private void timeoutContract() throws Throwable {
        var sandbox = abi.spawn(document("timeout"), false, SUCCESS);
        try {
            Thread.sleep(750);
            var exit = abi.arena.allocate(JAVA_INT);
            var running = abi.arena.allocate(JAVA_INT);
            var timed = abi.arena.allocate(JAVA_INT);
            requireSuccess(abi.status("mxc_sandbox_try_wait", new MemoryLayout[] {ADDRESS, ADDRESS, ADDRESS, ADDRESS},
                    sandbox, exit, running, timed), "Poll beyond ProcessContainer timeout");
            require(running.get(JAVA_INT, 0) == 1 && timed.get(JAVA_INT, 0) == 0, "Polling expired the child");
            requireSuccess(abi.status("mxc_sandbox_kill_for_timeout", new MemoryLayout[] {ADDRESS}, sandbox),
                    "Request timeout termination");
            require(Arrays.equals(abi.waitFor(sandbox), new int[] {-1, 1}), "Native wait lost the timeout reason");
        } finally {
            abi.status("mxc_sandbox_kill", new MemoryLayout[] {ADDRESS}, sandbox);
            abi.release("mxc_sandbox_free", sandbox);
        }
    }

    /** Copies the borrowed consent prompt and dismisses it through the native callback. */
    private int dismiss(MemorySegment prompt, MemorySegment context) {
        // An upcall cannot propagate a Java exception into native code.
        try {
            presented.add(text(prompt));
            contexts.add(context.address());
            return 2;
        } catch (RuntimeException | AssertionError failure) {
            return -1;
        }
    }

    /** Compares the snapshot and callback contract without persisting a consent change. */
    private void telemetry() throws Throwable {
        var consent = abi.outString("mxc_telemetry_get_consent", new MemoryLayout[0]);
        var policy = abi.outString("mxc_telemetry_get_policy", new MemoryLayout[0]);
        var snapshot = object(abi.outString("mxc_telemetry_get_consent_status", new MemoryLayout[0]));
        require(List.of("granted", "denied", "undetermined").contains(consent)
                        && List.of("allowed", "blocked", "unrestricted").contains(policy)
                        && field(snapshot, "effectiveState").equals(consent) && field(snapshot, "policy").equals(policy),
                "Individual telemetry reads differ from the native snapshot");
        var prompt = abi.arena.allocate(JAVA_INT);
        prompt.set(JAVA_INT, 0, -1);
        requireSuccess(abi.status("mxc_telemetry_needs_consent_prompt", new MemoryLayout[] {ADDRESS}, prompt),
                "Native consent prompt query");
        int needsPrompt = prompt.get(JAVA_INT, 0);
        require(needsPrompt == 0 || needsPrompt == 1, "The consent query must return a boolean");
        var dismiss = MethodHandles.lookup().findVirtual(WindowsReference.class, "dismiss",
                MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class)).bindTo(this);
        var callback = LINKER.upcallStub(dismiss, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS), abi.arena);
        var outcome = new java.util.HashMap<>(object(abi.outString("mxc_telemetry_request_consent",
                new MemoryLayout[] {ADDRESS, ADDRESS, ADDRESS}, abi.request("en-US"), callback, prompt)));
        var action = ((JsonValue.StringValue) outcome.remove("result")).value();
        var expected = policy.equals("blocked") ? "policyBlocked" : consent.equals("granted") ? "alreadyGranted" : "dismissed";
        require(outcome.equals(snapshot) && action.equals(expected) && presented.size() == (action.equals("dismissed") ? 1 : 0),
                "Dismissing consent changed state or unexpectedly requested a prompt");
        for (int i = 0; i < presented.size(); i++) {
            var value = object(presented.get(i));
            require(contexts.get(i) == prompt.address() && field(value, "locale").equals("en-US")
                            && !field(((JsonValue.ObjectValue) value.get("title")).values(), "text").isBlank(),
                    "Consent callback lost the borrowed prompt or original context");
        }
        observed.add("telemetry " + consent + " " + policy + " " + (needsPrompt == 1) + " " + action + " " + presented.size());
    }

    /** Checks captured C-string ownership for success and input refusal. */
    private void captured(String name, String document, int expected) throws Throwable {
        var result = abi.arena.allocate(80, 8);
        try {
            int status = abi.status(name, new MemoryLayout[] {ADDRESS, JAVA_INT, ADDRESS}, abi.request(document), 0, result);
            require(status == expected && result.get(JAVA_INT, 0) == expected, name + " returned an incorrect status");
            if (expected == SUCCESS) {
                require(result.get(JAVA_INT, 4) == 7 && result.get(JAVA_INT, 8) == 0
                                && text(result.get(ADDRESS, 16)).equals(SEPARATE_OUT)
                                && text(result.get(ADDRESS, 24)).equals(SEPARATE_ERR),
                        "Native captured exit or C strings differ from the literal workload");
                clearedDetail(result.asSlice(32, 32));
            } else {
                require(!error(result.asSlice(32, 32)).isEmpty()
                                && result.get(ADDRESS, 16).equals(NULL) && result.get(ADDRESS, 24).equals(NULL),
                        "Rejected captured request left output strings or omitted its error");
            }
        } finally {
            abi.release("mxc_run_result_free", result);
            clearedDetail(result.asSlice(32, 32));
            for (long offset : new long[] {16, 24, 64, 72}) {
                require(result.get(ADDRESS, offset).equals(NULL), "Captured result destructor left an owned field");
            }
        }
    }

    /** Verifies malformed lifecycle modes and the production IsolationSession capability result. */
    private void checkLifecycle(boolean sessionAvailable) throws Throwable {
        var session = "{\"version\":\"1.0.0\",\"phase\":\"provision\",\"containment\":\"isolation_session\","
                + "\"network\":{\"egress\":{\"default\":\"allow\"},\"ingress\":{\"default\":\"allow\",\"hostLoopback\":\"allow\"}}}";
        dryRun("{}", MALFORMED);
        dryRun(session, sessionAvailable ? SUCCESS : UNAVAILABLE);
        captured("mxc_run_state_aware_exec_json", "{}", MALFORMED);
        for (String name : List.of("mxc_exec_state_aware_json", "mxc_exec_state_aware_capture_json",
                "mxc_exec_state_aware_for_run_json", "mxc_state_aware_exec_pty", "mxc_exec_state_aware_attached_json")) {
            var output = abi.arena.allocate(8, 8);
            var detail = abi.arena.allocate(32, 8);
            try {
                var bad = abi.request("{}");
                int result = name.equals("mxc_state_aware_exec_pty")
                        ? abi.status(name, new MemoryLayout[] {ADDRESS, JAVA_INT, JAVA_SHORT, JAVA_SHORT, ADDRESS, ADDRESS},
                                bad, 0, (short) 24, (short) 80, output, detail)
                        : abi.status(name, new MemoryLayout[] {ADDRESS, JAVA_INT, ADDRESS, ADDRESS}, bad, 0, output, detail);
                require(result == MALFORMED && !error(detail).isEmpty(), "Missing malformed lifecycle error from " + name);
                if (!name.endsWith("attached_json")) require(output.get(ADDRESS, 0).equals(NULL), "Rejected lifecycle returned a handle");
            } finally {
                abi.release("mxc_error_detail_free", detail);
                clearedDetail(detail);
            }
        }
    }

    /** Verifies that a dry-run result owns either the expected response or an error. */
    private void dryRun(String request, int expected) throws Throwable {
        var result = abi.arena.allocate(48, 8);
        var detail = result.asSlice(16, 32);
        try {
            int status = abi.status("mxc_run_state_aware_json", new MemoryLayout[] {ADDRESS, JAVA_INT, JAVA_INT, ADDRESS},
                    abi.request(request), 1, 0, result);
            require(status == expected && result.get(JAVA_INT, 0) == expected, "Unexpected lifecycle dry-run status");
            var response = result.get(ADDRESS, 8);
            if (status == SUCCESS) {
                require(JsonValue.parse(text(response)).equals(JsonValue.parse("{\"result\":{}}")), "Unexpected dry-run response");
                clearedDetail(detail);
            } else {
                require(response.equals(NULL) && !error(detail).isEmpty(), "Rejected lifecycle dry run has no structured error");
            }
        } finally {
            abi.release("mxc_state_aware_result_free", result);
            require(result.get(ADDRESS, 8).equals(NULL), "Dry-run cleanup left its response owned");
            clearedDetail(detail);
        }
    }

    /** Confirms single transfer, binary round trip, repeated close, terminal polling and owned JSON. */
    private void opaqueStreams(String request) throws Throwable {
        var sandbox = abi.spawn(request, false, SUCCESS);
        var closers = new ArrayList<MemorySegment>();
        var abiAddress = new MemoryLayout[] {ADDRESS};
        MemorySegment input = NULL;
        MemorySegment output = NULL;
        MemorySegment stderr = NULL;
        try {
            require(abi.status("mxc_sandbox_id", abiAddress, sandbox) != 0, "Native sandbox omitted its process ID");
            for (String direction : List.of("stdout", "stderr")) {
                var closer = abi.pointer("mxc_sandbox_" + direction + "_closer", abiAddress, sandbox);
                if (!closer.equals(NULL)) closers.add(closer);
            }
            output = takeStream(sandbox, "stdout");
            stderr = takeStream(sandbox, "stderr");
            input = takeStream(sandbox, "stdin");
            var payload = Observations.sequence(256);
            var pending = abi.arena.allocateFrom(JAVA_BYTE, payload);
            var length = abi.arena.allocate(JAVA_LONG);
            while (pending.byteSize() > 0) {
                requireSuccess(abi.status("mxc_stream_write", new MemoryLayout[] {ADDRESS, ADDRESS, JAVA_LONG, ADDRESS},
                        input, pending, pending.byteSize(), length), "Opaque write");
                long wrote = length.get(JAVA_LONG, 0);
                require(wrote > 0 && wrote <= pending.byteSize(), "Opaque write made no progress");
                pending = pending.asSlice(wrote);
            }
            requireSuccess(abi.status("mxc_stream_flush", abiAddress, input), "Opaque flush");
            abi.release("mxc_write_stream_free", input);
            input = NULL;
            require(Arrays.equals(readStream(output, payload.length), payload) && readStream(stderr, 0).length == 0,
                    "Opaque read did not preserve the literal data");
            require(Arrays.equals(abi.waitFor(sandbox), new int[] {0, 0}), "Opaque stream child failed");
            for (var closer : closers) {
                requireSuccess(abi.status("mxc_stream_closer_close", abiAddress, closer), "Opaque stream close");
                requireSuccess(abi.status("mxc_stream_closer_close", abiAddress, closer), "Repeated opaque stream close");
            }
            var exit = abi.arena.allocate(JAVA_INT);
            var running = abi.arena.allocate(JAVA_INT);
            var timed = abi.arena.allocate(JAVA_INT);
            requireSuccess(abi.status("mxc_sandbox_try_wait", new MemoryLayout[] {ADDRESS, ADDRESS, ADDRESS, ADDRESS},
                    sandbox, exit, running, timed), "Opaque stream poll after wait");
            require(exit.get(JAVA_INT, 0) == 0 && running.get(JAVA_INT, 0) == 0 && timed.get(JAVA_INT, 0) == 0,
                    "Poll after wait did not preserve the terminal state");
            for (String name : List.of("mxc_sandbox_output_metadata_json", "mxc_sandbox_warnings_json")) {
                var result = abi.arena.allocate(ADDRESS);
                requireSuccess(abi.status(name, new MemoryLayout[] {ADDRESS, ADDRESS}, sandbox, result), name);
                var pointer = result.get(ADDRESS, 0);
                if (!pointer.equals(NULL)) {
                    var contents = JsonValue.parse(abi.owned(pointer));
                    require(name.contains("warnings") ? contents instanceof JsonValue.ArrayValue
                            : contents instanceof JsonValue.ObjectValue, "Unexpected native JSON shape for " + name);
                }
            }
        } finally {
            abi.status("mxc_sandbox_kill", abiAddress, sandbox);
            if (!input.equals(NULL)) abi.release("mxc_write_stream_free", input);
            if (!output.equals(NULL)) abi.release("mxc_read_stream_free", output);
            if (!stderr.equals(NULL)) abi.release("mxc_read_stream_free", stderr);
            for (var closer : closers) abi.release("mxc_stream_closer_free", closer);
            abi.release("mxc_sandbox_free", sandbox);
        }
    }

    /** Transfers a stream once and requires that a repeated transfer return null. */
    private MemorySegment takeStream(MemorySegment sandbox, String direction) throws Throwable {
        var name = "mxc_sandbox_take_" + direction;
        var signature = new MemoryLayout[] {ADDRESS};
        var stream = abi.pointer(name, signature, sandbox);
        require(!stream.equals(NULL), "Missing " + direction + " stream");
        require(abi.pointer(name, signature, sandbox).equals(NULL), "Repeated native stream transfer " + direction);
        return stream;
    }

    /** Reads a bounded native stream until the C ABI reports EOF. */
    private byte[] readStream(MemorySegment stream, int maximum) throws Throwable {
        var output = new ByteArrayOutputStream();
        var buffer = abi.arena.allocate(256);
        var count = abi.arena.allocate(JAVA_LONG);
        for (;;) {
            requireSuccess(abi.status("mxc_stream_read", new MemoryLayout[] {ADDRESS, ADDRESS, JAVA_LONG, ADDRESS},
                    stream, buffer, buffer.byteSize(), count), "Opaque read");
            long size = count.get(JAVA_LONG, 0);
            if (size == 0) return output.toByteArray();
            require(size > 0 && output.size() + size <= maximum, "Unexpected opaque stream output");
            output.writeBytes(buffer.asSlice(0, size).toArray(JAVA_BYTE));
        }
    }
}
