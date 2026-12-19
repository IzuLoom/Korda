package io.github.izuloom.korda.signalr.internal.binding;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.Arguments;
import io.github.izuloom.korda.signalr.CancellationSource;
import io.github.izuloom.korda.signalr.CancellationToken;
import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubArguments;
import io.github.izuloom.korda.signalr.HubAudience;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubClients;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubConnection;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubException;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubGroups;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.HubLifecycle;
import io.github.izuloom.korda.signalr.HubMethod;
import io.github.izuloom.korda.signalr.HubStream;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.spi.BodyTooLargeException;
import io.github.izuloom.korda.signalr.spi.Exchange;
import io.github.izuloom.korda.signalr.spi.Format;
import io.github.izuloom.korda.signalr.spi.SocketListener;
import io.github.izuloom.korda.signalr.spi.SocketWriter;
import io.github.izuloom.korda.signalr.spi.TransportRequest;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Audits the exact 40-class public surface, class-file version 71.0, constructors, members, enums, records,
 * and independent Java 27 positive and negative consumer compilation against SR-API.
 */
final class PublicSurfaceAuditTest {

    private static final String ROOT_PKG = "io.github.izuloom.korda.signalr";
    private static final String SPI_PKG = "io.github.izuloom.korda.signalr.spi";

    private static final Set<String> EXPECTED_PUBLIC_CLASS_NAMES = Set.of(
            ROOT_PKG + ".HubValue",
            ROOT_PKG + ".HubValue$Null",
            ROOT_PKG + ".HubValue$Bool",
            ROOT_PKG + ".HubValue$Text",
            ROOT_PKG + ".HubValue$Int",
            ROOT_PKG + ".HubValue$Decimal",
            ROOT_PKG + ".HubValue$Binary",
            ROOT_PKG + ".HubValue$Sequence",
            ROOT_PKG + ".HubValue$ObjectValue",
            ROOT_PKG + ".HubCodec",
            ROOT_PKG + ".HubCodecs",
            ROOT_PKG + ".ServerOptions",
            ROOT_PKG + ".SignalRServer",
            ROOT_PKG + ".HubEndpoint",
            ROOT_PKG + ".HubEndpoint$Builder",
            ROOT_PKG + ".HubIdentity",
            ROOT_PKG + ".HubAccess",
            ROOT_PKG + ".HubLifecycle",
            ROOT_PKG + ".HubConnection",
            ROOT_PKG + ".HubCall",
            ROOT_PKG + ".Arguments",
            ROOT_PKG + ".HubArguments",
            ROOT_PKG + ".HubMethod",
            ROOT_PKG + ".HubStream",
            ROOT_PKG + ".CancellationToken",
            ROOT_PKG + ".CancellationToken$Registration",
            ROOT_PKG + ".CancellationSource",
            ROOT_PKG + ".HubAudience",
            ROOT_PKG + ".HubAudience$Kind",
            ROOT_PKG + ".HubClients",
            ROOT_PKG + ".HubGroups",
            ROOT_PKG + ".HubException",
            ROOT_PKG + ".HubFailure",
            ROOT_PKG + ".HubFailure$Code",
            SPI_PKG + ".TransportRequest",
            SPI_PKG + ".Exchange",
            SPI_PKG + ".Format",
            SPI_PKG + ".SocketListener",
            SPI_PKG + ".SocketWriter",
            SPI_PKG + ".BodyTooLargeException"
    );

