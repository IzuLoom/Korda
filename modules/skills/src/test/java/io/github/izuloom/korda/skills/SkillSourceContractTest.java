package io.github.izuloom.korda.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Contract tests covering {@link SkillSource#list(Scope)} and
 * {@link SkillSource#open(SkillId, String, String, Scope)} executor isolation and error mapping.
 */
final class SkillSourceContractTest {
    /** Creates the {@link SkillSource} contract test suite. */
    SkillSourceContractTest() {}

    /**
     * Verifies blocking {@link SkillSource} methods run exclusively on the borrowed executor thread
     * and {@link IOException} failures map to sanitized {@link SkillError#IO}.
     */
    @Test
    void runsOnInjectedExecutorAndMapsIoFailuresSafely() {
        byte[] skillMd = SkillFixtures.skD01SkillMdBytes(false);
        Manifest manifest = SkillFixtures.buildManifest(
                SkillFixtures.MATH_A_ID, Map.of("SKILL.md", skillMd), Set.of(), Optional.empty(), "sig-src");
        AtomicReference<Thread> listThread = new AtomicReference<>();
        AtomicReference<Thread> openThread = new AtomicReference<>();

        SkillSource spySource = new SkillSource() {
            /**
             * Records the calling thread and returns the single manifest.
             *
             * @param scope caller scope
             * @return single-element manifest list
             */
            @Override
            public List<Manifest> list(Scope scope) {
                listThread.set(Thread.currentThread());
                return List.of(manifest);
            }

            /**
             * Records the calling thread and returns the SKILL.md byte stream.
             *
             * @param id skill identity
             * @param digest manifest digest
             * @param path canonical relative path
             * @param scope caller scope
             * @return byte stream
             */
            @Override
            public InputStream open(SkillId id, String digest, String path, Scope scope) {
                openThread.set(Thread.currentThread());
                return new ByteArrayInputStream(skillMd);
            }
        };

        ExecutorService io = Executors.newSingleThreadExecutor(r -> new Thread(r, "skills-io-worker"));
        try (SkillCatalog catalog = SkillCatalogs.open(spySource, SkillFixtures.ALLOW_ALL, io)) {
            List<SkillHeader> headers = SkillFixtures.await(catalog.discover(SkillFixtures.DEFAULT_SCOPE));
            assertEquals(1, headers.size());
            assertNotEquals(Thread.currentThread(), listThread.get());
            assertNotEquals(Thread.currentThread(), openThread.get());
            assertEquals("skills-io-worker", listThread.get().getName());
            assertEquals("skills-io-worker", openThread.get().getName());
        } finally {
            io.shutdownNow();
        }

        // Verify IOException message containing a host path is never leaked in SkillException.
        SkillSource failingSource = new SkillSource() {
            /**
             * Simulates a failing source whose IOException carries a sensitive host path.
             *
             * @param scope caller scope
             * @return never returns normally
             * @throws IOException always thrown with sensitive host text
             */
            @Override
            public List<Manifest> list(Scope scope) throws IOException {
                throw new IOException("/secret/host/path/token-123");
            }

            /**
             * Unused open stub for the failing source.
             *
             * @param id skill identity
             * @param digest manifest digest
             * @param path relative path
             * @param scope caller scope
             * @return never returns normally
             * @throws IOException always thrown
             */
            @Override
            public InputStream open(SkillId id, String digest, String path, Scope scope) throws IOException {
                throw new IOException("/secret/host/path/token-123");
            }
        };
        ExecutorService io2 = Executors.newSingleThreadExecutor();
        try (SkillCatalog catalog = SkillCatalogs.open(failingSource, SkillFixtures.ALLOW_ALL, io2)) {
            SkillException ex = SkillFixtures.expectSkillError(catalog.discover(SkillFixtures.DEFAULT_SCOPE), SkillError.IO);
            assertEquals(-1, ex.getMessage().indexOf("/secret/host/path"));
            assertEquals(-1, ex.getMessage().indexOf("token-123"));
        } finally {
            io2.shutdownNow();
        }
    }
}
