import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaMember;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.domain.properties.HasAnnotations;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.test.UnitTest;

import javax.tools.ToolProvider;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.module.ModuleFinder;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * JClaw's code uses no API the JDK or JClaw itself deprecated (JF-1578). javac's deprecation and removal lints are off
 * in both compiles, since they flag a library's deprecations too and a dependency bump would then fail the build, so
 * this reads the bytecode of {@code app/} and {@code test/} and judges only an owner in one of the JDK's own modules or
 * in that bytecode: a library's deprecation never fails it, whatever its package. A call, constructor call, field
 * access or method reference to a deprecated member, a dependency on a deprecated type and an override of a deprecated
 * method each count, except, as javac judges them, inside the outermost class that declares it or inside a deprecated
 * member or class. A deprecated compile-time constant is inlined by javac and leaves no access in the bytecode, so it
 * goes unseen. The vendored {@code app/com/aspose/} is not JClaw code.
 */
class DeprecatedApiConformanceTest extends UnitTest {

    private static final Path CLASSES = Path.of(Play.applicationPath.getAbsolutePath(), "build", "classes", "java");
    private static final Set<String> JDK_PACKAGES = ModuleFinder.ofSystem().findAll().stream()
            .flatMap(module -> module.descriptor().packages().stream()).collect(Collectors.toUnmodifiableSet());
    private static final ImportOption NOT_VENDORED = location -> !location.contains("/com/aspose/");

    private enum Owner {
        JDK("the JDK"), JCLAW("JClaw's code"), LIBRARY("a library");

        private final String label;

        Owner(String label) {
            this.label = label;
        }
    }

    /** A library of the probes' own, so no library bump can break them; its package is one the JDK's names start with. */
    private static final Map<String, String> LIBRARY = Map.of("com/sun/probelib/Library.java", """
            package com.sun.probelib;
            public class Library {
                @Deprecated public static void old() { }
                @Deprecated(forRemoval = true) public static void doomed() { }
            }
            """);

    /** JDK APIs deprecated but not for removal, which a JDK bump is least likely to take away. */
    private static final Map<String, String> PROBES = Map.of(
            "Calls.java", """
                    public class Calls {
                        Object url() throws Exception { return new java.net.URL("http://example.com"); }
                        long id(Thread thread) { return thread.getId(); }
                        Object attribute() { return java.util.jar.Attributes.Name.EXTENSION_INSTALLATION; }
                        java.util.function.ToLongFunction<Thread> reference() { return Thread::getId; }
                        void own() { Old.call(); }
                        void library() { com.sun.probelib.Library.old(); com.sun.probelib.Library.doomed(); }
                        @Deprecated Object stillOld() throws Exception { return new java.net.URL("http://example.com"); }
                    }
                    """,
            "Old.java", """
                    public class Old {
                        @Deprecated static final Object FIELD = new Object();
                        @Deprecated(forRemoval = true) public static void call() { }
                        static Object field() { call(); return FIELD; }
                    }
                    """,
            "Watched.java", "public class Watched extends java.util.Observable { }\n",
            "Spawned.java", "public class Spawned extends Thread { @Override public long getId() { return 0; } }\n",
            "com/aspose/probe/Vendored.java", """
                    package com.aspose.probe;
                    public class Vendored { Object url() throws Exception { return new java.net.URL("http://example.com"); } }
                    """);

    @Test
    void jclawUsesNoApiTheJdkOrJClawDeprecated() {
        var classes = importJClaw(CLASSES.resolve("main"), CLASSES.resolve("test"));
        assertEquals(List.of("utils.AppClock", "DeprecatedApiConformanceTest"),
                Stream.of("utils.AppClock", "DeprecatedApiConformanceTest").filter(classes::contain).toList(),
                "the import must read both " + CLASSES + "/main and /test, which compileJava and compileTestJava write");
        assertEquals(List.of(), deprecatedUses(classes, EnumSet.of(Owner.JDK, Owner.JCLAW)),
                "JClaw's code uses these deprecated JDK or JClaw APIs: move each to the replacement the API's Javadoc"
                        + " names. javac's deprecation lint is off, so this test is what reports them");
    }

