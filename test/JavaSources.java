import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Assertions;
import play.Play;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Predicate;

/** Java sources as a rule about the shape of a call reads them: parsed, with no types and no class path. */
final class JavaSources {

    private JavaSources() {}

    /** The files of {@code app/} whose text {@code holds} accepts. */
    static List<JavaFileObject> app(Predicate<String> holds) throws IOException {
        var root = Path.of(Play.applicationPath.getAbsolutePath());
        var sources = new ArrayList<JavaFileObject>();
        try (var tree = Files.walk(root.resolve("app"))) {
            for (var file : tree.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                var text = Files.readString(file);
                if (holds.test(text)) sources.add(of(root.relativize(file).toString(), text));
            }
        }
        return sources;
    }

    static JavaFileObject of(String path, String text) {
        return new SimpleJavaFileObject(URI.create("string:///" + path), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return text;
            }
        };
    }

    /**
     * The lines of each method call and {@code new} for which {@code fault} gives a name, by file, method and that name.
     */
    static TreeMap<String, List<Long>> faults(List<JavaFileObject> sources, Function<TreePath, @Nullable String> fault)
            throws IOException {
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var task = (JavacTask) ToolProvider.getSystemJavaCompiler()
                .getTask(null, null, diagnostics, List.of("-proc:none"), null, sources);
        var positions = Trees.instance(task).getSourcePositions();
        var found = new TreeMap<String, List<Long>>();
        for (var unit : task.parse()) {
            var file = unit.getSourceFile().getName().substring(1);
            new TreePathScanner<@Nullable Void, @Nullable Void>() {
                @Override
                public @Nullable Void visitMethodInvocation(MethodInvocationTree call, @Nullable Void unused) {
                    judge();
                    return super.visitMethodInvocation(call, unused);
                }

                @Override
                public @Nullable Void visitNewClass(NewClassTree made, @Nullable Void unused) {
                    judge();
                    return super.visitNewClass(made, unused);
                }

                private void judge() {
                    var at = getCurrentPath();
                    var name = fault.apply(at);
                    if (name == null) return;
                    found.computeIfAbsent(file + " " + method(at) + " " + name, _ -> new ArrayList<>())
                            .add(unit.getLineMap().getLineNumber(positions.getStartPosition(unit, at.getLeaf())));
                }
            }.scan(unit, null);
        }
        Assertions.assertEquals(List.of(), diagnostics.getDiagnostics().stream()
                .filter(d -> d.getKind() == Diagnostic.Kind.ERROR).toList(), "a source that does not parse may hide a fault");
        return found;
    }

    private static String method(TreePath at) {
        for (var path = at; path != null; path = path.getParentPath()) {
            if (path.getLeaf() instanceof MethodTree method) return method.getName().toString();
        }
        return "<initializer>";
    }
}
