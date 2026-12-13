import com.sun.source.tree.MethodTree;
import com.sun.source.util.DocTrees;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePathScanner;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

/** Checks handwritten declarations, including non-public members that the public doclet omits. */
public final class DocumentedMethods {
    /** Keeps the command-line verifier stateless. */
    private DocumentedMethods() {}

    /**
     * Parses sources without resolving optional, negative-test or platform-specific dependencies.
     *
     * @param args roots containing the handwritten production and test sources
     * @throws IOException if a source cannot be read
     */
    public static void main(String[] args) throws IOException {
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        int[] counts = new int[2];
        try (var files = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            var sources = new java.util.ArrayList<Path>();
            for (String argument : args) {
                try (var paths = Files.walk(Path.of(argument))) {
                    paths.filter(p -> p.toString().endsWith(".java")).forEach(sources::add);
                }
            }
            var task = (JavacTask) compiler.getTask(null, files, diagnostics, List.of("-proc:none"), null,
                    files.getJavaFileObjectsFromPaths(sources));
            var docs = DocTrees.instance(task);
            for (var unit : task.parse()) {
                new TreePathScanner<Void, Void>() {
                    /** Rejects missing descriptions and placeholders even in private or nested declarations. */
                    @Override public Void visitMethod(MethodTree method, Void unused) {
                        counts[0]++;
                        var comment = docs.getDocCommentTree(getCurrentPath());
                        if (comment == null || comment.getFullBody().isEmpty()
                                || comment.toString().contains("@return the observed result described above")
                                || comment.toString().contains("@return the value described above")) {
                            long pos = docs.getSourcePositions().getStartPosition(unit, method);
                            System.err.printf("%s:%d: missing meaningful Javadoc for %s%n",
                                    unit.getSourceFile().getName(), unit.getLineMap().getLineNumber(pos), method.getName());
                            counts[1]++;
                        }
                        return super.visitMethod(method, unused);
                    }
                }.scan(unit, null);
            }
        }
        var errors = diagnostics.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR).toList();
        errors.forEach(System.err::println);
        System.out.printf("Checked %d methods and constructors, %d documentation gaps.%n", counts[0], counts[1]);
        if (counts[0] == 0 || counts[1] > 0 || !errors.isEmpty()) {
            throw new IllegalStateException("Java source documentation verification failed");
        }
    }
}
