package io.github.izuloom.korda.mxc.internal.ffi.generated;

import java.lang.foreign.AddressLayout;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Compares the real generated Java binding with the reviewed C ABI and native error lifecycle. */
@SuppressWarnings("restricted")
public final class AbiNativeProbe {
    /** Prevents construction of the command-line ABI fixture. */
    private AbiNativeProbe() {}

    /** Verifies constants, descriptors, layouts and ownership against a matching native build. */
    public static void main(String[] arguments) throws Exception {
        var expected = Files.readAllLines(Path.of(arguments[0]));
        boolean windows = Boolean.parseBoolean(arguments[2]);
        for (String row : expected) {
            String[] value = row.split("\t");
            String label = value[1];
            switch (value[0]) {
                case "function" -> function(label, Arrays.copyOfRange(value, 2, value.length));
                case "constant" -> require(NativeGateway.constant(label) == Integer.parseInt(value[2]), label + " changed");
                case "struct" -> {
                    var layout = NativeGateway.layout(label);
                    require(layout.byteSize() == Long.parseLong(value[2]) && layout.byteAlignment() == Long.parseLong(value[3]),
                            label + " size or alignment changed");
                    require(!Modifier.isPublic(Class.forName(AbiNativeProbe.class.getPackageName() + "." + label).getModifiers()),
                            label + " exposes an internal ABI type");
                }
                case "field" -> require(NativeGateway.offset(label, value[2]) == Long.parseLong(value[3]),
                        label + "." + value[2] + " offset changed");
                default -> throw new AssertionError("Unknown ABI record " + row);
            }
        }
        require(!Modifier.isPublic(MxcAbi.class.getModifiers()) && !Modifier.isPublic(MxcAbi$shared.class.getModifiers())
                        && !Modifier.isPublic(MxcTelemetryConsentPresenter.class.getModifiers()),
                "Generated native declarations must remain internal");
        require(NativeGateway.consentDescriptor().equals(
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS)),
                "Native consent callback descriptor drifted");
        require(NativeGateway.mxc_version().reinterpret(32).getString(0).equals(arguments[1]), "Wrong native ABI version");
        for (int i = 0; i < 256; i++) malformed(windows);
        System.out.println("Generated FFM carriers, C layouts, offsets, constants and 256 owned native errors passed");
    }

    /** Verifies native carrier width and actual symbol resolution independently of the Java signature. */
    private static void function(String name, String[] signature) {
        var actual = NativeGateway.descriptor(name);
        List<MemoryLayout> arguments = new ArrayList<>();
        for (int i = 1; i < signature.length; i++) arguments.add(carrier(signature[i]));
        var result = signature[0].equals("void") ? null : carrier(signature[0]);
        var expected = result == null ? FunctionDescriptor.ofVoid(arguments.toArray(MemoryLayout[]::new))
                : FunctionDescriptor.of(result, arguments.toArray(MemoryLayout[]::new));
        require(NativeGateway.handle(name).type().equals(expected.toMethodType()), name + " handle changed");
        require(actual.argumentLayouts().stream().map(AbiNativeProbe::withoutPointee).toList().equals(arguments),
                name + " argument layout changed");
        require(java.util.Objects.equals(actual.returnLayout().map(AbiNativeProbe::withoutPointee).orElse(null), result),
                name + " return layout changed");
    }

    /** Removes the optional jextract pointee metadata while retaining the actual pointer carrier. */
    private static MemoryLayout withoutPointee(MemoryLayout layout) {
        return layout instanceof AddressLayout address ? address.withoutTargetLayout().withoutName() : layout.withoutName();
    }

    /** Maps the C ABI's reviewed scalar and pointer declarations to Java 25 layouts. */
    private static MemoryLayout carrier(String type) {
        if (type.startsWith("*") || type.equals("MxcTelemetryConsentPresenter")) return ValueLayout.ADDRESS;
        return switch (type) {
            case "i32", "u32" -> ValueLayout.JAVA_INT;
            case "u16" -> ValueLayout.JAVA_SHORT;
            case "usize", "isize" -> ValueLayout.JAVA_LONG;
            default -> throw new AssertionError("Unreviewed FFM carrier " + type);
        };
    }

    /** Exercises malformed request rejection and clearing of owned native errors. */
    private static void malformed(boolean windows) {
        try (var arena = Arena.ofConfined()) {
            var request = arena.allocateFrom("{}");
            var out = arena.allocate(ValueLayout.ADDRESS);
            var error = arena.allocate(NativeGateway.layout("MxcErrorDetail"));
            try {
                require(NativeGateway.mxc_spawn_json(request, 0, out, error) == 1, "Malformed request status changed");
                hasOwnedFailure(out, error);
            } finally {
                NativeGateway.mxc_error_detail_free(error);
            }
            cleared(error);
            if (windows) {
                require(NativeGateway.mxc_probe_request_json(request).equals(MemorySegment.NULL),
                        "Legacy malformed Windows probe returned output");
                try {
                    require(NativeGateway.mxc_probe_request_json_with_error(request, out, error) == 1,
                            "Malformed Windows probe did not return status 1");
                    hasOwnedFailure(out, error);
                } finally {
                    NativeGateway.mxc_error_detail_free(error);
                }
                cleared(error);
            }
        }
    }

    /** Requires the failure to return no handle and an owned message. */
    private static void hasOwnedFailure(MemorySegment output, MemorySegment error) {
        require(output.get(ValueLayout.ADDRESS, 0).equals(MemorySegment.NULL), "Rejected input returned output");
        require(!error.get(ValueLayout.ADDRESS, 0).equals(MemorySegment.NULL), "Rejected input returned no native message");
    }

    /** Checks every owned error string was cleared by the destructor. */
    private static void cleared(MemorySegment error) {
        for (long offset = 0; offset < 32; offset += 8) {
            require(error.get(ValueLayout.ADDRESS, offset).equals(MemorySegment.NULL), "Error destructor did not clear field");
        }
    }

    /** Identifies the first contract mismatch and fails the probe. */
    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
