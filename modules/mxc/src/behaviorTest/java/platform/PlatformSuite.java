package io.github.izuloom.korda.mxc.tests;

import static io.github.izuloom.korda.mxc.tests.TestSupport.*;

import io.github.izuloom.korda.mxc.*;
import io.github.izuloom.korda.mxc.internal.lifetime.ClientLifetime;
import io.github.izuloom.korda.mxc.internal.platform.PlatformQueries;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Advisory discovery from the actual loaded engine; it is not launch evidence. */
public final class PlatformSuite {
    /** Prevents construction of the standalone platform discovery suite. */
    private PlatformSuite() {}
    /** Verifies native JSON discovery and platform queries across the client's close boundary. */
    public static void main(String[] arguments) throws Exception {
        ClientLifetime client = new ClientLifetime(1);
        var admission = client.admit(() -> {});
        PlatformQueries queries = new PlatformQueries(client);
        PlatformSupport support = queries.platformSupport();
        var backends = queries.availableBackends();
        check(support != null && backends != null, "Actual native support and backend JSON decode");
        System.out.println("Native discovery methods: " + support.availableMethods().stream().map(BackendId::wireName).toList());
        System.out.println("Native discoverable backends: " + backends.stream().map(value -> value.backend().wireName()).toList());
        System.out.println("Discovery is advisory; a runnable-backend gate separately launches an isolated command.");
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> work = new ArrayList<>();
            for (int i = 0; i < 32; i++) work.add(pool.submit(() -> {
                check(queries.platformSupport() != null, "Concurrent actual support query");
                check(queries.availableBackends() != null, "Concurrent actual backend query");
            }));
            for (Future<?> item : work) item.get();
        }
        check(client.activeAdmissions() == 1 && client.activeQueries() == 0, "Native queries bypass exhausted process slots and release query leases");
        var unknown = PlatformQueries.parseBackends("[{\"backend\":\"future-linux\",\"tier\":\"future-tier\",\"capabilities\":[\"future-capability\"]}]").getFirst();
        check(unknown.backend().wireName().equals("future-linux") && unknown.tier().orElseThrow().wireName().equals("future-tier")
                && unknown.capabilities().getFirst().wireName().equals("future-capability"), "Unknown extensible native identifiers are preserved");
        expect(MxcException.class, () -> PlatformQueries.parseSupport("{}"));
        expect(MxcException.class, () -> PlatformQueries.parseBackends("[null]"));
        var cleanup = client.closeAsync();
        check(expect(MxcException.class, queries::platformSupport).code() == ErrorCode.CLOSED, "Native discovery after close is rejected");
        admission.release(new CleanupReport(true, List.of()));
        await(cleanup);
        passed("Actual Linux native discovery");
    }
}
