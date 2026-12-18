package example.korda.skills;

import io.github.izuloom.korda.skills.Activation;
import io.github.izuloom.korda.skills.Manifest;
import io.github.izuloom.korda.skills.ResolvedSkill;
import io.github.izuloom.korda.skills.Scope;
import io.github.izuloom.korda.skills.SkillCatalog;
import io.github.izuloom.korda.skills.SkillCatalogs;
import io.github.izuloom.korda.skills.SkillFile;
import io.github.izuloom.korda.skills.SkillHeader;
import io.github.izuloom.korda.skills.SkillId;
import io.github.izuloom.korda.skills.SkillSource;
import io.github.izuloom.korda.skills.TrustPolicy;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Minimal standalone example showing progressive discovery, full verification, atomic activation,
 * read-only resource reading, and clean shutdown with {@link SkillCatalog}.
 */
public final class SkillsConsumerApp {
    private static final String LF_FILE_SHA = "0b478f58e1d201985759d705385c3a493b4c00c033868342b4956168b074c362";
    private static final String LF_MANIFEST_SHA = "634e03a85dd1e4f802247d6df933f7f4a35ddd038f127e3d43960af79c8645b1";

    /** Prevents instantiation of this standalone example application. */
    private SkillsConsumerApp() {}

    /**
     * Runs the minimal progressive-disclosure skill example against an in-memory trusted source.
     *
     * @param args unused command-line arguments
     * @throws Exception if any example step fails
     */
    public static void main(String[] args) throws Exception {
        byte[] skillMd = "---\nname: math-a\ndescription: Add\nallowed-tools: shell\n---\ntwo\n"
                .getBytes(StandardCharsets.UTF_8);
        SkillId id = new SkillId("fixture", "math-a", "1");
        Manifest manifest = new Manifest(
                id,
                LF_MANIFEST_SHA,
                List.of(new SkillFile("SKILL.md", skillMd.length, LF_FILE_SHA)),
                Set.of(),
                Optional.empty(),
                "example-trust-ref");

        SkillSource source = new SkillSource() {
            /**
             * Returns the single trusted example manifest.
             *
             * @param scope authenticated caller scope
             * @return immutable list containing the example manifest
             */
            @Override
            public List<Manifest> list(Scope scope) {
                return List.of(manifest);
            }

            /**
             * Opens the pinned {@code SKILL.md} bytes from memory.
             *
             * @param requestedId skill identity
             * @param digest expected manifest digest
             * @param path canonical relative path
             * @param scope caller scope
             * @return input stream over the pinned bytes
             * @throws IOException if the catalog requests a different snapshot or file
             */
            @Override
            public InputStream open(SkillId requestedId, String digest, String path, Scope scope) throws IOException {
                if (!id.equals(requestedId) || !manifest.digest().equals(digest) || !"SKILL.md".equals(path)) {
                    throw new IOException("Unknown snapshot or file");
                }
                return new ByteArrayInputStream(skillMd);
            }
        };

        Scope caller = new Scope("example-user", "workspace", Set.of(), 1L);
        // Pin the entire host-provided manifest independently of the source's claims.
        TrustPolicy trust = (m, scope, op) -> manifest.equals(m) && caller.equals(scope);
        try (ExecutorService io = Executors.newFixedThreadPool(2);
                SkillCatalog catalog = SkillCatalogs.open(source, trust, io)) {
            List<SkillHeader> discovered = catalog.discover(caller).toCompletableFuture().get(10, TimeUnit.SECONDS);
            if (discovered.size() != 1 || !"Add".equals(discovered.get(0).description())) {
                throw new AssertionError("Unexpected discovery header");
            }
            SkillHeader chosen = discovered.getFirst();
            ResolvedSkill resolved = catalog.resolve(chosen.id(), chosen.digest(), caller)
                    .toCompletableFuture().get(10, TimeUnit.SECONDS);
            Activation activation = catalog.activate(resolved, resolved.header().revision(), caller)
                    .toCompletableFuture().get(10, TimeUnit.SECONDS);
            ByteBuffer bytes = catalog.read(activation, "SKILL.md", caller).toCompletableFuture().get(10, TimeUnit.SECONDS);
            if (!bytes.isReadOnly() || !bytes.equals(ByteBuffer.wrap(skillMd))) {
                throw new AssertionError("Unexpected read buffer");
            }
            long disabledRevision = catalog.disable(activation.id(), activation.revision(), caller)
                    .toCompletableFuture().get(10, TimeUnit.SECONDS);
            if (disabledRevision != activation.revision() + 1) {
                throw new AssertionError("Disable failed to advance the revision");
            }
            System.out.println("KORDA_SKILLS_EXAMPLE_OK");
        }
    }
}
