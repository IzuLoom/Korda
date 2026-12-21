package lab.packagecheck;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.classfile.Annotation;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassSignature;
import java.lang.classfile.attribute.PermittedSubclassesAttribute;
import java.lang.classfile.attribute.RecordAttribute;
import java.lang.classfile.attribute.RecordComponentInfo;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.classfile.attribute.SignatureAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.AccessFlag;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import lab.bootstrap.DigestSets;
import lab.bootstrap.JvmIdentity;
import lab.bootstrap.PublicationVersion;
import lab.bootstrap.RunManifest;
import lab.stage.PublicationStageVerifier;
import lab.stage.StageManifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Unit tests for {@link StageManifest} and {@link PublicationStageVerifier} covering every SR-LAB
 * manifest field, nonlocal destination rejection, reused output trees, dirty worktrees, altered
 * descriptors, stale sources, missing hashes, mismatched classifiers, bytecode version controls,
 * constant-pool isolation, and archive hygiene.
 */
public final class StageManifestAndVerifierTest {
    /** Fixed 40-char lowercase synthetic SHA used in isolated unit fixtures. */
    private static final String SAMPLE_SHA = "4f124b9ea4c0015abdfe4a4ec412b696699fccd1";
    /** Matching synthetic immutable publication version. */
    private static final String SAMPLE_VERSION = PublicationVersion.current().forCommit(SAMPLE_SHA);
    /** Fixed 64-char synthetic SHA-256 digest used in manifest parsing controls. */
    private static final String SAMPLE_HASH = "a".repeat(64);
    /** Lowercase hex encoder for synthetic checksum sidecar generation. */
    private static final HexFormat LOWER_HEX = HexFormat.of();

    /** Exact 40 SR-API public class binary names synthesized in unit fixtures. */
    private static final List<String> CORE_PUBLIC_CLASSES = List.of(
        "io.github.izuloom.korda.signalr.HubValue",
        "io.github.izuloom.korda.signalr.HubValue$Null",
        "io.github.izuloom.korda.signalr.HubValue$Bool",
        "io.github.izuloom.korda.signalr.HubValue$Text",
        "io.github.izuloom.korda.signalr.HubValue$Int",
        "io.github.izuloom.korda.signalr.HubValue$Decimal",
        "io.github.izuloom.korda.signalr.HubValue$Binary",
        "io.github.izuloom.korda.signalr.HubValue$Sequence",
        "io.github.izuloom.korda.signalr.HubValue$ObjectValue",
        "io.github.izuloom.korda.signalr.HubCodec",
        "io.github.izuloom.korda.signalr.HubCodecs",
        "io.github.izuloom.korda.signalr.ServerOptions",
        "io.github.izuloom.korda.signalr.SignalRServer",
        "io.github.izuloom.korda.signalr.HubEndpoint",
        "io.github.izuloom.korda.signalr.HubEndpoint$Builder",
        "io.github.izuloom.korda.signalr.HubIdentity",
        "io.github.izuloom.korda.signalr.HubAccess",
        "io.github.izuloom.korda.signalr.HubLifecycle",
        "io.github.izuloom.korda.signalr.HubConnection",
        "io.github.izuloom.korda.signalr.HubCall",
        "io.github.izuloom.korda.signalr.Arguments",
        "io.github.izuloom.korda.signalr.HubArguments",
        "io.github.izuloom.korda.signalr.HubMethod",
        "io.github.izuloom.korda.signalr.HubStream",
        "io.github.izuloom.korda.signalr.CancellationToken",
        "io.github.izuloom.korda.signalr.CancellationToken$Registration",
        "io.github.izuloom.korda.signalr.CancellationSource",
        "io.github.izuloom.korda.signalr.HubAudience",
        "io.github.izuloom.korda.signalr.HubAudience$Kind",
        "io.github.izuloom.korda.signalr.HubClients",
        "io.github.izuloom.korda.signalr.HubGroups",
        "io.github.izuloom.korda.signalr.HubException",
        "io.github.izuloom.korda.signalr.HubFailure",
        "io.github.izuloom.korda.signalr.HubFailure$Code",
        "io.github.izuloom.korda.signalr.spi.TransportRequest",
        "io.github.izuloom.korda.signalr.spi.Exchange",
        "io.github.izuloom.korda.signalr.spi.Format",
        "io.github.izuloom.korda.signalr.spi.SocketListener",
        "io.github.izuloom.korda.signalr.spi.SocketWriter",
        "io.github.izuloom.korda.signalr.spi.BodyTooLargeException"
    );

    /** Exact 28 top-level SR-API HTML pages synthesized in unit fixtures. */
    private static final List<String> CORE_JAVADOC_PAGES = List.of(
        "io/github/izuloom/korda/signalr/Arguments.html",
        "io/github/izuloom/korda/signalr/CancellationSource.html",
        "io/github/izuloom/korda/signalr/CancellationToken.html",
        "io/github/izuloom/korda/signalr/HubAccess.html",
        "io/github/izuloom/korda/signalr/HubArguments.html",
        "io/github/izuloom/korda/signalr/HubAudience.html",
        "io/github/izuloom/korda/signalr/HubCall.html",
        "io/github/izuloom/korda/signalr/HubClients.html",
        "io/github/izuloom/korda/signalr/HubCodec.html",
        "io/github/izuloom/korda/signalr/HubCodecs.html",
        "io/github/izuloom/korda/signalr/HubConnection.html",
        "io/github/izuloom/korda/signalr/HubEndpoint.html",
        "io/github/izuloom/korda/signalr/HubException.html",
        "io/github/izuloom/korda/signalr/HubFailure.html",
        "io/github/izuloom/korda/signalr/HubGroups.html",
        "io/github/izuloom/korda/signalr/HubIdentity.html",
        "io/github/izuloom/korda/signalr/HubLifecycle.html",
        "io/github/izuloom/korda/signalr/HubMethod.html",
        "io/github/izuloom/korda/signalr/HubStream.html",
        "io/github/izuloom/korda/signalr/HubValue.html",
        "io/github/izuloom/korda/signalr/ServerOptions.html",
        "io/github/izuloom/korda/signalr/SignalRServer.html",
        "io/github/izuloom/korda/signalr/spi/BodyTooLargeException.html",
        "io/github/izuloom/korda/signalr/spi/Exchange.html",
        "io/github/izuloom/korda/signalr/spi/Format.html",
        "io/github/izuloom/korda/signalr/spi/SocketListener.html",
        "io/github/izuloom/korda/signalr/spi/SocketWriter.html",
        "io/github/izuloom/korda/signalr/spi/TransportRequest.html"
    );

    /** Creates the fast SR-PACKAGE manifest and stage verifier unit test suite. */
    public StageManifestAndVerifierTest() {}

    /** Keeps release coordinates isolated from SHA-qualified candidates and rejects noncanonical versions. */
    @Test
    void releaseSelectionRequiresAnExactStableVersionAndFullCommit() {
        var qualification = new PublicationVersion(null);
        String qualified = "0.1.0-sr." + SAMPLE_SHA;
        assertEquals(qualified, qualification.forCommit(SAMPLE_SHA));
        qualification.requireStaged(qualified);
        assertThrows(IllegalArgumentException.class, () -> qualification.requireStaged("0.1.0"));
        assertThrows(IllegalArgumentException.class, () -> qualification.requireStaged(qualified + "a"));
        for (String version : List.of("0.1.0", "12.34.56")) {
            var release = new PublicationVersion(version);
            assertEquals(version, release.forCommit(SAMPLE_SHA));
            release.requireStaged(version);
            assertThrows(IllegalArgumentException.class, () -> release.forCommit(SAMPLE_SHA.substring(1)));
            assertThrows(IllegalArgumentException.class, () -> release.requireStaged("0.1.1"));
            assertThrows(IllegalArgumentException.class, () -> release.requireStaged(qualified));
        }
        for (String invalid : List.of("", " ", "v0.1.0", "0.1", "0.1.0.1", "00.1.0", "0.01.0", "0.1.00",
                "0.1.0\n", " 0.1.0", "0.1.0-SNAPSHOT", "0.1.0+build", "0.1.0-rc.1", qualified, "../0.1.0")) {
            assertThrows(IllegalArgumentException.class, () -> new PublicationVersion(invalid), invalid);
        }
    }