    @Test
    void eachKindOfUseOfADeprecatedJdkOrJClawApiIsNamedAndALibrarysIsNot(@TempDir Path dir) throws IOException {
        assertEquals(List.of(
                "Class <Watched> extends class <java.util.Observable> in (Watched.java:0):"
                        + " java.util.Observable is deprecated in the JDK",
                "Constructor <Watched.<init>()> calls constructor <java.util.Observable.<init>()> in (Watched.java:1):"
                        + " java.util.Observable is deprecated in the JDK",
                "Method <Calls.attribute()> gets field <java.util.jar.Attributes$Name.EXTENSION_INSTALLATION> in"
                        + " (Calls.java:4): java.util.jar.Attributes$Name.EXTENSION_INSTALLATION is deprecated in the JDK",
                "Method <Calls.id(java.lang.Thread)> calls method <java.lang.Thread.getId()> in (Calls.java:3):"
                        + " java.lang.Thread.getId() is deprecated in the JDK",
                "Method <Calls.own()> calls method <Old.call()> in (Calls.java:6): Old.call() is deprecated for"
                        + " removal in JClaw's code",
                "Method <Calls.reference()> references method <java.lang.Thread.getId()> in (Calls.java:5):"
                        + " java.lang.Thread.getId() is deprecated in the JDK",
                "Method <Calls.url()> calls constructor <java.net.URL.<init>(java.lang.String)> in (Calls.java:2):"
                        + " java.net.URL.<init>(java.lang.String) is deprecated in the JDK",
                "Method <Spawned.getId()> overrides method <java.lang.Thread.getId()> in (Spawned.java:1):"
                        + " java.lang.Thread.getId() is deprecated in the JDK"),
                deprecatedUses(importProbes(dir), EnumSet.of(Owner.JDK, Owner.JCLAW)),
                "the library calls, the vendored class, Calls.stillOld and Old's uses of its own members are not uses");
    }

    @Test
    void aLibrarysDeprecationIsSeenSoItsPassIsTheOwnersAlone(@TempDir Path dir) throws IOException {
        assertEquals(List.of(
                "Method <Calls.library()> calls method <com.sun.probelib.Library.doomed()> in (Calls.java:7):"
                        + " com.sun.probelib.Library.doomed() is deprecated for removal in a library",
                "Method <Calls.library()> calls method <com.sun.probelib.Library.old()> in (Calls.java:7):"
                        + " com.sun.probelib.Library.old() is deprecated in a library"),
                deprecatedUses(importProbes(dir), EnumSet.of(Owner.LIBRARY)),
                "with libraries judged, the probe's library calls must show as deprecated, or the pass above would"
                        + " prove only that the import cannot see the annotation");
    }

    private static JavaClasses importJClaw(Path... dirs) {
        return new ClassFileImporter().withImportOption(NOT_VENDORED).importPaths(dirs);
    }

    /** Each use of a deprecated member or type whose owner is one of {@code judged}, described as ArchUnit does. */
    private static List<String> deprecatedUses(JavaClasses classes, Set<Owner> judged) {
        return classes.stream().flatMap(user -> Stream.of(
                        user.getAccessesFromSelf().stream().filter(access -> !inDeprecated(access.getOrigin()))
                                .flatMap(access -> access.getTarget().resolveMember().stream()
                                        .flatMap(member -> deprecation(member, member.getOwner(), user, classes, judged)
                                                .map(why -> access.getDescription() + ": " + why).stream())),
                        user.getDirectDependenciesFromSelf().stream()
                                .filter(dependency -> !inDeprecated(dependency.getOriginClass()))
                                .flatMap(dependency -> {
                                    var target = dependency.getTargetClass().getBaseComponentType();
                                    return deprecation(target, target, user, classes, judged)
                                            .map(why -> dependency.getDescription() + ": " + why).stream();
                                }),
                        user.getMethods().stream().filter(method -> !inDeprecated(method) && overrides(method))
                                .flatMap(method -> overridden(method).flatMap(overridden ->
                                        deprecation(overridden, overridden.getOwner(), user, classes, judged)
                                                .map(why -> "Method <" + method.getFullName() + "> overrides method <"
                                                        + overridden.getFullName() + "> in "
                                                        + method.getSourceCodeLocation() + ": " + why)
                                                .stream())))
                        .flatMap(uses -> uses))
                .distinct().sorted().toList();
    }

