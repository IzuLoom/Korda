package lab.packagecheck;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/** Checks the executed external consumer methods independently of build exit status and class counts. */
final class ConsumerReports {
    /**
     * The exact JUnit identities expected from one Java consumer.
     *
     * @param className fully qualified test class name
     * @param methods sorted method names in the build tool's XML format
     */
    private record Suite(String className, List<String> methods) {}

    /** Java consumer inventories reviewed independently of the tests discovered by each build. */
    private static final Map<String, Suite> SUITES = Map.of(
        "core-maven", new Suite("consumer.core.maven.CoreMavenConsumerTest", List.of(
            "exercisesCoreApiExamplesOverJsonAndMessagePackSpiBridge",
            "verifiesJdk27ArtifactProvenanceIsolationAndDependencies")),
        "adapter-maven", new Suite("consumer.adapter.maven.AdapterMavenConsumerTest", List.of(
            "runsPlainSpringMvcOnEmbeddedTomcat11OverJsonAndMessagePackWebSockets",
            "verifiesJdk27TransitivePomProvenanceAndNoBoot")),
        "core-gradle", new Suite("consumer.core.gradle.CoreGradleConsumerTest", List.of(
            "enforcesRuntimeNegativeControls()",
            "executesJsonAndMessagePackEchoMirrorCloseAndShutdown()",
            "exercisesCancellationSourceDisposalAndStreamCancellation()",
            "rejectsGenericHandlerMismatchAtCompileTime()",
            "verifiesGaJdk27SealedCoreOriginAndFrameworkAbsence()")),
        "adapter-gradle", new Suite("consumer.adapter.gradle.AdapterGradleConsumerTest", List.of(
            "runsBootAutoConfiguredJsonMessagePackDenialsAndCleanShutdown()",
            "verifiesGaJdk27SealedAdapterAndCoreOriginsAndKotlinAbsence()")));

    /** Keeps the report inventory independent of mutable qualification state. */
    private ConsumerReports() {}

    /**
     * Requires one successful suite and one successful execution of every expected method in this build.
     *
     * @param projectDir isolated project whose previous test output was removed before execution
     * @param consumerName Java consumer directory name under {@code tests/signalr/consumers}
     * @return sorted method names as recorded by Surefire or Gradle, including Gradle's parentheses
     * @throws IOException if the report is missing, malformed or does not prove the complete inventory
     * @throws IllegalArgumentException if the consumer has no registered Java suite
     */
    static List<String> verify(Path projectDir, String consumerName) throws IOException {
        Suite expected = SUITES.get(consumerName);
        if (expected == null) {
            throw new IllegalArgumentException("Unknown Java consumer " + consumerName);
        }
        Path directory = projectDir.resolve(consumerName.endsWith("-maven")
            ? "target/surefire-reports" : "build/test-results/test");
        Path report = directory.resolve("TEST-" + expected.className() + ".xml");
        try (var files = Files.list(directory)) {
            var reports = files.filter(path -> path.getFileName().toString().endsWith(".xml")).toList();
            if (!reports.equals(List.of(report)) || !Files.isRegularFile(report, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Expected only " + report + ", found " + reports);
            }
        }

        Element suite = readSuite(report);
        if (!"testsuite".equals(suite.getTagName()) || !expected.className().equals(suite.getAttribute("name"))
                || suite.getElementsByTagName("testcase").getLength() != expected.methods().size()
                || !Integer.toString(expected.methods().size()).equals(suite.getAttribute("tests"))) {
            throw new IOException("Unexpected suite or test count in " + report);
        }
        for (String count : List.of("skipped", "errors", "failures", "flakes")) {
            if (count.equals("flakes") && !suite.hasAttribute(count)) {
                continue;
            }
            if (!"0".equals(suite.getAttribute(count))) {
                throw new IOException("Expected zero " + count + " in " + report);
            }
        }

        var methods = new ArrayList<String>();
        for (Node node = suite.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (!(node instanceof Element test) || isOutput(test) || test.getTagName().equals("properties")) {
                continue;
            }
            if (!"testcase".equals(test.getTagName()) || !expected.className().equals(test.getAttribute("classname"))) {
                throw new IOException("Unexpected test or class in " + report);
            }
            String name = test.getAttribute("name");
            for (Node child = test.getFirstChild(); child != null; child = child.getNextSibling()) {
                if (child instanceof Element outcome && !isOutput(outcome)) {
                    throw new IOException(name + " has outcome " + outcome.getTagName() + " in " + report);
                }
            }
            methods.add(name);
        }
        methods.sort(null);
        if (!methods.equals(expected.methods())) {
            throw new IOException("Expected " + expected.methods() + " in " + report + ", found " + methods);
        }
        return List.copyOf(methods);
    }

    /**
     * Distinguishes captured process output from test outcomes.
     *
     * @param element suite or test child element
     * @return whether the element contains standard output or standard error
     */
    private static boolean isOutput(Element element) {
        return "system-out".equals(element.getTagName()) || "system-err".equals(element.getTagName());
    }

    /**
     * Parses the local test report with document types and all external resources disabled.
     *
     * @param report path to the single consumer report
     * @return document root for inventory checks
     * @throws IOException if the parser cannot be configured or the input cannot be read as XML
     */
    private static Element readSuite(Path report) throws IOException {
        try (var input = Files.newInputStream(report)) {
            var factory = DocumentBuilderFactory.newDefaultInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            var parser = factory.newDocumentBuilder();
            parser.setErrorHandler(new DefaultHandler());
            return parser.parse(input).getDocumentElement();
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException("Unable to parse consumer report " + report, e);
        }
    }
}