    /**
     * Rejects a manifest or repository from the opposite mode before inspecting any staged bytes.
     *
     * @param root empty directory to distinguish version rejection from missing artifact failures
     */
    @Test
    void manifestAndStageRequireTheRequestedVersion(@TempDir Path root) {
        String release = System.getenv("KORDA_SIGNALR_RELEASE_VERSION");
        String qualified = "0.1.0-sr." + SAMPLE_SHA;
        assertEquals(release == null ? qualified : release, SAMPLE_VERSION);
        String other = release == null ? "0.1.0" : qualified;
        String differentRelease = "0.1.1".equals(release) ? "1.0.0" : "0.1.1";
        String json = sampleManifest("/tmp/verified-upstream").toJson();
        for (String wrong : List.of(other, differentRelease, "0.1.0-sr." + "b".repeat(40), "0-SNAPSHOT")) {
            assertThrows(IllegalArgumentException.class, () -> StageManifest.parseStrict(json.replace(
                "\"version\":\"" + SAMPLE_VERSION + "\"", "\"version\":\"" + wrong + "\"")));
        }
        assertThrows(IllegalArgumentException.class, () -> PublicationStageVerifier.verify(root, other, null));
    }

    /**
     * Verifies canonical round-trip serialization and strict parsing across all 13 SR-LAB top-level
     * fields, nested {@code files}, {@code tools}, {@code producer} objects, and artifact lookups.
     */
    @Test
    void manifestRoundTripCoversEverySrLabField() {
        RunManifest manifest = sampleManifest("/tmp/verified-upstream");
        String json = StageManifest.formatCanonical(manifest);
        assertTrue(json.endsWith("\n"), "Canonical manifest JSON must end with LF");
        RunManifest reparsed = StageManifest.parseStrict(json);
        assertEquals(manifest, reparsed);
        assertEquals(SAMPLE_HASH, StageManifest.lookupArtifact(reparsed, "signalr", ".jar").sha256());
        assertEquals(SAMPLE_HASH, StageManifest.lookupArtifact(reparsed, "signalr-spring", ".pom").sha256());
        assertThrows(IllegalStateException.class,
            () -> StageManifest.lookupArtifact(reparsed, "signalr", "-missing.jar"));
    }

    /**
     * Verifies that mutating, duplicating, adding, or omitting any required SR-LAB manifest field is rejected strictly.
     */
    @Test
    void manifestRejectsMalformedOrMissingFields() {
        RunManifest sample = sampleManifest("/tmp/verified-upstream");
        String validJson = StageManifest.formatCanonical(sample);
        List<String> brokenInputs = List.of(
            validJson.replace("\"schema\":1", "\"schema\":2"),
            validJson.replace("\"schema\":1,", ""),
            validJson.replace("\"schema\":1", "\"schema\":1,\"schema\":1"),
            validJson.replace("\"repository\":\"repo\"", "\"repository\":\"../repo\""),
            validJson.replace(SAMPLE_VERSION, "0-SNAPSHOT"),
            validJson.replace(RunManifest.EXPECTED_UPSTREAM_SHA, "b".repeat(40)),
            validJson.replace("\"/tmp/verified-upstream\"", "\"relative/upstream\""),
            validJson.replace("\"gradle\":\"9.8.1\"", "\"gradle\":\"9.8.0\""),
            validJson.replace("\"dotnetSdk\":\"11.0.101\"", "\"dotnetSdk\":\"11.0.100\""),
            validJson.replace("\"framework\":\"11.0.1\"", "\"framework\":\"11.0.0\""),
            validJson.replace("\"node\":\"24.23.0\"", "\"node\":\"24.22.0\""),
            validJson.replace("\"seed\":114514", "\"seed\":\"114514\""),
            validJson.replace("\"os\":\"Linux\"", "\"os\":\"\""),
            validJson.replace("\"locks\":\"" + sample.locks() + "\"", "\"locks\":\"short\""),
            validJson.replace("\"fixtures\":\"" + SAMPLE_HASH + "\"", "\"extra\":1,\"fixtures\":\"" + SAMPLE_HASH + "\"")
        );
        for (String broken : brokenInputs) {
            assertThrows(IllegalArgumentException.class, () -> StageManifest.parseStrict(broken),
                "Expected rejection for malformed manifest: " + broken);
        }
    }

    /**
     * Verifies that local-only staging URI validation accepts the owned {@code file://} repository
     * and rejects remote schemes, remote hosts, query/fragment parameters, symlinks, and outside roots.
     *
     * @param tempDir temporary scratch root
     * @throws IOException if creating scratch directories fails
     */
    @Test
    void rejectsNonlocalPublicationDestinations(@TempDir Path tempDir) throws IOException {
        Path ownedRepo = Files.createDirectories(tempDir.resolve("run-a/repo"));
        Path outsideRepo = Files.createDirectories(tempDir.resolve("run-b/repo"));
        Path symlinkRepo = Files.createSymbolicLink(tempDir.resolve("symlink-repo"), ownedRepo);

        Path verified = StageManifest.validateLocalStagingUri(ownedRepo.toUri(), ownedRepo);
        assertEquals(ownedRepo.toRealPath(), verified);

        List<URI> forbidden = List.of(
            URI.create("https://repo1.maven.org/maven2"),
            URI.create("http://127.0.0.1:8080/repo"),
            URI.create("sftp://example.invalid/repo"),
            URI.create("file://remote-host" + ownedRepo.toUri().getRawPath()),
            URI.create(ownedRepo.toUri() + "?token=abc"),
            URI.create(ownedRepo.toUri() + "#frag"),
            outsideRepo.toUri(),
            symlinkRepo.toUri()
        );
        for (URI uri : forbidden) {
            assertThrows(RuntimeException.class, () -> StageManifest.validateLocalStagingUri(uri, ownedRepo),
                "Expected rejection for nonlocal or unowned URI: " + uri);
        }
    }

    /**
     * Verifies that acquiring a run directory fails closed on a reused output tree, a symlinked run root,
     * and leftover unsealed temporary manifest files.
     *
     * @param tempDir temporary scratch root
     * @throws IOException if creating scratch directories fails
     */
    @Test
    void rejectsReusedOutputTreeAndUnsealedTempManifest(@TempDir Path tempDir) throws IOException {
        Path fakeKorda = Files.createDirectories(tempDir.resolve("korda"));
        Path manifestPath = tempDir.resolve("run-1/run.json");
        Path runDir = StageManifest.acquireExclusiveRunRoot(manifestPath, fakeKorda);
        assertTrue(Files.isDirectory(runDir.resolve("repo")));
        assertTrue(Files.isDirectory(runDir.resolve("results")));

        assertThrows(IllegalStateException.class,
            () -> StageManifest.acquireExclusiveRunRoot(manifestPath, fakeKorda),
            "Reused output directory must be rejected");

        Files.writeString(runDir.resolve("run.json.tmp.interrupted"), "partial", StandardCharsets.UTF_8);
        IllegalStateException tempEx = assertThrows(IllegalStateException.class,
            () -> StageManifest.acquireExclusiveRunRoot(manifestPath, fakeKorda));
        assertTrue(tempEx.getMessage().contains("run.json.tmp"),
            "Expected diagnostic mentioning unsealed run.json.tmp*: " + tempEx.getMessage());

        Path linkRun = Files.createSymbolicLink(tempDir.resolve("run-link"), runDir);
        assertThrows(RuntimeException.class,
            () -> StageManifest.acquireExclusiveRunRoot(linkRun.resolve("run.json"), fakeKorda));
    }

