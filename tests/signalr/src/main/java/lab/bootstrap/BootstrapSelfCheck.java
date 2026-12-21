package lab.bootstrap;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Executable bootstrap self-check verifying SR-B01 and SR-B02 positive and negative invariants
 * without requiring a pre-sealed {@code -PsrRun} manifest or a .NET installation.
 */
public final class BootstrapSelfCheck {
    /** Fixed branch point used only by synthetic manifests. */
    private static final String SAMPLE_SHA = "4f124b9ea4c0015abdfe4a4ec412b696699fccd1";
    /** Immutable publication version corresponding to the synthetic revision. */
    private static final String SAMPLE_VERSION = PublicationVersion.current().forCommit(SAMPLE_SHA);

    /** Prevents instantiation of this test runner class. */
    private BootstrapSelfCheck() {}

    /**
     * Executes all bootstrap positive and negative control suites inside an isolated temporary directory.
     *
     * @param args optional first argument specifying the Korda checkout root
     * @throws Exception if any check fails
     */
    public static void main(String[] args) throws Exception {
        Path kordaRoot = args.length > 0
            ? Path.of(args[0]).toAbsolutePath().normalize()
            : Path.of(".").toAbsolutePath().normalize();
        Path scratch = Files.createTempDirectory("signalr-bootstrap-selfcheck-");
        try {
            int passed = 0;
            passed += checkJvmIdentityAndClassfiles();
            passed += checkQualificationTools();
            passed += checkWorkRootsAndCompetingProducers(scratch, kordaRoot);
            passed += checkManifestStrictnessAndIntegrity(scratch, kordaRoot);
            passed += checkDigestSetsControls(scratch);
            passed += checkStagingAndReaderReceipts(scratch, kordaRoot);
            passed += checkRoleChallengeControls();
            passed += checkProcessLauncherAndTreeKill(scratch);
            System.out.println("BootstrapSelfCheck PASSED: " + passed + " positive/negative controls verified.");
        } finally {
            deleteRecursively(scratch);
        }
    }

    /**
     * Verifies GA JDK 27 identity checks, preview/EA rejection, 71.0 classfile header checks, and metadata checks.
     *
     * @return count of passed assertions
     */
    private static int checkJvmIdentityAndClassfiles() {
        int checks = 0;
        JvmIdentity current = JvmIdentity.validateCurrent(null);
        JvmIdentity.verifyMatchesProducer(current.formatToolsJava(), current, List.of());
        checks++;

        // Wrong Java feature (25) must fail.
        expectFailure("wrong JDK feature", () -> JvmIdentity.validateGa27(
            new JvmIdentity(25, "Eclipse Adoptium", "25.0.5.1+2-LTS", "/jdk-25"), List.of()));
        checks++;

        // Early-access JDK 27 build must fail.
        expectFailure("EA JDK 27", () -> JvmIdentity.validateGa27(
            new JvmIdentity(27, "Eclipse Adoptium", "27-ea+4", "/jdk-27-ea"), List.of()));
        checks++;

        // --enable-preview flag must fail.
        expectFailure("--enable-preview flag", () -> JvmIdentity.validateGa27(
            current, List.of("-Xmx1g", "--enable-preview")));
        checks++;

        // Altered producer JVM identity metadata must fail.
        expectFailure("altered producer tools.java", () -> JvmIdentity.verifyMatchesProducer(
            "OtherVendor 27.0.0+1", current, List.of()));
        checks++;

        // Valid 71.0 classfile header passes.
        JvmIdentity.verifyClassfileHeader(JvmIdentity.EXPECTED_CLASSFILE_HEADER, "Valid.class");
        checks++;

        // Wrong major version (69 = Java 25) must fail.
        byte[] java25Header = new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0, 0, 0, 69};
        expectFailure("Java 25 major 69 classfile", () -> JvmIdentity.verifyClassfileHeader(java25Header, "Old.class"));
        checks++;

        // Preview minor version (0xFFFF) on major 71 must fail.
        byte[] previewHeader = new byte[] {
            (byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, (byte) 0xFF, (byte) 0xFF, 0, 71
        };
        expectFailure("preview minor 65535 classfile", () -> JvmIdentity.verifyClassfileHeader(previewHeader, "Prev.class"));
        checks++;

        // Altered org.gradle.jvm.version=25 metadata must fail.
        String badModule = """
            {"component":{"group":"io.github.izuloom.korda","module":"signalr","version":"%s"},
             "variants":[
               {"name":"apiElements","attributes":{"org.gradle.jvm.version":25}},
               {"name":"runtimeElements","attributes":{"org.gradle.jvm.version":27}}
             ]}
            """.formatted(SAMPLE_VERSION);
        expectFailure("altered org.gradle.jvm.version=25", () ->
            StagingVerifier.verifyGradleModuleMetadata(badModule, "signalr", SAMPLE_VERSION, false));
        checks++;

        return checks;
    }

