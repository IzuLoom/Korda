package consumer;

import io.github.izuloom.korda.release.ReleaseContext;
import io.github.izuloom.korda.release.junit.ReleaseScenario;
import io.github.izuloom.korda.release.junit.ScenarioDiscovery;
import java.util.Set;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.TagFilter;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

/**
 * Negative GraalVM Native Image consumer (R15) where one required {@link ReleaseScenario} method is
 * absent from the native image, proving that discovery blocks with a non-zero exit instead of
 * silently passing.
 */
public final class ReleaseVerificationJunitNegativeNativeConsumer {

    /** Prevents instantiation of this negative native entry point. */
    private ReleaseVerificationJunitNegativeNativeConsumer() {}

    /**
     * Attempts discovery against a required set containing one omitted scenario method and lets the
     * resulting {@link IllegalStateException} terminate the native image with a non-zero exit code.
     *
     * @param args unused command-line arguments
     */
    public static void main(String[] args) {
        Launcher launcher = LauncherFactory.create();
        LauncherDiscoveryRequest req =
                LauncherDiscoveryRequestBuilder.request()
                        .selectors(
                                DiscoverySelectors.selectMethod(
                                        PartialNativeSuite.class,
                                        "roundtrip",
                                        ReleaseContext.class.getName()))
                        .filters(TagFilter.includeTags("release"))
                        .build();
        TestPlan plan = launcher.discover(req);
        ScenarioDiscovery.inspect(plan, Set.of("bytes.roundtrip", "bytes.missing"));
    }

    /** Suite deliberately omitting the second required {@code bytes.missing} method. */
    public static final class PartialNativeSuite {
        /** Creates a partial suite instance. */
        public PartialNativeSuite() {}

        /**
         * Present scenario method only; {@code bytes.missing} is intentionally absent.
         *
         * @param ctx managed release context
         */
        @ReleaseScenario(id = "bytes.roundtrip", iterations = 4)
        public void roundtrip(ReleaseContext ctx) {
            ctx.verifyEach(op -> {});
        }
    }
}