    /**
     * Verifies that {@link StageManifest#sealAndVerify} rejects both tracked modifications and untracked
     * files in the Korda Git working tree.
     *
     * @param tempDir temporary scratch root
     * @throws Exception if setting up the temporary Git repository fails
     */
    @Test
    void rejectsDirtyGitWorktreeForTrackedAndUntrackedChanges(@TempDir Path tempDir) throws Exception {
        Path gitRepo = Files.createDirectories(tempDir.resolve("fake-korda"));
        runGit(gitRepo, "init");
        runGit(gitRepo, "config", "user.email", "test@example.invalid");
        runGit(gitRepo, "config", "user.name", "Test User");
        Path tracked = gitRepo.resolve("tracked.txt");
        Files.writeString(tracked, "clean\n", StandardCharsets.UTF_8);
        runGit(gitRepo, "add", "tracked.txt");
        runGit(gitRepo, "commit", "-m", "initial");

        Path runDir = StageManifest.acquireExclusiveRunRoot(tempDir.resolve("run-dirty/run.json"), gitRepo);
        Path fakeUpstream = Files.createDirectories(tempDir.resolve("fake-upstream"));

        // Tracked modification must fail closed.
        Files.writeString(tracked, "modified\n", StandardCharsets.UTF_8);
        IllegalStateException trackedEx = assertThrows(IllegalStateException.class,
            () -> StageManifest.sealAndVerify(runDir.resolve("run.json"), gitRepo, fakeUpstream, "9.8.1"));
        assertTrue(trackedEx.getMessage().contains("clean"),
            "Expected dirty worktree diagnostic: " + trackedEx.getMessage());

        // Restore tracked file and add an untracked file; must still fail closed.
        Files.writeString(tracked, "clean\n", StandardCharsets.UTF_8);
        Files.writeString(gitRepo.resolve("stray.txt"), "untracked\n", StandardCharsets.UTF_8);
        IllegalStateException untrackedEx = assertThrows(IllegalStateException.class,
            () -> StageManifest.sealAndVerify(runDir.resolve("run.json"), gitRepo, fakeUpstream, "9.8.1"));
        assertTrue(untrackedEx.getMessage().contains("clean"),
            "Expected untracked dirty worktree diagnostic: " + untrackedEx.getMessage());
    }