    /**
     * Exercises tool output validation without installing the external clients on a unit-test worker.
     *
     * @return number of verified SDK, Node and shared framework controls
     * @throws Exception if the pinned inputs fail validation
     */
    private static int checkQualificationTools() throws Exception {
        String aspNet = "Microsoft.AspNetCore.App 11.0.1 [/path]";
        String netCore = "Microsoft.NETCore.App 11.0.1 [/path]";
        String runtimes = aspNet + "\n" + netCore;
        QualificationTools.validate("11.0.101", "v24.23.0", runtimes);
        expectFailure("incorrect SDK", () -> QualificationTools.validate("11.0.100", "v24.23.0", runtimes));
        expectFailure("incorrect Node", () -> QualificationTools.validate("11.0.101", "v24.23.1", runtimes));
        expectFailure("missing ASP.NET", () -> QualificationTools.validate("11.0.101", "v24.23.0", netCore));
        expectFailure("missing .NET Core", () -> QualificationTools.validate("11.0.101", "v24.23.0", aspNet));
        expectFailure("runtime prefix match", () ->
            QualificationTools.validate("11.0.101", "v24.23.0", runtimes.replace("11.0.1", "11.0.10")));
        return 6;
    }

    /**
     * Verifies competing producer mutual exclusion, partial directory retry rejection, symlink rejection,
     * and in-checkout path rejection.
     *
     * @param scratch isolated scratch directory outside Korda checkout
     * @param kordaRoot Korda repository root
     * @return count of passed assertions
     * @throws Exception if executor or filesystem operations fail
     */
    private static int checkWorkRootsAndCompetingProducers(Path scratch, Path kordaRoot) throws Exception {
        int checks = 0;

        // Competing producers racing on a single fresh path: strictly one wins.
        Path raceManifest = scratch.resolve("race-run/run.json");
        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicInteger winners = new AtomicInteger();
        AtomicInteger losers = new AtomicInteger();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Callable<Void> racer = () -> {
                barrier.await();
                try {
                    WorkRoots.acquireExclusiveRunDirectory(raceManifest, kordaRoot);
                    winners.incrementAndGet();
                } catch (IllegalStateException ex) {
                    losers.incrementAndGet();
                }
                return null;
            };
            Future<Void> f1 = pool.submit(racer);
            Future<Void> f2 = pool.submit(racer);
            f1.get();
            f2.get();
        }
        if (winners.get() != 1 || losers.get() != 1) {
            throw new IllegalStateException("Expected 1 winner and 1 loser in competing producer race, got "
                + winners.get() + "/" + losers.get());
        }
        checks++;

        // Retry on a partially populated existing directory must fail.
        Path partialDir = scratch.resolve("partial-run");
        Files.createDirectory(partialDir);
        Files.writeString(partialDir.resolve("stray.txt"), "partial", StandardCharsets.UTF_8);
        expectFailure("partial dir retry", () ->
            WorkRoots.acquireExclusiveRunDirectory(partialDir.resolve("run.json"), kordaRoot));
        checks++;

        // Symlink ancestor and symlink manifest must fail.
        Path realTarget = Files.createDirectory(scratch.resolve("real-target"));
        Path symlinkParent = Files.createSymbolicLink(scratch.resolve("link-parent"), realTarget);
        expectFailure("symlink parent", () ->
            WorkRoots.validateRunManifestPath(symlinkParent.resolve("sub/run.json").toString(), kordaRoot));
        checks++;

        // A redirected results directory must be rejected before the selector directory is created.
        Files.createSymbolicLink(partialDir.resolve("results"), realTarget);
        expectFailure("redirected reader results", () ->
            WorkRoots.allocateAttemptDirectory(partialDir, "hostTest", UUID.randomUUID()));
        if (Files.exists(realTarget.resolve("hostTest"))) {
            throw new IllegalStateException("Reader created a selector directory outside its run");
        }
        checks++;

        // In-checkout path must fail.
        expectFailure("in-checkout path", () ->
            WorkRoots.validateRunManifestPath(kordaRoot.resolve("build/evil-run/run.json").toString(), kordaRoot));
        checks++;

        // Relative path must fail.
        expectFailure("relative path", () ->
            WorkRoots.validateRunManifestPath("relative/run.json", kordaRoot));
        checks++;

