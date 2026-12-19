package lab.packagecheck;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Exercises the consumer inventory gate without running a nested Maven or Gradle build. */
final class ConsumerReportsTest {
    /** Surefire's fully qualified adapter suite identity. */
    private static final String SUITE = "consumer.adapter.maven.AdapterMavenConsumerTest";
    /** Maven probe that verifies dependency origins. */
    private static final String ORIGIN = "verifiesJdk27TransitivePomProvenanceAndNoBoot";
    /** Maven probe that executes both WebSocket encodings. */
    private static final String ECHO = "runsPlainSpringMvcOnEmbeddedTomcat11OverJsonAndMessagePackWebSockets";
    /** Complete Surefire fixture in execution order. */
    private static final String REPORT = """
        <testsuite name="%1$s" tests="2" errors="0" failures="0" skipped="0" flakes="0">
          <testcase classname="%1$s" name="%2$s"/>
          <testcase classname="%1$s" name="%3$s"><system-err>Tomcat output</system-err></testcase>
        </testsuite>
        """.formatted(SUITE, ORIGIN, ECHO);

    /** Creates a fresh inventory test with an isolated project supplied by JUnit. */
    ConsumerReportsTest() {}

    /**
     * Requires one report in the expected output tree and a stable ordering regardless of execution order.
     *
     * @param project isolated Maven consumer root
     * @throws IOException if the valid report cannot be written or read
     */
    @Test
    void requiresExactlyOneReport(@TempDir Path project) throws IOException {
        Path dir = Files.createDirectories(project.resolve("target/surefire-reports"));
        assertThrows(IOException.class, () -> ConsumerReports.verify(project, "adapter-maven"));
        Files.writeString(dir.resolve("TEST-" + SUITE + ".xml"), REPORT);
        assertEquals(List.of(ECHO, ORIGIN), ConsumerReports.verify(project, "adapter-maven"));
        Files.writeString(dir.resolve("TEST-extra.xml"), REPORT);
        assertThrows(IOException.class, () -> ConsumerReports.verify(project, "adapter-maven"));
    }

    /**
     * Preserves Gradle's method signatures and accepts suite-level output when all tests succeeded.
     *
     * @param project isolated Gradle consumer root
     * @throws IOException if the valid report cannot be written or read
     */
    @Test
    void checksGradleMethodSignatures(@TempDir Path project) throws IOException {
        String suite = "consumer.adapter.gradle.AdapterGradleConsumerTest";
        String origin = "verifiesGaJdk27SealedAdapterAndCoreOriginsAndKotlinAbsence()";
        String echo = "runsBootAutoConfiguredJsonMessagePackDenialsAndCleanShutdown()";
        Path dir = Files.createDirectories(project.resolve("build/test-results/test"));
        Path report = dir.resolve("TEST-" + suite + ".xml");
        String xml = """
            <testsuite name="%1$s" tests="2" errors="0" failures="0" skipped="0">
              <testcase classname="%1$s" name="%2$s"/>
              <testcase classname="%1$s" name="%3$s"/>
              <system-out><![CDATA[Boot output]]></system-out>
            </testsuite>
            """.formatted(suite, origin, echo);
        Files.writeString(report, xml);
        assertEquals(List.of(echo, origin), ConsumerReports.verify(project, "adapter-gradle"));
        Files.writeString(report, xml.replace("()", ""));
        assertThrows(IOException.class, () -> ConsumerReports.verify(project, "adapter-gradle"));
    }

    /**
     * Rejects false success from altered counts, methods, outcomes, class identities and document types.
     *
     * @param project isolated Maven consumer root
     * @throws IOException if a synthetic report cannot be written
     */
    @Test
    void rejectsInvalidInventoryDespiteSuccessfulProcessExit(@TempDir Path project) throws IOException {
        Path report = Files.createDirectories(project.resolve("target/surefire-reports")).resolve("TEST-" + SUITE + ".xml");
        for (String invalid : List.of(
                REPORT.replace("tests=\"2\"", "tests=\"1\""),
                REPORT.replace("skipped=\"0\"", "skipped=\"1\""),
                REPORT.replace("flakes=\"0\"", "flakes=\"1\""),
                REPORT.replaceFirst("<testcase[^>]+/>", ""),
                REPORT.replace(ORIGIN, ECHO),
                REPORT.replace(ORIGIN, "unrelated"),
                REPORT.replace("classname=\"" + SUITE, "classname=\"Other"),
                REPORT.replace("</testsuite>", "<testcase name=\"extra\"/></testsuite>"),
                REPORT.replace("</testsuite>", "<properties><testcase name=\"extra\"/></properties></testsuite>"),
                REPORT.replace("/>", "><skipped/></testcase>"),
                REPORT.replace("/>", "><failure/></testcase>"),
                REPORT.replace("/>", "><error/></testcase>"),
                REPORT.replace("/>", "><flakyFailure/></testcase>"),
                "<!DOCTYPE testsuite>" + REPORT)) {
            Files.writeString(report, invalid);
            assertThrows(IOException.class, () -> ConsumerReports.verify(project, "adapter-maven"), invalid);
        }
    }
}