    /**
     * Verifies that runtime class-origin inspection accepts an exact matching JAR and SHA-256
     * and rejects digest or path mismatches.
     *
     * @throws Exception if resolving or hashing the test JAR fails
     */
    @Test
    void verifiesLoadedClassOriginAndRejectsDigestMismatch() throws Exception {
        Path junitJar = Path.of(Test.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        String actualSha = DigestSets.sha256Hex(junitJar);
        assertEquals(junitJar, StageManifest.verifyLoadedClassOrigin(Test.class, junitJar, actualSha));
        assertEquals(junitJar, StageManifest.verifyLoadedClassOrigin(Test.class, null, actualSha));

        assertThrows(IllegalStateException.class,
            () -> StageManifest.verifyLoadedClassOrigin(Test.class, junitJar, "0".repeat(64)));
        assertThrows(IllegalStateException.class,
            () -> StageManifest.verifyLoadedClassOrigin(Test.class, junitJar.resolveSibling("other.jar"), actualSha));
    }

    /**
     * Verifies that {@link PublicationStageVerifier#verify(Path, String, Path)} accepts a complete,
     * self-contained synthetic two-family 71.0 staged repository and rejects an empty staging root.
     *
     * @param tempDir temporary scratch root
     * @throws IOException if building or auditing synthetic staged publications fails
     */
    @Test
    void stageVerifierAcceptsValidSyntheticStageAndRejectsEmptyRoot(@TempDir Path tempDir) throws IOException {
        Path emptyRun = Files.createDirectories(tempDir.resolve("empty-run"));
        Files.createDirectories(emptyRun.resolve("repo"));
        assertThrows(IllegalStateException.class,
            () -> PublicationStageVerifier.verify(emptyRun, SAMPLE_VERSION, null));

        SyntheticStage stage = createValidSyntheticStage(tempDir.resolve("valid"));
        PublicationStageVerifier.VerificationReport report =
            PublicationStageVerifier.verify(stage.runDir(), SAMPLE_VERSION, stage.kordaRoot());
        assertEquals(SAMPLE_VERSION, report.version());
        assertEquals(40, report.coreClassCount());
        assertEquals(5, report.springClassCount());
        assertEquals(60, report.totalStagedFiles());
    }

    /**
     * Verifies negative controls for altered {@code .pom} descriptors: snapshot, version drift, wrong scope,
     * missing dependency, added {@code <parent>}, and added {@code <repositories>}.
     *
     * @param tempDir temporary scratch root
     * @throws IOException if writing mutated fixtures fails
     */
    @Test
    void stageVerifierRejectsAlteredPomDescriptors(@TempDir Path tempDir) throws IOException {
        String corePomRel = "repo/io/github/izuloom/korda/signalr/" + SAMPLE_VERSION + "/signalr-" + SAMPLE_VERSION + ".pom";
        List<String> mutations = List.of(
            "snapshot",
            "wrongVersion",
            "wrongRuntimeVersion",
            "wrongScope",
            "missingDep",
            "addedParent",
            "addedRepos"
        );
        for (String kind : mutations) {
            SyntheticStage stage = createValidSyntheticStage(tempDir.resolve("pom-" + kind));
            Path pomFile = stage.runDir().resolve(corePomRel);
            String pom = Files.readString(pomFile, StandardCharsets.UTF_8);
            String broken = switch (kind) {
                case "snapshot" -> pom.replace("Korda SignalR", "Korda SignalR SNAPSHOT");
                case "wrongVersion" -> pom.replace(SAMPLE_VERSION, "0.1.0-sr." + "e".repeat(40));
                case "wrongRuntimeVersion" -> pom.replace("<version>0.9.12</version>", "<version>0.9.11</version>");
                case "wrongScope" -> pom.replaceFirst("<scope>runtime</scope>", "<scope>compile</scope>");
                case "missingDep" -> pom.replace(
                    "<dependency><groupId>org.msgpack</groupId><artifactId>msgpack-core</artifactId><version>0.9.12</version><scope>runtime</scope></dependency>",
                    "");
                case "addedParent" -> pom.replace(
                    "<modelVersion>4.0.0</modelVersion>",
                    "<modelVersion>4.0.0</modelVersion><parent><groupId>x</groupId><artifactId>y</artifactId><version>1</version></parent>");
                case "addedRepos" -> pom.replace(
                    "</project>",
                    "<repositories><repository><id>r</id><url>https://example.invalid</url></repository></repositories></project>");
                default -> throw new AssertionError(kind);
            };
            assertTrue(!pom.equals(broken), "Mutation did not change the POM: " + kind);
            writeWithSidecars(pomFile, broken.getBytes(StandardCharsets.UTF_8));
            assertThrows(IllegalStateException.class,
                () -> PublicationStageVerifier.verify(stage.runDir(), SAMPLE_VERSION, null),
                "Expected POM rejection for mutation: " + kind);
        }
    }

    /**
     * Rejects transitive dependencies hidden in a Maven profile outside the direct dependency list.
     *
     * @param tempDir private scratch root for this copy of the publication
     * @throws IOException if preparing or inspecting the altered POM fails
     */
    @Test
    void rejectsProfileDependencies(@TempDir Path tempDir) throws IOException {
        SyntheticStage stage = createValidSyntheticStage(tempDir);
        Path pom = stage.runDir().resolve("repo/io/github/izuloom/korda/signalr/" + SAMPLE_VERSION)
            .resolve("signalr-" + SAMPLE_VERSION + ".pom");
        String profile = """
            <profiles><profile>
              <id>extra</id><activation><activeByDefault>true</activeByDefault></activation>
              <dependencies><dependency>
                <groupId>org.springframework</groupId><artifactId>spring-webmvc</artifactId><version>7.1.0</version>
              </dependency></dependencies>
            </profile></profiles>
            """;
        writeWithSidecars(pom, Files.readString(pom).replace("</project>", profile + "</project>")
            .getBytes(StandardCharsets.UTF_8));
        var failure = assertThrows(IllegalStateException.class,
            () -> PublicationStageVerifier.verify(stage.runDir(), SAMPLE_VERSION, null));
        assertTrue(failure.getMessage().contains("profiles"), failure::getMessage);
    }

    /**
     * Changes one Gradle selection attribute without changing the variant name or any artifact.
     *
     * @param original attribute value advertised by the producer
     * @param replacement value for a different variant
     * @param tempDir private scratch root for the modified metadata
     * @throws IOException if preparing or inspecting the altered module fails
     */
    @ParameterizedTest
    @CsvSource({"java-api,java-runtime", "java-runtime,java-api", "sources,javadoc", "javadoc,sources",
        "library,documentation", "external,shadowed", "jar,classes"})
    void rejectsMislabelledVariants(String original, String replacement, @TempDir Path tempDir) throws IOException {
        SyntheticStage stage = createValidSyntheticStage(tempDir);
        Path module = stage.runDir().resolve("repo/io/github/izuloom/korda/signalr/" + SAMPLE_VERSION)
            .resolve("signalr-" + SAMPLE_VERSION + ".module");
        String json = Files.readString(module);
        String changed = json.replaceFirst(":\"" + original + "\"", ":\"" + replacement + "\"");
        assertTrue(!json.equals(changed), "Missing fixture value " + original);
        writeWithSidecars(module, changed.getBytes(StandardCharsets.UTF_8));
        var failure = assertThrows(IllegalStateException.class,
            () -> PublicationStageVerifier.verify(stage.runDir(), SAMPLE_VERSION, null));
        assertTrue(failure.getMessage().contains("attributes"), failure::getMessage);
    }

    /**
     * Verifies negative controls for altered Gradle {@code .module} descriptors: JVM version 25,
     * missing transitive core dependency in {@code signalr-spring}, mismatched variant hash, and swapped classifiers.
     *
     * @param tempDir temporary scratch root
     * @throws IOException if writing mutated fixtures fails
     */
    @Test
    void stageVerifierRejectsAlteredModuleDescriptorsAndSwappedClassifiers(@TempDir Path tempDir) throws IOException {
        String coreModRel = "repo/io/github/izuloom/korda/signalr/" + SAMPLE_VERSION + "/signalr-" + SAMPLE_VERSION + ".module";
        String springModRel = "repo/io/github/izuloom/korda/signalr-spring/" + SAMPLE_VERSION + "/signalr-spring-" + SAMPLE_VERSION + ".module";

        // 1. org.gradle.jvm.version=25
        SyntheticStage s1 = createValidSyntheticStage(tempDir.resolve("mod-jvm25"));
        Path m1 = s1.runDir().resolve(coreModRel);
        writeWithSidecars(m1, Files.readString(m1, StandardCharsets.UTF_8)
            .replace("\"org.gradle.jvm.version\":27", "\"org.gradle.jvm.version\":25")
            .getBytes(StandardCharsets.UTF_8));
        assertThrows(IllegalStateException.class, () -> PublicationStageVerifier.verify(s1.runDir(), SAMPLE_VERSION, null));

        // 2. missing core dep in signalr-spring.module
        SyntheticStage s2 = createValidSyntheticStage(tempDir.resolve("mod-missing-core"));
        Path m2 = s2.runDir().resolve(springModRel);
        writeWithSidecars(m2, Files.readString(m2, StandardCharsets.UTF_8)
            .replace("{\"group\":\"io.github.izuloom.korda\",\"module\":\"signalr\",\"version\":{\"requires\":\"" + SAMPLE_VERSION + "\"}},", "")
            .getBytes(StandardCharsets.UTF_8));
        assertThrows(IllegalStateException.class, () -> PublicationStageVerifier.verify(s2.runDir(), SAMPLE_VERSION, null));

        // 3. wrong sha256 inside .module
        SyntheticStage s3 = createValidSyntheticStage(tempDir.resolve("mod-wrong-hash"));
        Path m3 = s3.runDir().resolve(coreModRel);
        String coreJarSha = DigestSets.sha256Hex(
            s3.runDir().resolve("repo/io/github/izuloom/korda/signalr/" + SAMPLE_VERSION + "/signalr-" + SAMPLE_VERSION + ".jar"));
        writeWithSidecars(m3, Files.readString(m3, StandardCharsets.UTF_8)
            .replace(coreJarSha, "0".repeat(64))
            .getBytes(StandardCharsets.UTF_8));
        assertThrows(IllegalStateException.class, () -> PublicationStageVerifier.verify(s3.runDir(), SAMPLE_VERSION, null));

        // 4. swapped -sources.jar and -javadoc.jar in .module
        SyntheticStage s4 = createValidSyntheticStage(tempDir.resolve("mod-swapped"));
        Path m4 = s4.runDir().resolve(coreModRel);
        String swapped = Files.readString(m4, StandardCharsets.UTF_8)
            .replace("-sources.jar", "-TMP.jar")
            .replace("-javadoc.jar", "-sources.jar")
            .replace("-TMP.jar", "-javadoc.jar");
        writeWithSidecars(m4, swapped.getBytes(StandardCharsets.UTF_8));
        assertThrows(IllegalStateException.class, () -> PublicationStageVerifier.verify(s4.runDir(), SAMPLE_VERSION, null));
    }

    /**
     * Verifies negative controls for stale sources, missing or tampered checksum sidecars,
     * unexpected classifiers, and 1-family or 3-family layouts.
     *
     * @param tempDir temporary scratch root
     * @throws IOException if mutating synthetic staged files fails
     */
    @Test
    void stageVerifierRejectsStaleSourcesMissingHashesClassifiersAndFamilyDrift(@TempDir Path tempDir)
            throws IOException {
        // 1. Stale source in -sources.jar vs committed kordaRoot
        SyntheticStage stale = createValidSyntheticStage(tempDir.resolve("stale-source"));
        Path committedFile = stale.kordaRoot()
            .resolve("modules/signalr/src/main/java/io/github/izuloom/korda/signalr/HubValue.java");
        Files.writeString(committedFile, "package io.github.izuloom.korda.signalr; // edited after build\n", StandardCharsets.UTF_8);
        assertThrows(IllegalStateException.class,
            () -> PublicationStageVerifier.verify(stale.runDir(), SAMPLE_VERSION, stale.kordaRoot()));

        // 2. Missing .sha1 sidecar
        SyntheticStage missingSha1 = createValidSyntheticStage(tempDir.resolve("missing-sha1"));
        Files.delete(missingSha1.runDir().resolve(
            "repo/io/github/izuloom/korda/signalr/" + SAMPLE_VERSION + "/signalr-" + SAMPLE_VERSION + ".jar.sha1"));
        assertThrows(IllegalStateException.class,
            () -> PublicationStageVerifier.verify(missingSha1.runDir(), SAMPLE_VERSION, null));

        // 3. Missing .sha256 sidecar
        SyntheticStage missingSha256 = createValidSyntheticStage(tempDir.resolve("missing-sha256"));
        Files.delete(missingSha256.runDir().resolve(
            "repo/io/github/izuloom/korda/signalr-spring/" + SAMPLE_VERSION + "/signalr-spring-" + SAMPLE_VERSION + ".pom.sha256"));
        assertThrows(IllegalStateException.class,
            () -> PublicationStageVerifier.verify(missingSha256.runDir(), SAMPLE_VERSION, null));

        // 4. Tampered .md5 sidecar
        SyntheticStage tamperedMd5 = createValidSyntheticStage(tempDir.resolve("tampered-md5"));
        Files.writeString(tamperedMd5.runDir().resolve(
            "repo/io/github/izuloom/korda/signalr/" + SAMPLE_VERSION + "/signalr-" + SAMPLE_VERSION + ".jar.md5"),
            "0".repeat(32), StandardCharsets.UTF_8);
        assertThrows(IllegalStateException.class,
            () -> PublicationStageVerifier.verify(tamperedMd5.runDir(), SAMPLE_VERSION, null));

        // 5. Unexpected -tests.jar classifier
        SyntheticStage extraClassifier = createValidSyntheticStage(tempDir.resolve("extra-tests-jar"));
        Files.write(extraClassifier.runDir().resolve(
            "repo/io/github/izuloom/korda/signalr/" + SAMPLE_VERSION + "/signalr-" + SAMPLE_VERSION + "-tests.jar"),
            new byte[] {1, 2, 3});
        assertThrows(IllegalStateException.class,
            () -> PublicationStageVerifier.verify(extraClassifier.runDir(), SAMPLE_VERSION, null));

        // 6. Only 1 artifact family
        SyntheticStage oneFamily = createValidSyntheticStage(tempDir.resolve("one-family"));
        ConsumerTooling.deleteRecursively(oneFamily.runDir().resolve("repo/io/github/izuloom/korda/signalr-spring"));
        assertThrows(IllegalStateException.class,
            () -> PublicationStageVerifier.verify(oneFamily.runDir(), SAMPLE_VERSION, null));

        // 7. 3 artifact families
        SyntheticStage threeFamilies = createValidSyntheticStage(tempDir.resolve("three-families"));
        Files.createDirectories(threeFamilies.runDir().resolve("repo/io/github/izuloom/korda/extra"));
        assertThrows(IllegalStateException.class,
            () -> PublicationStageVerifier.verify(threeFamilies.runDir(), SAMPLE_VERSION, null));
    }

    /**
     * Verifies negative controls for bytecode major/minor versions (69.0 and preview 71.65535),
     * {@code internal/} Javadoc leaks, missing {@code AutoConfiguration.imports}, forbidden native/credential
     * assets, duplicate ZIP entries, path traversal ZIP entries, Kotlin metadata annotations, and
     * constant-pool leaks.
     *
     * @param tempDir temporary scratch root
     * @throws IOException if building mutated JARs fails
     */
    @Test
    void stageVerifierRejectsBytecodeHygieneJavadocAndIsolationViolations(@TempDir Path tempDir) throws IOException {
        // 1. Bytecode major 69 (Java 25)
        assertMutatedCoreJarRejected(tempDir.resolve("major-69"), entries -> {
            byte[] cls = entries.get("io/github/izuloom/korda/signalr/HubCodecs.class").clone();
            cls[7] = 69;
            entries.put("io/github/izuloom/korda/signalr/HubCodecs.class", cls);
        });

        // 2. Preview minor 65535 (71.65535)
        assertMutatedCoreJarRejected(tempDir.resolve("preview-minor"), entries -> {
            byte[] cls = entries.get("io/github/izuloom/korda/signalr/HubCodecs.class").clone();
            cls[4] = (byte) 0xFF;
            cls[5] = (byte) 0xFF;
            entries.put("io/github/izuloom/korda/signalr/HubCodecs.class", cls);
        });

        // 3. Native .so asset in JAR
        assertMutatedCoreJarRejected(tempDir.resolve("native-so"),
            entries -> entries.put("META-INF/native/libsignalr.so", new byte[] {0x7F, 'E', 'L', 'F'}));

        // 4. Credential .pem asset in JAR
        assertMutatedCoreJarRejected(tempDir.resolve("cred-pem"),
            entries -> entries.put("META-INF/server.pem", "-----BEGIN PRIVATE KEY-----\n".getBytes(StandardCharsets.UTF_8)));

        // 5. .. traversal ZIP path in JAR
        assertMutatedCoreJarRejected(tempDir.resolve("zip-traversal"),
            entries -> entries.put("../escape.txt", "bad".getBytes(StandardCharsets.UTF_8)));

        // 6. Lkotlin/Metadata; annotation leak in signalr.jar
        assertMutatedCoreJarRejected(tempDir.resolve("kotlin-metadata"), entries -> {
            byte[] tainted = ClassFile.of().build(ClassDesc.of("io.github.izuloom.korda.signalr.HubCodecs"), cb -> {
                cb.withVersion(71, 0);
                cb.withFlags(AccessFlag.PUBLIC, AccessFlag.FINAL);
                cb.with(RuntimeVisibleAnnotationsAttribute.of(
                    Annotation.of(ClassDesc.ofDescriptor("Lkotlin/Metadata;"))));
            });
            entries.put("io/github/izuloom/korda/signalr/HubCodecs.class", tainted);
        });

        // 7. Duplicate ZIP entry inside signalr.jar
        SyntheticStage dupStage = createValidSyntheticStage(tempDir.resolve("dup-zip"));
        Map<String, byte[]> dupEntries = buildValidCoreJarEntries();
        dupEntries.put("META-INF/dup-a.txt", "x".getBytes(StandardCharsets.UTF_8));
        dupEntries.put("META-INF/dup-b.txt", "x".getBytes(StandardCharsets.UTF_8));
        byte[] zipBytes = buildZipBytes(dupEntries);
        byte[] patchedZip = replaceAsciiBytes(zipBytes, "META-INF/dup-b.txt", "META-INF/dup-a.txt");
        replaceJarAndRefreshMetadata(dupStage, "signalr", ".jar", patchedZip);
        assertThrows(IllegalStateException.class,
            () -> PublicationStageVerifier.verify(dupStage.runDir(), SAMPLE_VERSION, null));

        // 8. internal/ HTML leaked in -javadoc.jar
        SyntheticStage javadocLeak = createValidSyntheticStage(tempDir.resolve("javadoc-internal"));
        Map<String, byte[]> docEntries = buildValidCoreJavadocEntries();
        docEntries.put("io/github/izuloom/korda/signalr/internal/Secret.html",
            "<html>internal</html>".getBytes(StandardCharsets.UTF_8));
        replaceJarAndRefreshMetadata(javadocLeak, "signalr", "-javadoc.jar", buildZipBytes(docEntries));
        assertThrows(IllegalStateException.class,
            () -> PublicationStageVerifier.verify(javadocLeak.runDir(), SAMPLE_VERSION, null));

        // 9. Missing AutoConfiguration.imports in signalr-spring.jar
        SyntheticStage missingImports = createValidSyntheticStage(tempDir.resolve("missing-autoconf"));
        Map<String, byte[]> springEntries = buildValidSpringJarEntries();
        springEntries.remove("META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports");
        replaceJarAndRefreshMetadata(missingImports, "signalr-spring", ".jar", buildZipBytes(springEntries));
        assertThrows(IllegalStateException.class,
            () -> PublicationStageVerifier.verify(missingImports.runDir(), SAMPLE_VERSION, null));

        // 10. org/springframework/boot/ constant pool leak outside SignalRAutoConfiguration
        SyntheticStage bootLeak = createValidSyntheticStage(tempDir.resolve("boot-cp-leak"));
        Map<String, byte[]> bootLeakEntries = buildValidSpringJarEntries();
        byte[] taintedMvc = ClassFile.of().build(
            ClassDesc.of("io.github.izuloom.korda.signalr.spring.SignalRMvcConfiguration"), cb -> {
                cb.withVersion(71, 0);
                cb.withFlags(AccessFlag.PUBLIC);
                cb.withMethod("leak", MethodTypeDesc.of(
                    ConstantDescs.CD_void,
                    ClassDesc.of("org.springframework.boot.autoconfigure.AutoConfiguration")),
                    ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT, mb -> {});
            });
        bootLeakEntries.put("io/github/izuloom/korda/signalr/spring/SignalRMvcConfiguration.class", taintedMvc);
        replaceJarAndRefreshMetadata(bootLeak, "signalr-spring", ".jar", buildZipBytes(bootLeakEntries));
        assertThrows(IllegalStateException.class,
            () -> PublicationStageVerifier.verify(bootLeak.runDir(), SAMPLE_VERSION, null));

        // 11. jakarta/websocket/ constant pool leak outside JakartaUpgrade
        SyntheticStage wsLeak = createValidSyntheticStage(tempDir.resolve("ws-cp-leak"));
        Map<String, byte[]> wsLeakEntries = buildValidSpringJarEntries();
        byte[] taintedResolver = ClassFile.of().build(
            ClassDesc.of("io.github.izuloom.korda.signalr.spring.SignalRIdentityResolver"), cb -> {
                cb.withVersion(71, 0);
                cb.withFlags(AccessFlag.PUBLIC, AccessFlag.INTERFACE, AccessFlag.ABSTRACT);
                cb.withMethod("leak", MethodTypeDesc.of(
                    ConstantDescs.CD_void,
                    ClassDesc.of("jakarta.websocket.Session")),
                    ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT, mb -> {});
            });
        wsLeakEntries.put("io/github/izuloom/korda/signalr/spring/SignalRIdentityResolver.class", taintedResolver);
        replaceJarAndRefreshMetadata(wsLeak, "signalr-spring", ".jar", buildZipBytes(wsLeakEntries));
        assertThrows(IllegalStateException.class,
            () -> PublicationStageVerifier.verify(wsLeak.runDir(), SAMPLE_VERSION, null));
    }

    /**
     * Moves an otherwise valid public class away from the path used by the Java class loader.
     *
     * @param tempDir private scratch root
     * @throws IOException if writing or checking the archive fails
     */
    @Test
    void rejectsMisplacedPublicClass(@TempDir Path tempDir) throws IOException {
        assertMutatedCoreJarRejected(tempDir, entries -> entries.put(
            "io/github/izuloom/korda/signalr/OldCodecs.class",
            entries.remove("io/github/izuloom/korda/signalr/HubCodecs.class")));
    }

    /**
     * Rejects an adapter class bundled into the otherwise complete framework-free core.
     *
     * @param tempDir private scratch root
     * @throws IOException if writing or checking the archive fails
     */
    @Test
    void rejectsBundledAdapterInCore(@TempDir Path tempDir) throws IOException {
        String adapter = "io/github/izuloom/korda/signalr/spring/SignalRSecurity.class";
        assertMutatedCoreJarRejected(tempDir, entries -> entries.put(adapter, buildValidSpringJarEntries().get(adapter)));
    }

    /**
     * Mutates the synthetic {@code signalr.jar} entries, refreshes checksums and {@code .module},
     * and asserts {@link PublicationStageVerifier#verify} rejects the mutated archive.
     *
     * @param baseDir isolated temporary root for this negative control
     * @param mutator callback modifying the JAR entry map
     * @throws IOException if writing the mutated repository fails
     */
    private static void assertMutatedCoreJarRejected(
            Path baseDir,
            java.util.function.Consumer<Map<String, byte[]>> mutator) throws IOException {
        SyntheticStage stage = createValidSyntheticStage(baseDir);
        Map<String, byte[]> entries = buildValidCoreJarEntries();
        mutator.accept(entries);
        replaceJarAndRefreshMetadata(stage, "signalr", ".jar", buildZipBytes(entries));
        assertThrows(IllegalStateException.class,
            () -> PublicationStageVerifier.verify(stage.runDir(), SAMPLE_VERSION, null),
            "Expected rejection for mutated core JAR in " + baseDir.getFileName());
    }

    /**
     * Replaces one JAR inside a synthetic stage and updates its sidecars and {@code .module} digests so that
     * only the JAR-content audit fails (not the checksum check).
     *
     * @param stage synthetic stage bundle
     * @param artifactId {@code signalr} or {@code signalr-spring}
     * @param suffix {@code .jar}, {@code -sources.jar}, or {@code -javadoc.jar}
     * @param newJarBytes replacement ZIP bytes
     * @throws IOException if writing files fails
     */
    private static void replaceJarAndRefreshMetadata(
            SyntheticStage stage,
            String artifactId,
            String suffix,
            byte[] newJarBytes) throws IOException {
        Path verDir = stage.runDir().resolve("repo/io/github/izuloom/korda").resolve(artifactId).resolve(SAMPLE_VERSION);
        String stem = artifactId + "-" + SAMPLE_VERSION;
        writeWithSidecars(verDir.resolve(stem + suffix), newJarBytes);
        byte[] mainBytes = Files.readAllBytes(verDir.resolve(stem + ".jar"));
        byte[] srcBytes = Files.readAllBytes(verDir.resolve(stem + "-sources.jar"));
        byte[] docBytes = Files.readAllBytes(verDir.resolve(stem + "-javadoc.jar"));
        String moduleJson = buildModuleJson(artifactId, SAMPLE_VERSION, mainBytes, srcBytes, docBytes);
        writeWithSidecars(verDir.resolve(stem + ".module"), moduleJson.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Synthetic valid staged repository and matching synthetic Korda source root for fast unit tests.
     *
     * @param runDir exclusive run directory containing {@code repo/}
     * @param kordaRoot matching synthetic Korda root containing {@code modules/{signalr,signalr-spring}/src/main/java}
     */
    private record SyntheticStage(Path runDir, Path kordaRoot) {}

    /**
     * Builds a complete, self-contained synthetic two-family 71.0 staged repository and matching source tree.
     *
     * @param baseDir isolated temporary root
     * @return verified-shape synthetic stage
     * @throws IOException if writing files fails
     */
    private static SyntheticStage createValidSyntheticStage(Path baseDir) throws IOException {
        Path runDir = Files.createDirectories(baseDir.resolve("run"));
        Path kordaRoot = Files.createDirectories(baseDir.resolve("korda"));

        byte[] coreJar = buildZipBytes(buildValidCoreJarEntries());
        byte[] springJar = buildZipBytes(buildValidSpringJarEntries());

        String coreSrcText = "package io.github.izuloom.korda.signalr;\npublic interface HubValue {}\n";
        String springSrcText = "package io.github.izuloom.korda.signalr.spring;\npublic record SignalRSecurity(java.util.Set<String> a, boolean b, boolean c) {}\n";
        Path coreSrcFile = kordaRoot.resolve("modules/signalr/src/main/java/io/github/izuloom/korda/signalr/HubValue.java");
        Path springSrcFile = kordaRoot.resolve("modules/signalr-spring/src/main/java/io/github/izuloom/korda/signalr/spring/SignalRSecurity.java");
        Files.createDirectories(coreSrcFile.getParent());
        Files.createDirectories(springSrcFile.getParent());
        Files.writeString(coreSrcFile, coreSrcText, StandardCharsets.UTF_8);
        Files.writeString(springSrcFile, springSrcText, StandardCharsets.UTF_8);

        byte[] coreSourcesJar = buildZipBytes(Map.of(
            "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8),
            "io/github/izuloom/korda/signalr/HubValue.java", coreSrcText.getBytes(StandardCharsets.UTF_8)));
        byte[] springSourcesJar = buildZipBytes(Map.of(
            "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8),
            "io/github/izuloom/korda/signalr/spring/SignalRSecurity.java", springSrcText.getBytes(StandardCharsets.UTF_8)));

        byte[] coreJavadocJar = buildZipBytes(buildValidCoreJavadocEntries());
        byte[] springJavadocJar = buildZipBytes(buildValidSpringJavadocEntries());

        writeFamily(runDir, "signalr", coreJar, coreSourcesJar, coreJavadocJar);
        writeFamily(runDir, "signalr-spring", springJar, springSourcesJar, springJavadocJar);
        return new SyntheticStage(runDir, kordaRoot);
    }

    /**
     * Writes one publication family ({@code maven-metadata.xml}, JARs, {@code .pom}, {@code .module}, and
     * all checksum sidecars) into {@code <runDir>/repo/io/github/izuloom/korda/<artifactId>}.
     *
     * @param runDir synthetic run root
     * @param artifactId {@code signalr} or {@code signalr-spring}
     * @param mainJar main JAR bytes
     * @param sourcesJar sources JAR bytes
     * @param javadocJar javadoc JAR bytes
     * @throws IOException if writing fails
     */
    private static void writeFamily(
            Path runDir,
            String artifactId,
            byte[] mainJar,
            byte[] sourcesJar,
            byte[] javadocJar) throws IOException {
        Path familyDir = Files.createDirectories(runDir.resolve("repo/io/github/izuloom/korda").resolve(artifactId));
        Path verDir = Files.createDirectories(familyDir.resolve(SAMPLE_VERSION));
        String stem = artifactId + "-" + SAMPLE_VERSION;

        String metadataXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<metadata><groupId>io.github.izuloom.korda</groupId><artifactId>" + artifactId + "</artifactId>"
            + "<versioning><latest>" + SAMPLE_VERSION + "</latest><release>" + SAMPLE_VERSION + "</release>"
            + "<versions><version>" + SAMPLE_VERSION + "</version></versions></versioning></metadata>\n";
        writeWithSidecars(familyDir.resolve("maven-metadata.xml"), metadataXml.getBytes(StandardCharsets.UTF_8));

        writeWithSidecars(verDir.resolve(stem + ".jar"), mainJar);
        writeWithSidecars(verDir.resolve(stem + "-sources.jar"), sourcesJar);
        writeWithSidecars(verDir.resolve(stem + "-javadoc.jar"), javadocJar);
        writeWithSidecars(verDir.resolve(stem + ".pom"), buildPomXml(artifactId, SAMPLE_VERSION).getBytes(StandardCharsets.UTF_8));
        writeWithSidecars(verDir.resolve(stem + ".module"),
            buildModuleJson(artifactId, SAMPLE_VERSION, mainJar, sourcesJar, javadocJar).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Synthesizes valid 71.0 bytecode entries for all 40 SR-API public classes in {@code signalr.jar}.
     *
     * @return mutable map of ZIP entry names to file bytes
     */
    private static Map<String, byte[]> buildValidCoreJarEntries() {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
        for (String binaryName : CORE_PUBLIC_CLASSES) {
            String internal = binaryName.replace('.', '/');
            byte[] bytes = ClassFile.of().build(ClassDesc.of(binaryName), cb -> {
                cb.withVersion(71, 0);
                cb.withFlags(AccessFlag.PUBLIC);
                if (binaryName.endsWith(".HubValue")) {
                    cb.withFlags(AccessFlag.PUBLIC, AccessFlag.INTERFACE, AccessFlag.ABSTRACT);
                    cb.with(PermittedSubclassesAttribute.ofSymbols(List.of(
                        ClassDesc.of("io.github.izuloom.korda.signalr.HubValue$Null"),
                        ClassDesc.of("io.github.izuloom.korda.signalr.HubValue$Bool"),
                        ClassDesc.of("io.github.izuloom.korda.signalr.HubValue$Text"),
                        ClassDesc.of("io.github.izuloom.korda.signalr.HubValue$Int"),
                        ClassDesc.of("io.github.izuloom.korda.signalr.HubValue$Decimal"),
                        ClassDesc.of("io.github.izuloom.korda.signalr.HubValue$Binary"),
                        ClassDesc.of("io.github.izuloom.korda.signalr.HubValue$Sequence"),
                        ClassDesc.of("io.github.izuloom.korda.signalr.HubValue$ObjectValue"))));
                } else if (binaryName.endsWith(".HubCodec")
                        || binaryName.endsWith(".HubMethod")
                        || binaryName.endsWith(".HubStream")
                        || binaryName.endsWith(".HubEndpoint$Builder")
                        || binaryName.endsWith(".HubClients")) {
                    cb.with(SignatureAttribute.of(ClassSignature.parseFrom("<T:Ljava/lang/Object;>Ljava/lang/Object;")));
                } else if (binaryName.endsWith(".HubValue$Text")
                        || binaryName.endsWith(".HubIdentity")
                        || binaryName.endsWith(".HubAudience")
                        || binaryName.endsWith(".ServerOptions")
                        || binaryName.endsWith(".TransportRequest")) {
                    cb.withSuperclass(ClassDesc.of("java.lang.Record"));
                    cb.with(RecordAttribute.of(RecordComponentInfo.of("value", ConstantDescs.CD_String)));
                }
            });
            entries.put(internal + ".class", bytes);
        }
        return entries;
    }

    /**
     * Synthesizes valid 71.0 bytecode entries and {@code AutoConfiguration.imports} for {@code signalr-spring.jar}.
     *
     * @return mutable map of ZIP entry names to file bytes
     */
    private static Map<String, byte[]> buildValidSpringJarEntries() {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
        entries.put(
            "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports",
            "io.github.izuloom.korda.signalr.spring.SignalRAutoConfiguration\n".getBytes(StandardCharsets.UTF_8));

        entries.put("io/github/izuloom/korda/signalr/spring/SignalRMvcConfiguration.class",
            ClassFile.of().build(ClassDesc.of("io.github.izuloom.korda.signalr.spring.SignalRMvcConfiguration"), cb -> {
                cb.withVersion(71, 0);
                cb.withFlags(AccessFlag.PUBLIC);
            }));
        entries.put("io/github/izuloom/korda/signalr/spring/SignalRIdentityResolver.class",
            ClassFile.of().build(ClassDesc.of("io.github.izuloom.korda.signalr.spring.SignalRIdentityResolver"), cb -> {
                cb.withVersion(71, 0);
                cb.withFlags(AccessFlag.PUBLIC, AccessFlag.INTERFACE, AccessFlag.ABSTRACT);
            }));
        entries.put("io/github/izuloom/korda/signalr/spring/SignalRSecurity.class",
            ClassFile.of().build(ClassDesc.of("io.github.izuloom.korda.signalr.spring.SignalRSecurity"), cb -> {
                cb.withVersion(71, 0);
                cb.withFlags(AccessFlag.PUBLIC, AccessFlag.FINAL);
                cb.withSuperclass(ClassDesc.of("java.lang.Record"));
                cb.with(RecordAttribute.of(
                    RecordComponentInfo.of("allowedOrigins", ClassDesc.of("java.util.Set")),
                    RecordComponentInfo.of("allowCredentials", ConstantDescs.CD_boolean),
                    RecordComponentInfo.of("allowQueryAccessToken", ConstantDescs.CD_boolean)));
            }));
        entries.put("io/github/izuloom/korda/signalr/spring/SignalRAutoConfiguration.class",
            ClassFile.of().build(ClassDesc.of("io.github.izuloom.korda.signalr.spring.SignalRAutoConfiguration"), cb -> {
                cb.withVersion(71, 0);
                cb.withFlags(AccessFlag.PUBLIC);
                cb.with(RuntimeVisibleAnnotationsAttribute.of(
                    Annotation.of(ClassDesc.of("org.springframework.boot.autoconfigure.AutoConfiguration"))));
            }));
        entries.put("io/github/izuloom/korda/signalr/spring/internal/JakartaUpgrade.class",
            ClassFile.of().build(ClassDesc.of("io.github.izuloom.korda.signalr.spring.internal.JakartaUpgrade"), cb -> {
                cb.withVersion(71, 0);
                cb.withFlags(AccessFlag.FINAL);
                cb.withMethod("bridge", MethodTypeDesc.of(ConstantDescs.CD_void, ClassDesc.of("jakarta.websocket.Session")),
                    ClassFile.ACC_STATIC | ClassFile.ACC_NATIVE, mb -> {});
            }));
        return entries;
    }

    /**
     * Synthesizes valid Javadoc archive entries for {@code signalr-javadoc.jar}.
     *
     * @return mutable map of entry names to UTF-8 HTML bytes
     */
    private static Map<String, byte[]> buildValidCoreJavadocEntries() {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("index.html", "<html><body>Korda SignalR</body></html>".getBytes(StandardCharsets.UTF_8));
        entries.put("element-list",
            "io.github.izuloom.korda.signalr\nio.github.izuloom.korda.signalr.spi\n".getBytes(StandardCharsets.UTF_8));
        for (String page : CORE_JAVADOC_PAGES) {
            entries.put(page, ("<html><body>" + page + "</body></html>").getBytes(StandardCharsets.UTF_8));
        }
        return entries;
    }

    /**
     * Synthesizes valid Javadoc archive entries for {@code signalr-spring-javadoc.jar}.
     *
     * @return mutable map of entry names to UTF-8 HTML bytes
     */
    private static Map<String, byte[]> buildValidSpringJavadocEntries() {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("index.html", "<html><body>Korda SignalR Spring</body></html>".getBytes(StandardCharsets.UTF_8));
        entries.put("element-list", "io.github.izuloom.korda.signalr.spring\n".getBytes(StandardCharsets.UTF_8));
        for (String type : List.of(
                "SignalRMvcConfiguration", "SignalRAutoConfiguration", "SignalRSecurity", "SignalRIdentityResolver")) {
            String page = "io/github/izuloom/korda/signalr/spring/" + type + ".html";
            entries.put(page, ("<html><body>" + type + "</body></html>").getBytes(StandardCharsets.UTF_8));
        }
        return entries;
    }

    /**
     * Builds a valid minimal Maven POM matching SR-ARCH / SR-SPRING publication constraints.
     *
     * @param artifactId {@code signalr} or {@code signalr-spring}
     * @param version immutable version string
     * @return UTF-8 POM XML
     */
    private static String buildPomXml(String artifactId, String version) {
        String deps = "signalr-spring".equals(artifactId)
            ? "<dependency><groupId>io.github.izuloom.korda</groupId><artifactId>signalr</artifactId><version>"
                + version + "</version><scope>compile</scope></dependency>"
                + "<dependency><groupId>org.springframework</groupId><artifactId>spring-webmvc</artifactId><version>7.1.0</version><scope>compile</scope></dependency>"
            : "<dependency><groupId>tools.jackson.core</groupId><artifactId>jackson-core</artifactId><version>3.1.8</version><scope>runtime</scope></dependency>"
                + "<dependency><groupId>org.msgpack</groupId><artifactId>msgpack-core</artifactId><version>0.9.12</version><scope>runtime</scope></dependency>";
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">"
            + "<modelVersion>4.0.0</modelVersion>"
            + "<groupId>io.github.izuloom.korda</groupId>"
            + "<artifactId>" + artifactId + "</artifactId>"
            + "<version>" + version + "</version>"
            + "<name>Korda SignalR</name>"
            + "<dependencies>" + deps + "</dependencies>"
            + "</project>\n";
    }

    /**
     * Builds a valid Gradle Module Metadata ({@code .module}) JSON matching the actual staged JAR digests.
     *
     * @param artifactId {@code signalr} or {@code signalr-spring}
     * @param version immutable version string
     * @param mainJar main JAR bytes
     * @param sourcesJar sources JAR bytes
     * @param javadocJar javadoc JAR bytes
     * @return UTF-8 {@code .module} JSON
     */
    private static String buildModuleJson(
            String artifactId,
            String version,
            byte[] mainJar,
            byte[] sourcesJar,
            byte[] javadocJar) {
        String stem = artifactId + "-" + version;
        boolean adapter = "signalr-spring".equals(artifactId);
        String springDeps = "[{\"group\":\"io.github.izuloom.korda\",\"module\":\"signalr\",\"version\":{\"requires\":\""
            + version + "\"}},{\"group\":\"org.springframework\",\"module\":\"spring-webmvc\",\"version\":{\"requires\":\"7.1.0\"}}]";
        String coreRuntimeDeps = "[{\"group\":\"tools.jackson.core\",\"module\":\"jackson-core\",\"version\":{\"requires\":\"3.1.8\"}},"
            + "{\"group\":\"org.msgpack\",\"module\":\"msgpack-core\",\"version\":{\"requires\":\"0.9.12\"}}]";
        String apiDeps = adapter ? springDeps : "[]";
        String runtimeDeps = adapter ? springDeps : coreRuntimeDeps;
        String library = "\"org.gradle.category\":\"library\",\"org.gradle.dependency.bundling\":\"external\","
            + "\"org.gradle.jvm.version\":27,\"org.gradle.libraryelements\":\"jar\",";
        String documentation = "\"org.gradle.category\":\"documentation\",\"org.gradle.dependency.bundling\":\"external\","
            + "\"org.gradle.usage\":\"java-runtime\",";
        return "{"
            + "\"formatVersion\":\"1.1\","
            + "\"component\":{\"group\":\"io.github.izuloom.korda\",\"module\":\"" + artifactId + "\",\"version\":\"" + version + "\"},"
            + "\"variants\":["
            + "{\"name\":\"apiElements\",\"attributes\":{" + library + "\"org.gradle.usage\":\"java-api\"},\"dependencies\":" + apiDeps
            + ",\"files\":[" + fileEntryJson(stem + ".jar", mainJar) + "]},"
            + "{\"name\":\"runtimeElements\",\"attributes\":{" + library + "\"org.gradle.usage\":\"java-runtime\"},\"dependencies\":" + runtimeDeps
            + ",\"files\":[" + fileEntryJson(stem + ".jar", mainJar) + "]},"
            + "{\"name\":\"sourcesElements\",\"attributes\":{" + documentation + "\"org.gradle.docstype\":\"sources\"},\"files\":["
            + fileEntryJson(stem + "-sources.jar", sourcesJar) + "]},"
            + "{\"name\":\"javadocElements\",\"attributes\":{" + documentation + "\"org.gradle.docstype\":\"javadoc\"},\"files\":["
            + fileEntryJson(stem + "-javadoc.jar", javadocJar) + "]}"
            + "]}\n";
    }

    /**
     * Formats one Gradle {@code .module} variant file descriptor with exact size and all four digests.
     *
     * @param fileName staged filename
     * @param bytes exact file bytes
     * @return JSON object snippet
     */
    private static String fileEntryJson(String fileName, byte[] bytes) {
        return "{\"name\":\"" + fileName + "\",\"url\":\"" + fileName + "\",\"size\":" + bytes.length
            + ",\"sha512\":\"" + digestHex(bytes, "SHA-512")
            + "\",\"sha256\":\"" + digestHex(bytes, "SHA-256")
            + "\",\"sha1\":\"" + digestHex(bytes, "SHA-1")
            + "\",\"md5\":\"" + digestHex(bytes, "MD5") + "\"}";
    }

    /**
     * Writes a primary file together with its {@code .md5}, {@code .sha1}, {@code .sha256}, and {@code .sha512} sidecars.
     *
     * @param file target primary file path
     * @param content file bytes
     * @throws IOException if writing fails
     */
    private static void writeWithSidecars(Path file, byte[] content) throws IOException {
        Files.write(file, content);
        Files.writeString(file.resolveSibling(file.getFileName() + ".md5"), digestHex(content, "MD5"), StandardCharsets.UTF_8);
        Files.writeString(file.resolveSibling(file.getFileName() + ".sha1"), digestHex(content, "SHA-1"), StandardCharsets.UTF_8);
        Files.writeString(file.resolveSibling(file.getFileName() + ".sha256"), digestHex(content, "SHA-256"), StandardCharsets.UTF_8);
        Files.writeString(file.resolveSibling(file.getFileName() + ".sha512"), digestHex(content, "SHA-512"), StandardCharsets.UTF_8);
    }

    /**
     * Serializes a map of entry names to bytes into an in-memory ZIP archive.
     *
     * @param entries ordered entry map
     * @return ZIP archive bytes
     * @throws IOException if writing ZIP entries fails
     */
    private static byte[] buildZipBytes(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(entry.getKey()));
                zos.write(entry.getValue());
                zos.closeEntry();
            }
        }
        return out.toByteArray();
    }

    /**
     * Replaces every exact equal-length ASCII occurrence of {@code target} with {@code replacement} inside a byte array
     * (used to synthesize a valid ZIP archive containing a duplicate entry name).
     *
     * @param source input bytes
     * @param target ASCII needle
     * @param replacement equal-length ASCII replacement
     * @return patched byte array
     */
    private static byte[] replaceAsciiBytes(byte[] source, String target, String replacement) {
        byte[] needle = target.getBytes(StandardCharsets.US_ASCII);
        byte[] repl = replacement.getBytes(StandardCharsets.US_ASCII);
        if (needle.length != repl.length) {
            throw new IllegalArgumentException("Replacement must match needle length");
        }
        byte[] copy = source.clone();
        for (int i = 0; i <= copy.length - needle.length; i++) {
            boolean match = true;
            for (int j = 0; j < needle.length; j++) {
                if (copy[i + j] != needle[j]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                System.arraycopy(repl, 0, copy, i, repl.length);
            }
        }
        return copy;
    }

    /**
     * Computes a lowercase hexadecimal digest of {@code bytes} using the requested JCA algorithm.
     *
     * @param bytes input bytes
     * @param algorithm JCA digest name
     * @return lowercase hex digest
     */
    private static String digestHex(byte[] bytes, String algorithm) {
        try {
            return LOWER_HEX.formatHex(MessageDigest.getInstance(algorithm).digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Digest unavailable: " + algorithm, ex);
        }
    }

    /**
     * Executes a Git command inside {@code repoDir} for isolated dirty-worktree unit tests.
     *
     * @param repoDir temporary Git repository root
     * @param args Git arguments
     * @throws Exception if Git exits non-zero
     */
    private static void runGit(Path repoDir, String... args) throws Exception {
        String[] cmd = new String[args.length + 3];
        cmd[0] = "git";
        cmd[1] = "-C";
        cmd[2] = repoDir.toString();
        System.arraycopy(args, 0, cmd, 3, args.length);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), "git command failed: " + output);
    }

    /**
     * Constructs a valid synthetic SR-LAB manifest covering all 13 top-level fields.
     *
     * @param upstreamRoot synthetic absolute upstream path
     * @return synthetic immutable manifest
     */
    private static RunManifest sampleManifest(String upstreamRoot) {
        JvmIdentity current = JvmIdentity.validateCurrent(null);
        List<RunManifest.StagedFile> files = List.of(
            new RunManifest.StagedFile(
                "repo/io/github/izuloom/korda/signalr/" + SAMPLE_VERSION + "/signalr-" + SAMPLE_VERSION + ".jar",
                128L,
                SAMPLE_HASH
            ),
            new RunManifest.StagedFile(
                "repo/io/github/izuloom/korda/signalr-spring/" + SAMPLE_VERSION
                    + "/signalr-spring-" + SAMPLE_VERSION + ".pom",
                256L,
                SAMPLE_HASH
            )
        );
        return new RunManifest(
            1,
            UUID.randomUUID().toString(),
            SAMPLE_SHA,
            RunManifest.EXPECTED_UPSTREAM_SHA,
            upstreamRoot,
            SAMPLE_VERSION,
            "repo",
            files,
            new RunManifest.Tools("9.8.1", current.formatToolsJava(), "11.0.101", "11.0.1", "24.23.0"),
            new RunManifest.Producer("Linux", "amd64"),
            114514L,
            SAMPLE_HASH,
            DigestSets.sha256Hex("locks".getBytes(StandardCharsets.UTF_8))
        );
    }
}
