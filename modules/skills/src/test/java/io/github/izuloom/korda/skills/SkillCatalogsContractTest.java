package io.github.izuloom.korda.skills;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/**
 * Contract tests covering {@link SkillCatalogs#open(SkillSource, TrustPolicy, java.util.concurrent.Executor)}.
 */
final class SkillCatalogsContractTest {
    /** Creates the {@link SkillCatalogs} contract test suite. */
    SkillCatalogsContractTest() {}

    /**
     * Verifies synchronous null validation and opening a usable catalog borrowing all arguments.
     */
    @Test
    void validatesOpenArgumentsSynchronouslyAndOpensCatalog() {
        byte[] skillMd = SkillFixtures.skD01SkillMdBytes(false);
        Manifest manifest = SkillFixtures.buildManifest(
                SkillFixtures.MATH_A_ID, Map.of("SKILL.md", skillMd), Set.of(), Optional.empty(), "sig-open");
        SkillSource source = new SkillFixtures.MemorySkillSource(manifest, Map.of("SKILL.md", skillMd));
        ExecutorService io = Executors.newSingleThreadExecutor();
        try {
            assertThrows(NullPointerException.class, () -> SkillCatalogs.open(null, SkillFixtures.ALLOW_ALL, io));
            assertThrows(NullPointerException.class, () -> SkillCatalogs.open(source, null, io));
            assertThrows(NullPointerException.class, () -> SkillCatalogs.open(source, SkillFixtures.ALLOW_ALL, null));

            try (SkillCatalog catalog = SkillCatalogs.open(source, SkillFixtures.ALLOW_ALL, io)) {
                assertNotNull(catalog);
                assertNotNull(SkillFixtures.await(catalog.discover(SkillFixtures.DEFAULT_SCOPE)));
            }
        } finally {
            io.shutdownNow();
        }
    }
}