        return checks;
    }

    /**
     * Verifies strict RFC 8259 manifest parsing, atomic write, tampered bytes, missing files,
     * extra files, and interrupted temporary manifests.
     *
     * @param scratch isolated scratch root
     * @param kordaRoot Korda checkout root
     * @return count of passed assertions
     * @throws IOException if filesystem I/O fails
     */
    private static int checkManifestStrictnessAndIntegrity(Path scratch, Path kordaRoot) throws IOException {
        int checks = 0;

        // Build a valid sealed run directory.
        Path runManifestPath = scratch.resolve("valid-run/run.json");
        Path runDir = WorkRoots.acquireExclusiveRunDirectory(runManifestPath, kordaRoot);
        Path stagedFile = runDir.resolve("repo/io/github/izuloom/korda/signalr/sample.txt");
        Files.createDirectories(stagedFile.getParent());
        Files.writeString(stagedFile, "immutable-bytes", StandardCharsets.UTF_8);
        List<RunManifest.StagedFile> inv = RunManifest.inventoryRepository(runDir);
        String zeroDigest = DigestSets.sha256Hex(new byte[0]);
        JvmIdentity current = JvmIdentity.validateCurrent(null);

        RunManifest valid = new RunManifest(
            1,
            UUID.randomUUID().toString(),
            SAMPLE_SHA,
            RunManifest.EXPECTED_UPSTREAM_SHA,
            scratch.toAbsolutePath().toString(),
            SAMPLE_VERSION,
            "repo",
            inv,
            new RunManifest.Tools("9.8.1", current.formatToolsJava(), "11.0.101", "11.0.1", "24.23.0"),
            new RunManifest.Producer("Linux", "amd64"),
            114514L,
            zeroDigest,
            zeroDigest
        );
        RunManifest.writeAtomically(runManifestPath, valid);
        RunManifest loaded = RunManifest.readAndVerify(runManifestPath, kordaRoot);
        if (!loaded.runId().equals(valid.runId())) {
            throw new IllegalStateException("Round-tripped manifest runId mismatch");
        }
        checks++;

        // Duplicate JSON keys rejected.
        String dupJson = valid.toJson().replace("\"schema\":1,", "\"schema\":1,\"schema\":1,");
        expectFailure("duplicate JSON key", () -> RunManifest.parse(dupJson));
        checks++;

        // A signed escape used to decode to the first letter of an otherwise valid manifest key.
        expectFailure("signed Unicode escape", () -> RunManifest.parse(valid.toJson().replace("schema", "\\u+073chema")));
        checks++;

        // Unknown JSON field rejected.
        String unknownJson = valid.toJson().replace("\"schema\":1,", "\"schema\":1,\"rogue\":true,");
        expectFailure("unknown JSON field", () -> RunManifest.parse(unknownJson));
        checks++;

        expectFailure("unapproved Node version", () -> RunManifest.parse(valid.toJson().replace("24.23.0", "24.22.0")));
        expectFailure("unapproved SDK version", () -> RunManifest.parse(valid.toJson().replace("11.0.101", "11.0.100")));
        expectFailure("unapproved framework", () -> RunManifest.parse(valid.toJson().replace("\"11.0.1\"", "\"11.0.0\"")));
        expectFailure("unapproved Gradle version", () -> RunManifest.parse(valid.toJson().replace("9.8.1", "9.8.0")));
        expectFailure("abbreviated run UUID", () -> RunManifest.parse(valid.toJson().replace(valid.runId(), "1-2-3-4-5")));
        checks += 5;

        // Uppercase SHA-256 hash rejected.
        String upperHashJson = valid.toJson().replace(zeroDigest, zeroDigest.toUpperCase());
        expectFailure("non-lowercase hash", () -> RunManifest.parse(upperHashJson));
        checks++;

        // Out-of-root file path rejected.
        String escapeJson = valid.toJson().replace("repo/io/github/izuloom/korda/signalr/sample.txt", "repo/../escape.txt");
        expectFailure("out-of-root file path", () -> RunManifest.parse(escapeJson));
        checks++;

        // Tampered byte in staged repo rejected.
        Files.writeString(stagedFile, "tampered-bytes!", StandardCharsets.UTF_8);
        expectFailure("tampered staged byte", () -> RunManifest.readAndVerify(runManifestPath, kordaRoot));
        Files.writeString(stagedFile, "immutable-bytes", StandardCharsets.UTF_8);
        checks++;

        // Extra uninventoried file in staged repo rejected.
        Path extraFile = runDir.resolve("repo/extra.bin");
        Files.writeString(extraFile, "extra", StandardCharsets.UTF_8);
        expectFailure("extra staged file", () -> RunManifest.readAndVerify(runManifestPath, kordaRoot));
        Files.delete(extraFile);
        checks++;

        // Missing staged file rejected.
        Files.delete(stagedFile);
        expectFailure("missing staged file", () -> RunManifest.readAndVerify(runManifestPath, kordaRoot));
        checks++;

        // Interrupted temporary manifest without final run.json rejected.
        Path interruptedDir = Files.createDirectory(scratch.resolve("interrupted-run"));
        Files.writeString(interruptedDir.resolve("run.json.tmp.1234"), valid.toJson(), StandardCharsets.UTF_8);
        expectFailure("interrupted .tmp manifest", () ->
            WorkRoots.requireExistingSealedManifest(interruptedDir.resolve("run.json").toString(), kordaRoot));
        checks++;

        return checks;
    }

    /**
     * Verifies DigestSets sorting, symlink rejection, duplicate path rejection, control-char rejection,
     * and Git HEAD mismatch detection.
     *
     * @param scratch isolated scratch root
     * @return count of passed assertions
     * @throws IOException if temporary Git repo creation fails
     */
    private static int checkDigestSetsControls(Path scratch) throws IOException {
        int checks = 0;
        Path fakeRepo = Files.createDirectory(scratch.resolve("digest-repo"));
        runCmd(fakeRepo, "git", "init", "-q");
        runCmd(fakeRepo, "git", "config", "user.name", "bootstrap-test");
        runCmd(fakeRepo, "git", "config", "user.email", "bootstrap@example.invalid");
        Files.writeString(fakeRepo.resolve("b.txt"), "bravo", StandardCharsets.UTF_8);
        Files.writeString(fakeRepo.resolve("a.txt"), "alpha", StandardCharsets.UTF_8);
        runCmd(fakeRepo, "git", "add", "a.txt", "b.txt");
        runCmd(fakeRepo, "git", "commit", "-q", "-m", "init");

        expectFailure("missing fixture set", () -> DigestSets.computeFixturesDigest(fakeRepo));
        expectFailure("missing dependency locks", () -> DigestSets.computeLocksDigest(fakeRepo));
        checks += 2;

        Path vectors = Files.createDirectories(fakeRepo.resolve("tests/signalr/vectors"));
        Files.writeString(vectors.resolve("case.json"), "{}");
        for (String lock : List.of("modules/signalr/gradle.lockfile", "modules/signalr-spring/gradle.lockfile",
                "tests/signalr/gradle.lockfile", "gradle/verification-metadata.xml")) {
            Path target = fakeRepo.resolve(lock);
            Files.createDirectories(target.getParent());
            Files.writeString(target, "locked");
        }
        runCmd(fakeRepo, "git", "add", ".");
        runCmd(fakeRepo, "git", "commit", "-q", "-m", "stage qualification inputs");
        String head = runCmd(fakeRepo, "git", "rev-parse", "HEAD").strip();
        Path candidate = scratch.resolve("reader-inputs/run.json");
        expectRejection("Korda HEAD changed during preparation", () -> PrepareRunCli.main(new String[] {
            "preflight", candidate.toString(), fakeRepo.toString(), scratch.toString(), "core.jar", "spring.jar", SAMPLE_SHA
        }));
        expectRejection("Korda HEAD changed during preparation", () -> PrepareRunCli.main(new String[] {
            "seal", candidate.toString(), fakeRepo.toString(), scratch.toString(), "9.8.1", SAMPLE_SHA
        }));
        checks += 2;
        Path runDir = WorkRoots.acquireExclusiveRunDirectory(candidate, fakeRepo);
        Files.writeString(runDir.resolve("repo/file.txt"), "staged");
        String fixtures = DigestSets.computeFixturesDigest(fakeRepo);
        String locks = DigestSets.computeLocksDigest(fakeRepo);
        RunManifest inputs = new RunManifest(
            1, UUID.randomUUID().toString(), head, RunManifest.EXPECTED_UPSTREAM_SHA, scratch.toString(),
            PublicationVersion.current().forCommit(head), "repo", RunManifest.inventoryRepository(runDir),
            new RunManifest.Tools("9.8.1", JvmIdentity.current().formatToolsJava(), "11.0.101", "11.0.1", "24.23.0"),
            new RunManifest.Producer("Linux", "amd64"), 114514L, fixtures, locks);
        String[] verify = {"verify-manifest", candidate.toString(), fakeRepo.toString()};
        Files.writeString(candidate, inputs.toJson().replace(head, SAMPLE_SHA));
        expectRejection("Korda HEAD mismatch", () -> PrepareRunCli.main(verify));
        Files.writeString(candidate, inputs.toJson().replace(fixtures, "0".repeat(64)));
        expectRejection("Fixture digest mismatch", () -> PrepareRunCli.main(verify));
        Files.writeString(candidate, inputs.toJson().replace(locks, "0".repeat(64)));
        expectRejection("Lock digest mismatch", () -> PrepareRunCli.main(verify));
        Files.writeString(candidate, inputs.toJson());
        expectRejection("UPSTREAM is missing", () -> PrepareRunCli.main(verify));
        checks += 4;

        String d1 = DigestSets.computeSetDigest(fakeRepo, List.of("b.txt", "a.txt"), true);
        String d2 = DigestSets.computeSetDigest(fakeRepo, List.of("a.txt", "b.txt"), true);
        if (!d1.equals(d2)) {
            throw new IllegalStateException("DigestSets must be order-independent via UTF-8 sort");
        }
        checks++;

        // Duplicate paths rejected.
        expectFailure("duplicate digest paths", () ->
            DigestSets.computeSetDigest(fakeRepo, List.of("a.txt", "a.txt"), true));
        checks++;

        // Control character rejected.
        expectFailure("control char in digest path", () ->
            DigestSets.computeSetDigest(fakeRepo, List.of("a\ntxt"), false));
        checks++;

        // Symlink file rejected.
        Files.createSymbolicLink(fakeRepo.resolve("link.txt"), fakeRepo.resolve("a.txt"));
        expectFailure("symlink in digest set", () ->
            DigestSets.computeSetDigest(fakeRepo, List.of("link.txt"), false));
        checks++;

        // Working copy drift vs Git HEAD rejected.
        Files.writeString(fakeRepo.resolve("a.txt"), "dirty-alpha", StandardCharsets.UTF_8);
        expectFailure("working bytes vs Git HEAD mismatch", () ->
            DigestSets.computeSetDigest(fakeRepo, List.of("a.txt"), true));
        checks++;

        return checks;
    }

    /**
     * Verifies POM/.module staging assertions and missing/passing child reader receipt checks.
     *
     * @param scratch isolated scratch root
     * @param kordaRoot Korda checkout root
     * @return count of passed assertions
     * @throws IOException if file writing fails
     */
    private static int checkStagingAndReaderReceipts(Path scratch, Path kordaRoot) throws IOException {
        int checks = 0;

        String validAdapterPom = """
            <project>
              <groupId>io.github.izuloom.korda</groupId>
              <artifactId>signalr-spring</artifactId>
              <version>%s</version>
              <dependencies>
                <dependency>
                  <groupId>io.github.izuloom.korda</groupId>
                  <artifactId>signalr</artifactId>
                  <version>%s</version>
                  <scope>compile</scope>
                </dependency>
                <dependency>
                  <groupId>org.springframework</groupId>
                  <artifactId>spring-webmvc</artifactId>
                  <version>7.1.0</version>
                  <scope>compile</scope>
                </dependency>
              </dependencies>
            </project>
            """.formatted(SAMPLE_VERSION, SAMPLE_VERSION);
        StagingVerifier.verifyAdapterPom(validAdapterPom, SAMPLE_VERSION);
        checks++;

        String missingCorePom = validAdapterPom.replace("<artifactId>signalr</artifactId>", "<artifactId>other</artifactId>");
        expectFailure("missing external core dep in POM", () ->
            StagingVerifier.verifyAdapterPom(missingCorePom, SAMPLE_VERSION));
        checks++;

        String commented = validAdapterPom.replaceFirst("<dependency>", "<!-- <dependency>")
            .replaceFirst("</dependency>", "</dependency> -->");
        expectFailure("commented-out core dependency", () -> StagingVerifier.verifyAdapterPom(commented, SAMPLE_VERSION));
        expectFailure("unapproved spring-webmvc version", () ->
            StagingVerifier.verifyAdapterPom(validAdapterPom.replace("7.1.0", "7.0.0"), SAMPLE_VERSION));
        expectFailure("optional dependencies", () -> StagingVerifier.verifyAdapterPom(
            validAdapterPom.replace("</dependency>", "<optional>true</optional></dependency>"), SAMPLE_VERSION));
        checks += 3;

        String variant = """
            {"name":"%s","attributes":{"org.gradle.jvm.version":27},"dependencies":[
              {"group":"io.github.izuloom.korda","module":"signalr","version":{"requires":"%s"}},
              {"group":"org.springframework","module":"spring-webmvc","version":{"requires":"7.1.0"}}]}
            """;
        String adapterModule = """
            {"component":{"group":"io.github.izuloom.korda","module":"signalr-spring","version":"%s"},
             "variants":[%s,%s]}
            """.formatted(SAMPLE_VERSION, variant.formatted("apiElements", SAMPLE_VERSION),
                variant.formatted("runtimeElements", SAMPLE_VERSION));
        StagingVerifier.verifyGradleModuleMetadata(adapterModule, "signalr-spring", SAMPLE_VERSION, true);
        expectFailure("missing Gradle API dependency on spring-webmvc", () ->
            StagingVerifier.verifyGradleModuleMetadata(adapterModule.replaceFirst("spring-webmvc", "spring-webflux"),
                "signalr-spring", SAMPLE_VERSION, true));
        checks += 2;

        Path stage = Files.createDirectory(scratch.resolve("module-files"));
        List<Map<String, Object>> variants = new ArrayList<>();
        for (var entry : Map.of("apiElements", ".jar", "runtimeElements", ".jar",
                "sourcesElements", "-sources.jar", "javadocElements", "-javadoc.jar").entrySet()) {
            String name = "fixture" + entry.getValue();
            Path file = Files.writeString(stage.resolve(name), "data");
            variants.add(Map.of("name", entry.getKey(), "files", List.of(Map.of(
                "name", name, "url", name, "size", Files.size(file), "sha256", DigestSets.sha256Hex(file)))));
        }
        StagingVerifier.verifyVariantFiles(stage, "fixture", variants);
        Files.writeString(stage.resolve("fixture.jar"), "edit");
        expectRejection("Gradle artifact mismatch", () -> StagingVerifier.verifyVariantFiles(stage, "fixture", variants));
        checks += 2;

        Path receiptsRunPath = scratch.resolve("receipts-run/run.json");
        Path runDir = WorkRoots.acquireExclusiveRunDirectory(receiptsRunPath, kordaRoot);
        Path dummy = runDir.resolve("repo/dummy.txt");
        Files.writeString(dummy, "ok", StandardCharsets.UTF_8);
        String zeroDigest = DigestSets.sha256Hex(new byte[0]);
        JvmIdentity current = JvmIdentity.validateCurrent(null);
        RunManifest manifest = new RunManifest(
            1, UUID.randomUUID().toString(), SAMPLE_SHA, RunManifest.EXPECTED_UPSTREAM_SHA,
            scratch.toAbsolutePath().toString(), SAMPLE_VERSION, "repo",
            RunManifest.inventoryRepository(runDir),
            new RunManifest.Tools("9.8.1", current.formatToolsJava(), "11.0.101", "11.0.1", "24.23.0"),
            new RunManifest.Producer("Linux", "amd64"), 114514L, zeroDigest, zeroDigest
        );
        RunManifest.writeAtomically(receiptsRunPath, manifest);

        // Missing child result must fail verifyAllReaderReceipts.
        expectFailure("missing child reader receipt", () ->
            StagingVerifier.verifyAllReaderReceipts(runDir, manifest));
        checks++;

        // Populate all 7 mandatory receipts and verify pass.
        String manifestSha256 = DigestSets.sha256Hex(receiptsRunPath);
        Map<String, Path> receiptPaths = new LinkedHashMap<>();
        for (String selector : StagingVerifier.REQUIRED_READERS) {
            UUID attemptId = UUID.randomUUID();
            Path attemptDir = WorkRoots.allocateAttemptDirectory(runDir, selector, attemptId);
            Map<String, Object> receipt = new LinkedHashMap<>();
            receipt.put("schema", 1);
            receipt.put("selector", selector);
            receipt.put("runId", manifest.runId());
            receipt.put("attemptId", attemptId.toString());
            receipt.put("manifestSha256", manifestSha256);
            receipt.put("korda", manifest.korda());
            receipt.put("version", manifest.version());
            receipt.put("toolsJava", manifest.tools().java());
            receipt.put("fixtures", manifest.fixtures());
            receipt.put("locks", manifest.locks());
            receipt.put("status", "PASS");
            Files.writeString(attemptDir.resolve("receipt.json"), JsonStrict.stringify(receipt), StandardCharsets.UTF_8);
            receiptPaths.put(selector, attemptDir.resolve("receipt.json"));
        }
        // A reader can emit PASS before JUnit reports a later failure or skip. Only Gradle can finish it.
        expectRejection("Missing reader completion", () -> StagingVerifier.verifyAllReaderReceipts(runDir, manifest));
        for (var entry : receiptPaths.entrySet()) {
            UUID attempt = UUID.fromString(entry.getValue().getParent().getFileName().toString());
            StagingVerifier.finishReader(runDir, manifest, entry.getKey(), attempt, manifestSha256);
        }
        StagingVerifier.verifyAllReaderReceipts(runDir, manifest);
        checks += 2;

        Path host = receiptPaths.get("hostTest");
        String original = Files.readString(host);
        Files.writeString(host, original + "\n");
        expectRejection("Reader completion mismatch", () -> StagingVerifier.verifyAllReaderReceipts(runDir, manifest));
        expectFailure("repeated finish-reader", () -> StagingVerifier.finishReader(
            runDir, manifest, "hostTest", UUID.fromString(host.getParent().getFileName().toString()), manifestSha256));
        checks += 2;
        Files.writeString(host, original.replace(host.getParent().getFileName().toString(), UUID.randomUUID().toString()));
        expectRejection("Receipt identity mismatch", () -> StagingVerifier.verifyAllReaderReceipts(runDir, manifest));
        Files.writeString(host, original.replace(manifestSha256, "0".repeat(64)));
        expectRejection("Receipt identity mismatch", () -> StagingVerifier.verifyAllReaderReceipts(runDir, manifest));
        Files.writeString(host, original);
        Files.writeString(receiptsRunPath, manifest.toJson() + "\n");
        expectRejection("Receipt identity mismatch", () -> StagingVerifier.verifyAllReaderReceipts(runDir, manifest));
        Files.writeString(receiptsRunPath, manifest.toJson());
        WorkRoots.allocateAttemptDirectory(runDir, "hostTest", UUID.randomUUID());
        expectRejection("Expected exactly one attempt", () -> StagingVerifier.verifyAllReaderReceipts(runDir, manifest));
        checks += 4;

        return checks;
    }

    /**
     * Verifies 128-bit challenge generation and readiness line verification including role/PID/URI mismatches.
     *
     * @return count of passed assertions
     */
    private static int checkRoleChallengeControls() {
        int checks = 0;
        String challenge = RoleChallenge.generateChallengeHex();
        String nonce = UUID.randomUUID().toString();
        long pid = ProcessHandle.current().pid();
        RoleChallenge.ReadinessLine expected = new RoleChallenge.ReadinessLine(
            nonce, pid, "java-host", "boot", URI.create("https://127.0.0.1:41234"),
            challenge, Map.of("java", "27.0.1.1+4"), Map.of("signalr", DigestSets.sha256Hex(new byte[0]))
        );
        String line = RoleChallenge.formatLine(expected);
        RoleChallenge.ReadinessLine parsed = RoleChallenge.parseAndVerify(
            line, nonce, pid, "java-host", "boot", challenge);
        if (parsed.pid() != pid || !parsed.role().equals("java-host")) {
            throw new IllegalStateException("Unexpected readiness parse mismatch");
        }
        checks++;

        // Wrong role rejected.
        expectFailure("role mismatch", () ->
            RoleChallenge.parseAndVerify(line, nonce, pid, "reference-host", "boot", challenge));
        checks++;

        for (String uri : List.of("https://example.invalid:41234", "https://user@localhost:41234",
                "https://127.0.0.1:41234/?probe=1", "http://127.0.0.1:0")) {
            expectFailure("invalid readiness origin", () -> RoleChallenge.parseAndVerify(
                line.replace(expected.uri().toString(), uri), nonce, pid, "java-host", "boot", challenge));
            checks++;
        }

        // Wrong PID rejected.
        expectFailure("PID mismatch", () ->
            RoleChallenge.parseAndVerify(line, nonce, pid + 999, "java-host", "boot", challenge));
        checks++;

        // Wrong challenge rejected.
        expectFailure("challenge mismatch", () ->
            RoleChallenge.parseAndVerify(line, nonce, pid, "java-host", "boot", RoleChallenge.generateChallengeHex()));
        checks++;

        return checks;
    }

    /**
     * Verifies normal process execution and monotonic timeout descendant process-tree termination.
     *
     * @param scratch isolated scratch root
     * @return count of passed assertions
     * @throws IOException if launching test processes fails
     */
    private static int checkProcessLauncherAndTreeKill(Path scratch) throws IOException {
        int checks = 0;
        Path work = Files.createDirectory(scratch.resolve("proc-work"));

        // Verify SR-LAB monotonic deadline constants.
        if (!ProcessLauncher.READINESS_DEADLINE.equals(Duration.ofSeconds(60))
                || !ProcessLauncher.EFFECT_DEADLINE.equals(Duration.ofSeconds(15))
                || !ProcessLauncher.STOP_DEADLINE.equals(Duration.ofSeconds(10))
                || !ProcessLauncher.protocolTimeoutDeadline(Duration.ofSeconds(30)).equals(Duration.ofSeconds(35))) {
            throw new IllegalStateException("Monotonic deadline constants do not match SR-LAB");
        }
        checks++;

        // Fast child completes cleanly.
        ProcessLauncher.LaunchSpec okSpec = new ProcessLauncher.LaunchSpec(
            List.of("sh", "-c", "echo ok-child"),
            work, Map.of(), true, work.resolve("ok.out"), work.resolve("ok.err")
        );
        try (ProcessLauncher.ManagedProcess mp = ProcessLauncher.launch(okSpec)) {
            int rc = mp.awaitExitOrKill(Duration.ofSeconds(5));
            if (rc != 0 || !mp.readStdout().trim().equals("ok-child")) {
                throw new IllegalStateException("Fast child failed: rc=" + rc);
            }
        }
        checks++;

        // Hanging parent spawning a sleeping grandchild hits monotonic deadline and kills the whole tree.
        Path grandchildPidFile = work.resolve("grandchild.pid");
        ProcessLauncher.LaunchSpec hangSpec = new ProcessLauncher.LaunchSpec(
            List.of("sh", "-c", "sleep 60 & echo $! > \"" + grandchildPidFile + "\"; wait"),
            work, Map.of(), true, work.resolve("hang.out"), work.resolve("hang.err")
        );
        long parentPid;
        try (ProcessLauncher.ManagedProcess mp = ProcessLauncher.launch(hangSpec)) {
            parentPid = mp.pid();
            long waitEnd = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (!Files.exists(grandchildPidFile) && System.nanoTime() < waitEnd) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted waiting for grandchild PID", ex);
                }
            }
            expectFailure("process timeout tree kill", () -> mp.awaitExitOrKill(Duration.ofMillis(250)));
        }
        if (ProcessHandle.of(parentPid).map(ProcessHandle::isAlive).orElse(false)) {
            throw new IllegalStateException("Parent process survived timeout tree kill: " + parentPid);
        }
        if (Files.exists(grandchildPidFile)) {
            String rawPid = Files.readString(grandchildPidFile, StandardCharsets.UTF_8).trim();
            if (!rawPid.isEmpty()) {
                long childPid = Long.parseLong(rawPid);
                if (ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false)) {
                    ProcessHandle.of(childPid).ifPresent(ProcessHandle::destroyForcibly);
                    throw new IllegalStateException("Grandchild process survived timeout tree kill: " + childPid);
                }
            }
        }
        checks++;
        return checks;
    }

    /**
     * Asserts that a negative control block throws an exception, failing if it unexpectedly succeeds.
     *
     * @param label descriptive name of the negative control
     * @param action negative control action expected to throw
     */
    private static void expectFailure(String label, ThrowingAction action) {
        try {
            action.run();
        } catch (Exception expected) {
            return;
        }
        throw new IllegalStateException("Negative control unexpectedly passed: " + label);
    }

    /**
     * Requires a rejection for the intended reason even when the fixture omits later qualification inputs.
     *
     * @param reason required diagnostic fragment
     * @param action control that must reject a specific change
     * @throws IOException if the fixture itself fails
     */
    private static void expectRejection(String reason, ThrowingAction action) throws IOException {
        try {
            action.run();
        } catch (IllegalStateException expected) {
            if (expected.getMessage().contains(reason)) {
                return;
            }
            throw expected;
        } catch (Exception ex) {
            throw new IOException("Expected rejection for " + reason, ex);
        }
        throw new IllegalStateException("Negative control unexpectedly passed: " + reason);
    }

    /**
     * Runs a short command inside a working directory and fails if it exits non-zero.
     *
     * @param dir working directory
     * @param cmd command tokens
     * @return standard output and diagnostics of the completed command
     * @throws IOException if execution fails
     */
    private static String runCmd(Path dir, String... cmd) throws IOException {
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            int rc = p.waitFor();
            if (rc != 0) {
                throw new IOException("Command failed (" + rc + "): " + String.join(" ", cmd) + "\n" + out);
            }
            return out;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted running command", ex);
        }
    }

    /**
     * Recursively deletes a temporary scratch directory tree.
     *
     * @param root directory to remove
     * @throws IOException if traversal or deletion fails
     */
    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        List<Path> paths = new ArrayList<>();
        try (var walk = Files.walk(root)) {
            walk.forEach(paths::add);
        }
        paths.sort(Comparator.reverseOrder());
        for (Path p : paths) {
            Files.deleteIfExists(p);
        }
    }

    /** Functional interface for negative-control lambdas that may throw checked exceptions. */
    @FunctionalInterface
    private interface ThrowingAction {
        /**
         * Executes the negative control block.
         *
         * @throws Exception expected failure
         */
        void run() throws Exception;
    }
}