    /**
     * Verifies the compiled output contains exactly 40 classes across the root and SPI packages, with no stray
     * synthetic classes and every class file at version 71.0.
     *
     * @throws IOException if class files cannot be enumerated or read
     */
    @Test
    void exactFortyPublicClassesAtVersion71() throws IOException {
        Path classesRoot = resolveMainClassesRoot();
        Set<String> discovered = new TreeSet<>();
        Path rootDir = classesRoot.resolve("io/github/izuloom/korda/signalr");
        try (var stream = Files.list(rootDir)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".class"))
                    .forEach(p -> {
                        String file = p.getFileName().toString();
                        discovered.add(ROOT_PKG + "." + file.substring(0, file.length() - 6));
                        assertClassVersion71(p);
                    });
        }
        Path spiDir = rootDir.resolve("spi");
        try (var stream = Files.list(spiDir)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".class"))
                    .forEach(p -> {
                        String file = p.getFileName().toString();
                        discovered.add(SPI_PKG + "." + file.substring(0, file.length() - 6));
                        assertClassVersion71(p);
                    });
        }
        assertEquals(40, EXPECTED_PUBLIC_CLASS_NAMES.size());
        assertEquals(new TreeSet<>(EXPECTED_PUBLIC_CLASS_NAMES), discovered,
                "Root and SPI packages must contain exactly the 40 specified public classes");
    }

    /**
     * Verifies public constructors, zero public non-enum fields, zero checked exceptions, enum constant order,
     * sealed permitted subtypes, and record components across all public types.
     *
     * @throws ClassNotFoundException if any expected public type cannot be loaded
     */
    @Test
    void exactConstructorsMembersEnumsRecordsAndCheckedExceptions() throws ClassNotFoundException {
        for (String name : EXPECTED_PUBLIC_CLASS_NAMES) {
            Class<?> type = Class.forName(name);
            assertTrue(Modifier.isPublic(type.getModifiers()), name + " must be public");
            assertEquals(0, type.getAnnotations().length, name + " must declare no runtime annotations");
            for (Field f : type.getDeclaredFields()) {
                if (Modifier.isPublic(f.getModifiers())) {
                    assertTrue(f.isEnumConstant(), "Unexpected public field " + name + "." + f.getName());
                }
            }
            for (Method m : type.getDeclaredMethods()) {
                if (Modifier.isPublic(m.getModifiers())) {
                    assertEquals(0, m.getExceptionTypes().length,
                            "Public method must not declare checked exceptions: " + name + "." + m.getName());
                }
            }
            for (Constructor<?> c : type.getDeclaredConstructors()) {
                if (Modifier.isPublic(c.getModifiers())) {
                    assertEquals(0, c.getExceptionTypes().length,
                            "Public constructor must not declare checked exceptions: " + name);
                }
            }
        }

        assertEquals(0, HubCodecs.class.getConstructors().length);
        assertEquals(0, SignalRServer.class.getConstructors().length);
        assertEquals(0, HubEndpoint.class.getConstructors().length);
        assertEquals(0, HubEndpoint.Builder.class.getConstructors().length);
        assertEquals(0, HubFailure.class.getConstructors().length);

        assertEquals(1, CancellationSource.class.getConstructors().length);
        assertEquals(0, CancellationSource.class.getConstructors()[0].getParameterCount());
        assertEquals(1, HubException.class.getConstructors().length);
        assertArrayEquals(new Class<?>[]{String.class}, HubException.class.getConstructors()[0].getParameterTypes());
        assertEquals(1, BodyTooLargeException.class.getConstructors().length);
        assertEquals(0, BodyTooLargeException.class.getConstructors()[0].getParameterCount());

        assertTrue(HubValue.class.isSealed());
        assertArrayEquals(
                new Class<?>[]{
                    HubValue.Null.class,
                    HubValue.Bool.class,
                    HubValue.Text.class,
                    HubValue.Int.class,
                    HubValue.Decimal.class,
                    HubValue.Binary.class,
                    HubValue.Sequence.class,
                    HubValue.ObjectValue.class
                },
                HubValue.class.getPermittedSubclasses());

        assertArrayEquals(new HubValue.Null[]{HubValue.Null.INSTANCE}, HubValue.Null.values());
        assertArrayEquals(
                new HubAudience.Kind[]{
                    HubAudience.Kind.ALL,
                    HubAudience.Kind.CONNECTIONS,
                    HubAudience.Kind.USERS,
                    HubAudience.Kind.GROUPS
                },
                HubAudience.Kind.values());
        assertArrayEquals(
                new HubFailure.Code[]{
                    HubFailure.Code.INVALID_ARGUMENT,
                    HubFailure.Code.UNAUTHORIZED,
                    HubFailure.Code.NOT_CONNECTED,
                    HubFailure.Code.DISCONNECTED,
                    HubFailure.Code.TIMEOUT,
                    HubFailure.Code.CANCELLED,
                    HubFailure.Code.OVERLOADED,
                    HubFailure.Code.PROTOCOL,
                    HubFailure.Code.CLIENT_ERROR,
                    HubFailure.Code.BINDING,
                    HubFailure.Code.INTERNAL
                },
                HubFailure.Code.values());
        assertArrayEquals(new Format[]{Format.TEXT, Format.BINARY}, Format.values());

        assertRecordComponents(ServerOptions.class,
                "handshakeTimeout", "keepAliveInterval", "clientTimeout",
                "maximumReceiveMessageBytes", "maximumParallelInvocationsPerClient",
                "streamBufferCapacity", "statefulReconnectBufferBytes");
        assertRecordComponents(HubIdentity.class,
                "authenticated", "issuer", "tenant", "subject", "userId", "claims", "expiresAt");
        assertRecordComponents(HubAudience.class, "kind", "ids", "excludedConnectionIds");
        assertRecordComponents(TransportRequest.class,
                "method", "httpVersion", "path", "query", "headers",
                "webSocketAvailable", "webSocketUpgrade", "identity");

        assertDeclaredPublicMethodNames(HubCodec.class, Set.of("decode", "encode"));
        assertDeclaredPublicMethodNames(HubCodecs.class,
                Set.of("value", "text", "bool", "int32", "int64", "binary", "nullable", "list"));
        assertDeclaredPublicMethodNames(SignalRServer.class,
                Set.of("create", "handle", "clients", "groups", "shutdown", "close"));
        assertDeclaredPublicMethodNames(HubEndpoint.class,
                Set.of("builder", "path", "statefulReconnect", "authenticationRefresh",
                        "closeOnAuthenticationExpiration"));
        assertDeclaredPublicMethodNames(HubEndpoint.Builder.class,
                Set.of("statefulReconnect", "authenticationRefresh", "closeOnAuthenticationExpiration",
                        "lifecycle", "method", "action", "stream", "build"));
        assertDeclaredPublicMethodNames(HubAccess.class,
                Set.of("allowConnection", "allowInvocation", "allowRefresh"));
        assertDeclaredPublicMethodNames(HubLifecycle.class, Set.of("connected", "disconnected"));
        assertDeclaredPublicMethodNames(HubConnection.class,
                Set.of("path", "connectionId", "identity", "aborted", "clients", "groups", "abort"));
        assertDeclaredPublicMethodNames(HubCall.class,
                Set.of("connection", "identity", "invocationId", "headers", "cancellation"));
        assertDeclaredPublicMethodNames(Arguments.class, Set.of("decode"));
        assertDeclaredPublicMethodNames(HubArguments.class, Set.of("next", "upload"));
        assertDeclaredPublicMethodNames(HubMethod.class, Set.of("invoke"));
        assertDeclaredPublicMethodNames(HubStream.class, Set.of("invoke"));
        assertDeclaredPublicMethodNames(CancellationToken.class, Set.of("isCancelled", "onCancel"));
        assertDeclaredPublicMethodNames(CancellationToken.Registration.class, Set.of("close"));
        assertDeclaredPublicMethodNames(CancellationSource.class, Set.of("token", "cancel", "close"));
        assertDeclaredPublicMethodNames(HubClients.class, Set.of("send", "invoke"));
        assertDeclaredPublicMethodNames(HubGroups.class, Set.of("add", "remove"));
        assertDeclaredPublicMethodNames(HubException.class, Set.of());
        assertDeclaredPublicMethodNames(HubFailure.class, Set.of("code"));
        assertDeclaredPublicMethodNames(Exchange.class,
                Set.of("request", "readBody", "cancelRead", "start", "write", "upgrade", "disconnected", "abort"));
        assertDeclaredPublicMethodNames(SocketListener.class, Set.of("onOpen", "onFragment", "onClose", "onError"));
        assertDeclaredPublicMethodNames(SocketWriter.class, Set.of("send", "close"));
        assertDeclaredPublicMethodNames(BodyTooLargeException.class, Set.of());
    }

    /**
     * Compiles and executes the SR-API independent Java 27 examples against the compiled main classes using
     * {@code --release 27}, and verifies that an invalid generic handler registration fails compilation.
     *
     * @param tempDir temporary directory for compiled consumer bytecode
     * @throws Exception if compilation or execution setup fails unexpectedly
     */
    @Test
    void independentJava27ExamplesCompileAndExecuteAndRejectInvalidGenericHandler(@TempDir Path tempDir)
            throws Exception {
        Path classesRoot = resolveMainClassesRoot();
        String positiveSource = """
                package consumer;

                import io.github.izuloom.korda.signalr.*;
                import java.time.Duration;
                import java.util.*;
                import java.util.concurrent.*;

                public final class PositiveConsumer {
                    public static HubEndpoint chat() {
                        HubAccess policy = new HubAccess() {
                            public boolean allowConnection(String path, HubIdentity id) {
                                return id.authenticated();
                            }
                            public boolean allowInvocation(HubCall call, String target) {
                                return call.identity().claims().getOrDefault("scope", List.of()).contains("chat");
                            }
                        };
                        HubCodec<String> text = HubCodecs.text();
                        return HubEndpoint.builder("/chat", policy)
                                .method("Echo", a -> a.next(text), text,
                                        (call, s) -> CompletableFuture.completedFuture(s))
                                .stream("Mirror", a -> a.upload(text), text, (call, input) -> input)
                                .build();
                    }

                    public static CompletionStage<String> requestName(HubCall call) {
                        HubConnection c = call.connection();
                        return c.clients().invoke(c.connectionId(), "Name", List.of(),
                                HubCodecs.text(), Duration.ofSeconds(5), call.cancellation());
                    }

                    public static CompletionStage<Void> announce(SignalRServer server, String connectionId) {
                        HubAudience room = new HubAudience(HubAudience.Kind.GROUPS, Set.of("room"), Set.of());
                        return server.groups("/chat").add(connectionId, "room").thenCompose(ignored ->
                                server.clients("/chat").send(room, "Notice", List.of(new HubValue.Text("ready"))));
                    }
                }
                """;

        Path positiveOut = tempDir.resolve("positive");
        Files.createDirectories(positiveOut);
        var positiveDiagnostics = compileJava27("consumer.PositiveConsumer", positiveSource, classesRoot, positiveOut);
        assertTrue(positiveDiagnostics.isEmpty(), "Expected clean compilation but got: " + positiveDiagnostics);

        Path consumerClass = positiveOut.resolve("consumer/PositiveConsumer.class");
        assertTrue(Files.isRegularFile(consumerClass));
        assertClassVersion71(consumerClass);

        try (URLClassLoader loader = new URLClassLoader(
                new URL[]{positiveOut.toUri().toURL()}, PublicSurfaceAuditTest.class.getClassLoader())) {
            Class<?> consumer = loader.loadClass("consumer.PositiveConsumer");
            HubEndpoint endpoint = (HubEndpoint) consumer.getMethod("chat").invoke(null);
            assertEquals("/chat", endpoint.path());
            assertFalse(endpoint.statefulReconnect());
            assertFalse(endpoint.authenticationRefresh());
            assertFalse(endpoint.closeOnAuthenticationExpiration());
        }

        String negativeSource = """
                package consumer;

                import io.github.izuloom.korda.signalr.*;
                import java.util.concurrent.CompletableFuture;

                public final class NegativeConsumer {
                    public static HubEndpoint broken(HubAccess access) {
                        HubCodec<String> text = HubCodecs.text();
                        return HubEndpoint.builder("/broken", access)
                                .method("Echo", a -> a.next(text), text,
                                        (call, s) -> CompletableFuture.completedFuture(42))
                                .build();
                    }
                }
                """;
        Path negativeOut = tempDir.resolve("negative");
        Files.createDirectories(negativeOut);
        var negativeDiagnostics = compileJava27("consumer.NegativeConsumer", negativeSource, classesRoot, negativeOut);
        assertFalse(negativeDiagnostics.isEmpty(),
                "Mismatched generic result codec (String) vs handler return (Integer) must fail compilation");
    }

    /**
     * Compiles a single in-memory Java source unit with {@code --release 27} and returns compiler error diagnostics.
     *
     * @param binaryName fully qualified binary class name
     * @param source Java source content
     * @param classpath main library classes directory
     * @param outputDir destination directory for compiled classes
     * @return list of error diagnostics (empty on success)
     * @throws IOException if the file manager fails to close
     */
    private static List<String> compileJava27(String binaryName, String source, Path classpath, Path outputDir)
            throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK 27 system JavaCompiler must be available");
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (var manager = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            JavaFileObject unit = new InMemorySource(binaryName, source);
            List<String> options = List.of(
                    "--release", "27",
                    "-proc:none",
                    "-classpath", classpath.toString(),
                    "-d", outputDir.toString()
            );
            Boolean ok = compiler.getTask(null, manager, diagnostics, options, null, List.of(unit)).call();
            List<String> errors = diagnostics.getDiagnostics().stream()
                    .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                    .map(d -> d.getLineNumber() + ": " + d.getMessage(null))
                    .toList();
            if (Boolean.TRUE.equals(ok)) {
                return List.of();
            }
            return errors.isEmpty() ? List.of("Compilation returned false without diagnostics") : errors;
        }
    }

    /**
     * Resolves the filesystem directory containing the compiled main classes for {@code :signalr}.
     *
     * @return path to the main classes root directory
     */
    private static Path resolveMainClassesRoot() {
        try {
            return Path.of(HubValue.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (Exception e) {
            throw new IllegalStateException("Cannot resolve main classes root", e);
        }
    }

    /**
     * Asserts that the given class file begins with the JDK 27 GA magic and version header {@code 71.0}.
     *
     * @param classFile path to a compiled {@code .class} file
     */
    private static void assertClassVersion71(Path classFile) {
        try {
            byte[] bytes = Files.readAllBytes(classFile);
            assertTrue(bytes.length >= 8, "Class file too short: " + classFile);
            byte[] header = Arrays.copyOf(bytes, 8);
            byte[] expected = new byte[]{
                (byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE,
                0x00, 0x00, 0x00, 0x47
            };
            assertArrayEquals(expected, header, "Expected class-file version 71.0 for " + classFile);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to read class file " + classFile, e);
        }
    }

    /**
     * Asserts that a record type declares the exact ordered component names.
     *
     * @param recordType record class to inspect
     * @param expectedNames expected component names in declaration order
     */
    private static void assertRecordComponents(Class<?> recordType, String... expectedNames) {
        assertTrue(recordType.isRecord(), recordType.getName() + " must be a record");
        List<String> actual = Arrays.stream(recordType.getRecordComponents())
                .map(RecordComponent::getName)
                .toList();
        assertEquals(List.of(expectedNames), actual, "Record component order mismatch for " + recordType.getName());
    }

    /**
     * Asserts that a type declares the exact set of non-synthetic public methods.
     *
     * @param type class or interface to inspect
     * @param expected expected declared public method names
     */
    private static void assertDeclaredPublicMethodNames(Class<?> type, Set<String> expected) {
        Set<String> actual = new TreeSet<>();
        for (Method m : type.getDeclaredMethods()) {
            if (Modifier.isPublic(m.getModifiers()) && !m.isSynthetic() && !m.isBridge()) {
                actual.add(m.getName());
            }
        }
        assertEquals(new TreeSet<>(expected), actual, "Public method surface mismatch on " + type.getName());
    }

    /**
     * In-memory Java source file object used by {@link #compileJava27}.
     */
    private static final class InMemorySource extends SimpleJavaFileObject {

        private final String source;

        /**
         * Creates an in-memory source unit for the given binary class name and source text.
         *
         * @param binaryName fully qualified class name
         * @param source Java source text
         */
        private InMemorySource(String binaryName, String source) {
            super(URI.create("string:///" + binaryName.replace('.', '/') + Kind.SOURCE.extension), Kind.SOURCE);
            this.source = source;
        }

        /**
         * Returns the source characters for compilation.
         *
         * @param ignoreEncodingErrors unused flag
         * @return source content
         */
        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return source;
        }
    }
}