    /** Why {@code user}'s use of {@code deprecated} counts, or empty: unannotated, an unjudged owner, or one class. */
    private static Optional<String> deprecation(HasAnnotations<?> deprecated, JavaClass owner, JavaClass user,
            JavaClasses classes, Set<Owner> judged) {
        var kind = JDK_PACKAGES.contains(owner.getPackageName()) ? Owner.JDK
                : classes.contain(owner.getName()) ? Owner.JCLAW : Owner.LIBRARY;
        var annotation = deprecated.tryGetAnnotationOfType(Deprecated.class);
        if (annotation.isEmpty() || !judged.contains(kind) || outermost(owner).equals(outermost(user))) {
            return Optional.empty();
        }
        var name = deprecated instanceof JavaMember member ? member.getFullName() : ((JavaClass) deprecated).getName();
        return Optional.of(name + " is deprecated" + (annotation.orElseThrow().forRemoval() ? " for removal" : "") + " in "
                + kind.label);
    }

    private static boolean overrides(JavaMethod method) {
        return !method.getModifiers().contains(JavaModifier.STATIC) && !method.getModifiers().contains(JavaModifier.PRIVATE);
    }

    /** The same-signature methods of {@code method}'s supertypes, the ones it overrides. */
    private static Stream<JavaMethod> overridden(JavaMethod method) {
        var parameters = method.getRawParameterTypes().stream().map(JavaClass::getName).toArray(String[]::new);
        return Stream.concat(method.getOwner().getAllRawSuperclasses().stream(),
                        method.getOwner().getAllRawInterfaces().stream())
                .flatMap(type -> type.tryGetMethod(method.getName(), parameters).stream())
                .filter(DeprecatedApiConformanceTest::overrides);
    }

    private static boolean inDeprecated(JavaCodeUnit codeUnit) {
        return codeUnit.isAnnotatedWith(Deprecated.class) || inDeprecated(codeUnit.getOwner());
    }

    private static boolean inDeprecated(JavaClass javaClass) {
        return enclosing(javaClass).anyMatch(type -> type.isAnnotatedWith(Deprecated.class));
    }

    private static JavaClass outermost(JavaClass javaClass) {
        return enclosing(javaClass).reduce((_, outer) -> outer).orElseThrow();
    }

    /** {@code javaClass}, then each class enclosing it, outward. */
    private static Stream<JavaClass> enclosing(JavaClass javaClass) {
        return Stream.iterate(javaClass, Objects::nonNull, type -> type.getEnclosingClass().orElse(null));
    }

    /**
     * Compiles {@link #LIBRARY} and then {@link #PROBES} against it, and imports the probes as JClaw's code while the
     * library is on the class path ArchUnit resolves a missing class from: the thread's context class loader.
     */
    private static JavaClasses importProbes(Path dir) throws IOException {
        var library = compile(dir.resolve("library"), LIBRARY, List.of());
        var probes = compile(dir.resolve("probes"), PROBES, List.of("-cp", library.toString()));
        var thread = Thread.currentThread();
        var previous = thread.getContextClassLoader();
        try (var loader = new URLClassLoader(new URL[] {library.toUri().toURL()}, previous)) {
            thread.setContextClassLoader(loader);
            return importJClaw(probes);
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    private static Path compile(Path dir, Map<String, String> sources, List<String> options) {
        var files = sources.entrySet().stream().map(source -> {
            try {
                var file = dir.resolve("src").resolve(source.getKey());
                Files.createDirectories(file.getParent());
                return Files.writeString(file, source.getValue()).toString();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }).toList();
        var out = dir.resolve("classes");
        var printed = new ByteArrayOutputStream();
        var args = Stream.of(options.stream(), Stream.of("-d", out.toString()), files.stream()).flatMap(arg -> arg)
                .toArray(String[]::new);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, printed, printed, args),
                "the probes compile:\n" + printed.toString(StandardCharsets.UTF_8));
        return out;
    }
}
