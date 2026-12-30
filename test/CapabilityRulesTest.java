import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.domain.Source;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import com.tngtech.archunit.library.freeze.FreezingArchRule;
import com.tngtech.archunit.library.freeze.TextFileBasedViolationStore;
import com.tngtech.archunit.library.freeze.ViolationStore;
import controllers.AgentAccess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.libs.XML;
import play.libs.XPath;
import play.test.UnitTest;
import utils.SsrfGuard;

import javax.xml.parsers.DocumentBuilderFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * The six authorities {@code app/} actually holds, each pinned to the classes allowed to
 * exercise it: spawn an OS process, resolve a model-controlled filesystem path, open an
 * outbound connection, reach the database, mutate state on behalf of the agent
 * principal, and read raw memory-graph records.
 *
 * <p>Java 25 cannot express a capability in a signature, and JEP 486 removed the SecurityManager
 * so nothing confines one at runtime either — which class holds which authority is invisible to
 * javac. These rules are the substitute: bytecode allowlists that fail the build when a class
 * picks up an authority it was never granted (JCLAW-1152).
 *
 * <p>Shell and filesystem have pre-existing holders, so they run as {@link FreezingArchRule}s
 * and the checked-in store under {@code archunit_store/} <em>is</em> the allowlist: a listed
 * site passes and a new one fails. {@code conf/archunit.properties} pins both store switches
 * off, so a listed site that stops matching fails too, naming the line to delete by hand — the
 * store changes only when a human edits it. Line numbers are not part of the match, so editing a
 * listed file does not red the build.
 *
 * <p>The predicates match accesses rather than calls, so a method reference
 * ({@code ProcessBuilder::start}, {@code Path::of}) counts the same as a call.
 *
 * <p>Each frozen rule is paired with a floor on the live match count. It guards the deliberate
 * regeneration run, when the store switches are on: a predicate that had silently stopped
 * matching — an ArchUnit upgrade, a renamed target — would then prune the store to empty and
 * pass forever.
 *
 * <p>Network and database hold clean, so those stay strict rules. They live here rather than in
 * {@link ArchitectureTest} so the capabilities read as one section.
 */
class CapabilityRulesTest extends UnitTest {

    /** Imported once per run by {@link ArchitectureTest}; both classes assert over the same bytecode. */
    private static final JavaClasses APP_CLASSES = ArchitectureTest.APP_CLASSES;

    // ===== Capability: spawn an OS process =====

    /** Source files holding the spawn capability when the baseline was frozen (JCLAW-1152). */
    private static final int FROZEN_PROCESS_SPAWNER_FILES = 17;

    /** Constructing a {@code ProcessBuilder} counts: a class that assembles the command line holds
     *  the capability even when a collaborator makes the {@code start()} call. */
    private static final DescribedPredicate<JavaAccess<?>> PROCESS_SPAWN = DescribedPredicate.describe(
            "a call or method reference that starts an OS process",
            access -> switch (access.getTargetOwner().getName()) {
                case "java.lang.ProcessBuilder" ->
                        Set.of("<init>", "start", "startPipeline").contains(access.getTarget().getName());
                case "java.lang.Runtime" -> "exec".equals(access.getTarget().getName());
                default -> false;
            });

    /**
     * A spawned process inherits the JVM's user and filesystem access and nothing in the language
     * confines it afterwards, which makes this the widest authority in the codebase. The holders
     * are the sidecar supervisors, the media transcoders, the harness runners and
     * {@code ShellExecTool}; they are enumerated in the store rather than in this file, so the
     * list shrinks by deleting an entry and never by editing a rule.
     */
    @Test
    void onlyFrozenHoldersSpawnOsProcesses() {
        assertFloor(sourceFilesAccessing(PROCESS_SPAWN, _ -> true),
                FROZEN_PROCESS_SPAWNER_FILES, "process-spawning source files");

        ArchRule rule = noClasses()
                .should().accessTargetWhere(PROCESS_SPAWN)
                .because("spawning an OS process is an unconfined authority — JEP 486 removed the "
                        + "SecurityManager, so the child is bounded only by the JVM's own user "
                        + "(JCLAW-1152). Start a sidecar through services.LocalSidecarDaemon, which "
                        + "already holds it; wrap the argv of a process model output can steer with "
                        + "tools.HarnessSandbox; grant a new holder by adding its lines below to "
                        + "archunit_store/shell-process-spawners by hand");
        frozen(rule, "shell-process-spawners").check(APP_CLASSES);
    }

    // ===== Capability: resolve a model-controlled filesystem path =====

    /** Files under {@code tools..} building a path directly when the baseline was frozen (JCLAW-1152). */
    private static final int FROZEN_DIRECT_PATH_FILES = 3;

    private static final DescribedPredicate<JavaAccess<?>> DIRECT_PATH_CONSTRUCTION = DescribedPredicate.describe(
            "a call or method reference that builds a filesystem path directly",
            access -> switch (access.getTargetOwner().getName()) {
                case "java.nio.file.Path" -> "of".equals(access.getTarget().getName());
                case "java.nio.file.Paths" -> "get".equals(access.getTarget().getName());
                case "java.io.File" -> "<init>".equals(access.getTarget().getName());
                default -> false;
            });

    /**
     * {@code tools..} is the one package whose arguments come from the model, so a path built
     * there escapes the agent workspace unless it resolves through {@code tools.FsPaths} or the
     * {@code utils.WorkspacePathGuard} containment underneath it.
     *
     * <p>Bytecode cannot tell a tool argument from a compile-time constant, so the rule bans
     * direct construction across the package and freezes what is already there: two genuinely
     * model-controlled sites in {@code ShellExecTool} (the command token and the {@code workdir}
     * argument) and two that build a fixed path under the application directory. The coarseness is
     * deliberate — a new {@code Path.of} in this package is worth a look either way.
     *
     * <p>Scoped to model-controlled paths on purpose: application-internal file access — config,
     * caches, sidecar working directories — is not this capability and is not covered here.
     */
    @Test
    void toolPathsResolveThroughTheWorkspaceGuard() {
        assertFloor(sourceFilesAccessing(DIRECT_PATH_CONSTRUCTION, CapabilityRulesTest::isToolsClass),
                FROZEN_DIRECT_PATH_FILES, "tools/ direct-path-building source files");

        ArchRule rule = noClasses()
                .that().resideInAPackage("tools..")
                .should().accessTargetWhere(DIRECT_PATH_CONSTRUCTION)
                .because("a path resolved from a tool argument must be contained by "
                        + "WorkspacePathGuard (JCLAW-1152): resolve it through "
                        + "tools.FsPaths.resolveTargetPath, which reaches the guard. A fixed path no "
                        + "tool argument reaches is granted by adding its lines below to "
                        + "archunit_store/filesystem-tool-paths by hand");
        frozen(rule, "filesystem-tool-paths").check(APP_CLASSES);
    }

    // ===== Capability: open an outbound connection =====

    /** Packages and classes allowed to open a raw socket; see {@link #rawSocketsAreConfinedToThePrintingStack}. */
    private static final String PRINTING_PACKAGE = "services.printing..";
    private static final String PORT_PROBE_CLASS = "services.LocalSidecarDaemon";
    private static final String BROWSER_PROXY_CLASS = "tools.BrowserScreenProxy";
    private static final String SECRETS_PROXY_CLASS = "services.secrets.SecretProxy";
    private static final String ATTACH_PROBE_CLASS = "services.OwnAttachListener";

    private static final Set<String> SOCKET_CHANNELS = Set.of("java.nio.channels.SocketChannel",
            "java.nio.channels.ServerSocketChannel", "java.nio.channels.AsynchronousSocketChannel",
            "java.nio.channels.AsynchronousServerSocketChannel");

    /** Matches {@code new java.net.Socket(...)}, {@code new java.net.ServerSocket(...)}, {@code URL.openConnection()}
     *  and the NIO socket channels' {@code open(...)} — constructors, methods and references to either, hence
     *  {@code JavaAccess}. */
    private static final DescribedPredicate<JavaAccess<?>> RAW_SOCKET_ACCESS = DescribedPredicate.describe(
            "a call or reference to new java.net.Socket(...), new java.net.ServerSocket(...), URL.openConnection()"
                    + " or a socket channel's open(...)",
            access -> {
                String owner = access.getTargetOwner().getName();
                String name = access.getTarget().getName();
                boolean socketCtor = ("java.net.Socket".equals(owner) || "java.net.ServerSocket".equals(owner))
                        && "<init>".equals(name);
                return socketCtor || ("java.net.URL".equals(owner) && "openConnection".equals(name))
                        || (SOCKET_CHANNELS.contains(owner) && "open".equals(name));
            });

    /**
     * Outbound OkHttp clients must be provisioned through {@code HttpFactories}
     * (JCLAW-185..188), which owns the shared connection pools and virtual-thread
     * dispatcher. The two documented exceptions build their own tuned clients:
     * {@code SsrfGuard} (per-request DNS allow-list) and {@code TelegramBotApiHttpClients}
     * (the Telegram SDK's stack). Deriving a per-call client via {@code someFactoryClient
     * .newBuilder()} is fine — it reuses the pool — so this rule targets only the
     * from-scratch {@code new OkHttpClient.Builder()} constructor.
     */
    @Test
    void okHttpClientsAreProvisionedThroughHttpFactories() {
        ArchRule rule = noClasses()
                .that().doNotHaveFullyQualifiedName("utils.HttpFactories")
                .and().doNotHaveFullyQualifiedName("utils.SsrfGuard")
                .and().doNotHaveFullyQualifiedName("channels.TelegramBotApiHttpClients")
                .should().callConstructorWhere(ArchitectureTest.constructorCall("okhttp3.OkHttpClient$Builder", true))
                .because("outbound OkHttp clients must come from HttpFactories (JCLAW-185..188); "
                        + "SsrfGuard and the Telegram SDK are the documented exceptions");
        rule.check(APP_CLASSES);
    }

    /**
     * Outbound network access is {@code HttpFactories}' OkHttp clients and nothing else
     * (JCLAW-1151). A raw {@code java.net} socket or a {@code URL.openConnection()} is a
     * second stack that bypasses the shared pools, the timeout policy, the SSRF DNS — and
     * the {@code HttpFactories.runWith} transport override, so anything built on one cannot
     * be tested without a live listener. The self-built OkHttp clients ({@code SsrfGuard},
     * {@code TelegramBotApiHttpClients}) are named in
     * {@link #okHttpClientsAreProvisionedThroughHttpFactories}, not here — they are still
     * OkHttp and still substitutable.
     *
     * <p>{@code services.printing} is the standing exception: LPD and JetDirect 9100 are
     * socket protocols, not HTTP, and discovery probes reachability by connecting.
     * {@code LocalSidecarDaemon} binds a loopback {@code ServerSocket} to learn whether a
     * port is already held — a probe that sends nothing, not traffic.
     * {@code BrowserScreenProxy} is SOCKS5, which is a socket protocol and not HTTP, and it
     * exists to screen what Chromium dials rather than to fetch anything itself (JCLAW-1283).
     * {@code SsrfGuard.PROVIDER_SAFE_SOCKETS} is the same kind of screen for the guarded OkHttp
     * clients: its socket refuses a blocked address before it connects (JCLAW-1448).
     * {@code SecretProxy} listens on loopback for the commands holding a skill secret's placeholder and
     * opens each of their requests to put the value in; it reaches the service itself through OkHttp (JF-324).
     * {@code OwnAttachListener} connects to a JVM's local attach socket and sends nothing, to learn whether a
     * listener holds it before the Main Agent's fence covers it (JF-345).
     */
    @Test
    void rawSocketsAreConfinedToThePrintingStack() {
        ArchRule rule = noClasses()
                .that().resideOutsideOfPackage(PRINTING_PACKAGE)
                .and().doNotHaveFullyQualifiedName(PORT_PROBE_CLASS)
                .and().doNotHaveFullyQualifiedName(BROWSER_PROXY_CLASS)
                .and().doNotHaveFullyQualifiedName(SECRETS_PROXY_CLASS)
                .and().doNotHaveFullyQualifiedName(ATTACH_PROBE_CLASS)
                .and().doNotBelongToAnyOf(SsrfGuard.class)
                .should().accessTargetWhere(RAW_SOCKET_ACCESS)
                .because("outbound network access goes through HttpFactories' OkHttp clients "
                        + "(JCLAW-1151); services.printing speaks LPD/9100, LocalSidecarDaemon "
                        + "binds a loopback port probe, BrowserScreenProxy speaks SOCKS5, SecretProxy "
                        + "listens for commands holding skill secrets, SsrfGuard's provider sockets "
                        + "screen what OkHttp dials, and OwnAttachListener probes a JVM's attach socket");
        rule.check(APP_CLASSES);
        assertTrue(APP_CLASSES.get(ATTACH_PROBE_CLASS).getAccessesFromSelf().stream().anyMatch(RAW_SOCKET_ACCESS),
                ATTACH_PROBE_CLASS + " matches no socket call, so its exemption guards nothing. Add what it now "
                        + "opens to RAW_SOCKET_ACCESS, or drop its exemption");

        assertTrue(APP_CLASSES.stream()
                        .filter(c -> c.getPackageName().startsWith("services.printing"))
                        .flatMap(c -> c.getAccessesFromSelf().stream())
                        .anyMatch(RAW_SOCKET_ACCESS),
                "no socket call found inside " + PRINTING_PACKAGE + " — the exclusion is carrying "
                        + "nothing, so the predicate has stopped matching and the rule passes vacuously. "
                        + "Add what the printing stack now opens to RAW_SOCKET_ACCESS, or drop the "
                        + "exclusion if it opens no socket at all");
        assertTrue(APP_CLASSES.get(BROWSER_PROXY_CLASS).getAccessesFromSelf().stream()
                        .anyMatch(RAW_SOCKET_ACCESS),
                BROWSER_PROXY_CLASS + " matches no socket call, so its exemption guards nothing — if it "
                        + "moved to a socket API the predicate does not name, the rule would keep passing while the exemption stood. "
                        + "Add what it now opens to RAW_SOCKET_ACCESS, or drop its exemption");
        assertTrue(APP_CLASSES.stream()
                        .filter(JavaClass.Predicates.belongToAnyOf(SsrfGuard.class))
                        .flatMap(c -> c.getAccessesFromSelf().stream())
                        .anyMatch(RAW_SOCKET_ACCESS),
                "SsrfGuard matches no socket call, so its exemption guards nothing. Add what its "
                        + "provider-screen socket factory now opens to RAW_SOCKET_ACCESS, or drop the exemption");
    }

    /**
     * {@code permittedOrigin()} is the read side of a test-only {@code ScopedValue}: production never
     * binds one, so it is always empty there — but {@code BrowserScreenProxy.destinationsFor} skips
     * the guard entirely on a match, so a second reader would be a second place that can be talked
     * past. The seam itself is banned from {@code app/} by
     * {@link #noAppClassCallsATestOnlySeam}; this bounds who may ask what it bound.
     */
    @Test
    void onlyTheBrowserProxyReadsThePermittedOrigin() {
        var readers = APP_CLASSES.stream()
                .filter(javaClass -> javaClass.getAccessesFromSelf().stream().anyMatch(PERMITTED_ORIGIN_READ))
                .map(JavaClass::getName).collect(Collectors.toCollection(TreeSet::new));
        assertEquals(Set.of(BROWSER_PROXY_CLASS), readers,
                "the permitted origin is read to allow a destination without screening it, so exactly "
                        + "one caller may read it — and a rename that matches nothing fails here too. Screen "
                        + "a new reader's destinations through SsrfGuard instead of reading permittedOrigin(), "
                        + "or point PERMITTED_ORIGIN_READ at the method's new name");
    }

    private static final DescribedPredicate<JavaAccess<?>> PERMITTED_ORIGIN_READ = DescribedPredicate.describe(
            "a call or method reference to SsrfGuard.permittedOrigin()",
            access -> "utils.SsrfGuard".equals(access.getTargetOwner().getName())
                    && "permittedOrigin".equals(access.getTarget().getName()));

    /**
     * JF-374: {@code SkillSecrets.storeCaptured} is the one write of a secret's value that is not the operator's, and
     * it is public only because the store lives in another package than the secrets proxy that takes the value from a
     * sign-in answer. A route, tool or command that reached it would write a value.
     */
    @Test
    void onlyTheSecretsProxyStoresACapturedValue() {
        var callers = APP_CLASSES.stream()
                .filter(javaClass -> javaClass.getAccessesFromSelf().stream().anyMatch(CAPTURED_VALUE_STORE))
                .map(JavaClass::getName).collect(Collectors.toCollection(TreeSet::new));
        assertFalse(callers.isEmpty(), "no class calls SkillSecrets.storeCaptured, so this rule guards nothing: point "
                + "CAPTURED_VALUE_STORE at the method's new name, or delete the rule with the method");
        assertEquals(List.of(), callers.stream().filter(c -> !c.startsWith("services.secrets.")).toList(),
                "only the secrets proxy may store a value it took from a sign-in answer: store an operator's value "
                        + "through SkillSecrets.put instead");
    }

    private static final DescribedPredicate<JavaAccess<?>> CAPTURED_VALUE_STORE = DescribedPredicate.describe(
            "a call or method reference to SkillSecrets.storeCaptured",
            access -> "services.SkillSecrets".equals(access.getTargetOwner().getName())
                    && "storeCaptured".equals(access.getTarget().getName()));

    /**
     * Outbound HTTP in app/ is OkHttp-only; the JDK {@code java.net.http.HttpClient}
     * stack was removed in the OkHttp migration (JCLAW-185..188) to avoid the LM Studio
     * h2c-upgrade hang and to keep a single virtual-thread-clean client. This guards
     * against the second stack creeping back in.
     */
    @Test
    void noJdkHttpClientInApp() {
        ArchRule rule = noClasses()
                .should().dependOnClassesThat().resideInAnyPackage("java.net.http..")
                .because("outbound HTTP is OkHttp-only in app/ (JCLAW-185..188); the JDK HttpClient was "
                        + "removed, so take a client from utils.HttpFactories instead");
        rule.check(APP_CLASSES);
    }

    private static final ArchRule NO_XML_PARSER_OR_OBJECT_STREAM = noClasses()
            .should().dependOnClassesThat(JavaClass.Predicates
                    .resideInAnyPackage("javax.xml..", "org.w3c.dom.ls..", "org.w3c.dom.bootstrap..", "org.xml.sax.helpers..")
                    .or(JavaClass.Predicates.belongToAnyOf(ObjectInputStream.class, ObjectOutputStream.class,
                            XML.class, XPath.class)))
            .because("a JDK XML parser reads local files and calls addresses its input names unless told not to, a Java "
                    + "object stream runs code its input picks, and no check reports either since Sonar removed its rules "
                    + "(JF-1633): read a document through utils.DocumentText, and store data as JSON");

    @Test
    void noXmlParserXmlSignatureOrJavaSerializationInApp() {
        NO_XML_PARSER_OR_OBJECT_STREAM.check(APP_CLASSES);
    }

    @Test
    void aClassWithItsOwnXmlParserOrObjectStreamFailsThatRule() {
        var details = NO_XML_PARSER_OR_OBJECT_STREAM.evaluate(new ClassFileImporter()
                .importClasses(ParsesXml.class, ReadsObjects.class)).getFailureReport().getDetails();
        assertTrue(details.stream().anyMatch(d -> d.contains("ParsesXml") && d.contains("DocumentBuilderFactory")),
                details.toString());
        assertTrue(details.stream().anyMatch(d -> d.contains("ReadsObjects") && d.contains("ObjectInputStream")),
                details.toString());
    }

    private static final class ParsesXml {
        static Object parser() {
            return DocumentBuilderFactory.newInstance();
        }
    }

    private static final class ReadsObjects {
        static Object read(InputStream in) throws IOException, ClassNotFoundException {
            try (var objects = new ObjectInputStream(in)) {
                return objects.readObject();
            }
        }
    }

    // ===== Capability: reach the database =====

    /** Call targets that mean "this reached the database". */
    private static final Set<String> DB_SINK_OWNERS = Set.of(
            "services.Tx", "services.ConfigService", "play.db.jpa.JPA");

    /**
     * Traversal stops here. EventLogger is called by nearly every component and its flush
     * path does reach a transaction, but it is explicitly shutdown-aware: ShutdownJob calls
     * markShuttingDown() before any component runs, after which record() and flush() go
     * file-only. Following it would flag all 17 components for a path that cannot execute.
     */
    private static final Set<String> SHUTDOWN_AWARE = Set.of("services.EventLogger");

    /**
     * A method that consults {@code EventLogger.isShuttingDown()} has already been made
     * teardown-aware, so neither its own DB calls nor anything it calls run during shutdown.
     * {@code McpConnectionManager.clearAllowlistAndAudit} is the existing example: it skips
     * its DELETE while shutting down because the next boot re-registers the allowlist anyway.
     *
     * <p>This is a heuristic and it cuts both ways — it cannot tell a real guard from an
     * incidental read of the flag, so a method that checks it and then reaches the DB anyway
     * would pass. Recognizing the idiom beats a hard-coded name list, which would go stale.
     */
    private static boolean guardsOnShutdownFlag(JavaMethod method) {
        return method.getCallsFromSelf().stream().anyMatch(call ->
                "services.EventLogger".equals(call.getTargetOwner().getName())
                        && "isShuttingDown".equals(call.getTarget().getName()));
    }

    /**
     * No subsystem stopped by {@link jobs.ShutdownJob} may reach the database, transitively.
     *
     * <p>Teardown that needs a connection has no useful recovery when it cannot get one, and
     * the one observed failure here was exactly that — a config read on the shutdown path
     * that surfaced as an unexplained "JDBC begin transaction failed" (JCLAW-1143).
     *
     * <p>What this cannot see: anything inside a third-party frame. ArchUnit imports only
     * {@code app/}, so db-scheduler reaching H2 through {@code Scheduler.stop()} is invisible
     * here — that is what the runtime tripwire in {@link services.Tx} is for. Virtual calls
     * also resolve to the declared target, so an interface hop can hide an implementation's
     * DB access. Treat a pass as "no direct path in our own code", not as proof.
     */
    @Test
    void shutdownComponentsMustNotReachTheDatabase() {
        var doJob = APP_CLASSES.get("jobs.ShutdownJob").getMethod("doJob");

        // The Component list holds method references, so the roots are discovered rather
        // than hand-listed — a new subsystem is covered the moment it is registered.
        List<JavaMethod> roots = doJob.getMethodReferencesFromSelf().stream()
                .map(ref -> ref.getTarget().resolveMember())
                .flatMap(Optional::stream)
                .filter(JavaMethod.class::isInstance)
                .map(JavaMethod.class::cast)
                .toList();

        assertFalse(roots.isEmpty(),
                "no shutdown component method references resolved — the rule would pass vacuously. "
                        + "ShutdownJob.doJob no longer lists its components as method references: teach "
                        + "this test the new shape before trusting a pass");

        var offenders = new ArrayList<String>();
        for (JavaMethod root : roots) {
            String path = findDbPath(root);
            if (path != null) offenders.add(path);
        }
        assertTrue(offenders.isEmpty(),
                "shutdown components must not reach the database. Move the database work off the stop "
                        + "path, or skip it while EventLogger.isShuttingDown() is true, as "
                        + "McpConnectionManager.clearAllowlistAndAudit does:\n  " + String.join("\n  ", offenders));
    }

    /** BFS from a component's stop method; returns a readable call path to a DB sink, or null. */
    private static String findDbPath(JavaMethod root) {
        var seen = new HashSet<String>();
        var parent = new HashMap<String, String>();
        var queue = new ArrayDeque<JavaMethod>();
        queue.addLast(root);
        seen.add(root.getFullName());

        while (!queue.isEmpty()) {
            JavaMethod current = queue.pollFirst();
            if (guardsOnShutdownFlag(current)) continue;
            for (var call : current.getCallsFromSelf()) {
                String owner = call.getTargetOwner().getName();
                if (DB_SINK_OWNERS.contains(owner)) {
                    return renderPath(parent, current.getFullName(), root)
                            + " -> " + owner + "." + call.getTarget().getName();
                }
                if (SHUTDOWN_AWARE.contains(owner)) continue;
                var member = call.getTarget().resolveMember();
                if (member.isEmpty() || !(member.get() instanceof JavaMethod next)) continue;
                if (seen.add(next.getFullName())) {
                    parent.put(next.getFullName(), current.getFullName());
                    queue.addLast(next);
                }
            }
        }
        return null;
    }

    private static String renderPath(Map<String, String> parent, String from, JavaMethod root) {
        var chain = new ArrayList<String>();
        for (String at = from; at != null; at = parent.get(at)) {
            chain.addFirst(at);
            if (at.equals(root.getFullName())) break;
        }
        return String.join(" -> ", chain);
    }

    // ===== Capability: mutate state as the agent principal =====

    private static final int ADJUDICATED_API_ROUTES = 250;
    /**
     * The two ways an {@code OWN_ONLY} action can honor its level. A row route refuses one it
     * does not own; a list route has no row to refuse, so it pins the query to the caller
     * instead — a list that 403s on someone else's rows would have had to read them first.
     * {@code scopedAgentId} is that pin, shared by every list route, and pins through
     * {@code callingAgent}.
     */
    private static final Set<String> OWNERSHIP_CHECKS =
            Set.of("mayReachAgentScopedRow", "callingAgent", "scopedAgentId");

    private static final Set<String> MUTATING_VERBS = Set.of("POST", "PUT", "PATCH", "DELETE");
    private static final String PRINCIPAL_CLASS = "controllers.RequestPrincipal";

    /**
     * Every routed {@code /api} action says out loud what the agent principal may do with it.
     *
     * <p>The boundary used to be four mechanisms — {@code JClawApiTool.PATH_BLOCKLIST},
     * {@code @ChatHidden}, {@code @AgentCallable} and the {@code requireOperator} helpers — of
     * which only the last refused anyone; the first two merely hid a route from one tool, so an
     * agent holding the internal token walked past them. Worse, the gate was default-allow, so a
     * new endpoint was reachable the moment it was written and the omission looked exactly like a
     * decision (JCLAW-1253/1266). {@link AgentAccess} collapses all four into one declaration that
     * both the tool and {@code AgentAccessGate} read, and its absence means
     * {@code OPERATOR_ONLY} — silence now closes a route instead of opening it (JCLAW-1270).
     *
     * <p>Reads are in scope now, which they were not before. The old rule skipped them on the
     * grounds that a leaky GET is a masking problem; that left 91 reads answering to no rule at
     * all, including the conversation history of every other agent.
     *
     * <p>Not frozen: every route is adjudicated, so the rule lands green and a new route with
     * no level fails immediately. The floor is on the route count rather than on matched files,
     * because a routes file that stopped parsing would otherwise adjudicate nothing and pass.
     */
    @Test
    void everyRoutedApiActionDeclaresAnAgentAccessLevel() {
        var routes = apiRouteActions();
        assertFloor(routes.keySet(), ADJUDICATED_API_ROUTES, "/api conf/routes entries");

        var unresolved = new TreeSet<String>();
        for (var route : routes.entrySet()) {
            var owner = route.getValue().controller();
            if (!APP_CLASSES.contain(owner)
                    || APP_CLASSES.get(owner).getMethods().stream()
                            .noneMatch(m -> m.getName().equals(route.getValue().action()))) {
                unresolved.add(route.getKey());
            }
        }
        assertTrue(unresolved.isEmpty(),
                "these routes resolve to no imported controller action, so the rule below cannot "
                        + "see them and would pass over a genuinely undeclared endpoint. Point each at an "
                        + "existing controllers action in conf/routes, or delete it: " + unresolved);

        classes()
                .that().resideInAPackage("controllers")
                .should(declareAnAgentAccessLevel(routes))
                .because("an undeclared route is refused rather than reachable, but a route nobody "
                        + "adjudicated is a decision nobody made — the annotation is what turns the "
                        + "default from a backstop into a statement (JCLAW-1270)")
                .check(APP_CLASSES);
    }

    /**
     * The rule above passes because every route is adjudicated, which is exactly the state in
     * which a broken condition also passes. This drives it against a stanceless action to show
     * it still fails, and against one of each stance to show it is not simply failing everything.
     *
     * <p>The negative case borrows {@code ApiController.status}, a GET read: no mutating route
     * is left without a stance to point at, and inventing one in {@code conf/routes} would mean
     * shipping an ungated endpoint to test the gate.
     */
    @Test
    void theStanceRuleFailsAnActionThatDeclaresNothing() {
        // Built outside the lambda so the only thing that can throw inside it is the
        // check: a constructor failure would otherwise satisfy assertThrows and pass
        // this negative case without the rule having run at all.
        var undeclared = new RouteAction("controllers.AgentAccessGate", "levelFor");
        var error = assertThrows(AssertionError.class, () -> checkLevelOf(undeclared));
        assertTrue(error.getMessage().contains("declares no @AgentAccess"), error.getMessage());

        checkLevelOf(new RouteAction("controllers.ApiTasksController", "create"));       // OPEN + reason
        checkLevelOf(new RouteAction("controllers.ApiAgentsController", "update"));      // OPEN + reason
        checkLevelOf("GET /api/probe",
                new RouteAction("controllers.ApiTailscaleController", "status"));        // OPERATOR_ONLY
    }

    /**
     * An {@code OPEN} or {@code OWN_ONLY} mutating route with an empty reason records a decision
     * without its grounds, which is worse than no annotation — it reads as adjudicated. Driven
     * against a synthetic level rather than a real route, so the day someone ships one this fails
     * instead of the rule having no case to prove itself on.
     */
    @Test
    void anOpenMutatingRouteMustSayWhatBoundsIt() {
        var error = assertThrows(AssertionError.class,
                () -> checkReason("POST /api/probe", AgentAccess.Level.OPEN, ""));
        assertTrue(error.getMessage().contains("names nothing that bounds it"), error.getMessage());

        checkReason("POST /api/probe", AgentAccess.Level.OPEN, "DangerousActionGate bounds it");
        checkReason("GET /api/probe", AgentAccess.Level.OPEN, "");   // reads need no reason
        checkReason("POST /api/probe", AgentAccess.Level.OPERATOR_ONLY, "");
    }

    private static void checkReason(String route, AgentAccess.Level level, String reason) {
        var violations = new TreeSet<String>();
        auditLevel(route, "Probe.action", level, reason, false, violations);
        assertTrue(violations.isEmpty(), String.join("; ", violations));
    }

    private static void checkLevelOf(RouteAction action) {
        checkLevelOf("POST /api/probe", action);
    }

    private static void checkLevelOf(String route, RouteAction action) {
        classes()
                .that().resideInAPackage("controllers")
                .should(declareAnAgentAccessLevel(Map.of(route, action)))
                .check(APP_CLASSES);
    }

    /** A {@code conf/routes} action target, split the way Play resolves it. */
    private record RouteAction(String controller, String action) {}

    /**
     * Every {@code /api} route as declared in {@code conf/routes}, keyed {@code "METHOD path"}.
     * ArchUnit imports bytecode and cannot see the routes file, so the binding is read from
     * disk — the same approach {@code WebhookControllerTest.webhookRoutes} takes.
     */
    private static Map<String, RouteAction> apiRouteActions() {
        try {
            var found = new TreeMap<String, RouteAction>();
            for (var line : Files.readAllLines(Play.getFile("conf/routes").toPath())) {
                var trimmed = line.strip();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
                var cols = trimmed.split("\\s+");
                // A three-column entry whose target has no ':' is a controller action; the
                // rest are staticDir/staticFile/module bindings with no method behind them.
                if (cols.length < 3 || !cols[1].startsWith("/api") || cols[2].contains(":")) continue;
                int split = cols[2].lastIndexOf('.');
                if (split < 0) continue;
                found.put(cols[0] + " " + cols[1],
                        new RouteAction("controllers." + cols[2].substring(0, split), cols[2].substring(split + 1)));
            }
            return found;
        } catch (IOException e) {
            throw new AssertionError("cannot read conf/routes", e);
        }
    }

    private static ArchCondition<JavaClass> declareAnAgentAccessLevel(Map<String, RouteAction> routes) {
        return new ArchCondition<>("declare an @AgentAccess level on every routed /api action") {
            @Override
            public void check(JavaClass javaClass, ConditionEvents events) {
                for (var route : routes.entrySet()) {
                    if (!javaClass.getName().equals(route.getValue().controller())) continue;
                    for (JavaMethod method : javaClass.getMethods()) {
                        if (!method.getName().equals(route.getValue().action())) continue;
                        var where = javaClass.getSimpleName() + "." + method.getName();
                        if (!method.isAnnotatedWith(AgentAccess.class)) {
                            events.add(SimpleConditionEvent.violated(method, route.getKey() + " -> "
                                    + where + " declares no @AgentAccess level. An undeclared route "
                                    + "is refused, so this is not a hole — but it is an unmade "
                                    + "decision. State OPEN, OWN_ONLY or OPERATOR_ONLY"));
                            continue;
                        }
                        var declared = method.getAnnotationOfType(AgentAccess.class);
                        var violations = new TreeSet<String>();
                        auditLevel(route.getKey(), where, declared.value(), declared.reason(),
                                reachesOwnershipCheck(method), violations);
                        violations.forEach(v -> events.add(SimpleConditionEvent.violated(method, v)));
                    }
                }
            }
        };
    }

    /**
     * The two obligations a level carries beyond existing, collected rather than thrown so the
     * rule reports every offending route in one run.
     *
     * <p>Split out from the ArchUnit condition so the negative cases can drive it on a synthetic
     * route: a rule whose failure path is only reachable by shipping the defect it forbids is a
     * rule nobody has seen fail.
     */
    private static void auditLevel(String route, String where, AgentAccess.Level level,
                                   String reason, boolean reachesOwnershipCheck,
                                   Set<String> violations) {
        boolean mutating = MUTATING_VERBS.contains(route.split(" ", 2)[0]);
        if (mutating && level != AgentAccess.Level.OPERATOR_ONLY && reason.isBlank()) {
            violations.add(route + " -> " + where + " is " + level + " but names nothing that "
                    + "bounds it. A mutating route left open without its grounds reads as "
                    + "adjudicated when it was only unannotated. Name the seam that bounds it in "
                    + "@AgentAccess(reason = ...), or make it OPERATOR_ONLY");
        }
        if (level == AgentAccess.Level.OWN_ONLY && !reachesOwnershipCheck) {
            violations.add(route + " -> " + where + " is OWN_ONLY but reaches none of "
                    + "RequestPrincipal." + OWNERSHIP_CHECKS + ". Only the action knows which row "
                    + "it is about, so the level declares the intent and the action enforces it: "
                    + "refuse a row it does not own with mayReachAgentScopedRow, or pin a list query "
                    + "to callingAgent");
        }
    }

    /** BFS through helpers declared on the same controller — the check is usually one hop away,
     *  occasionally two. Matched by what it reaches rather than by the helper's name, so renaming
     *  one is safe and a helper called {@code requireOwner} that checks nothing does not pass. */
    private static boolean reachesOwnershipCheck(JavaMethod method) {
        var seen = new HashSet<String>();
        var queue = new ArrayDeque<JavaMethod>();
        queue.addLast(method);
        seen.add(method.getFullName());

        while (!queue.isEmpty()) {
            for (var call : queue.pollFirst().getCallsFromSelf()) {
                if (PRINCIPAL_CLASS.equals(call.getTargetOwner().getName())
                        && OWNERSHIP_CHECKS.contains(call.getTarget().getName())) {
                    return true;
                }
                if (!call.getTargetOwner().equals(method.getOwner())) continue;
                var member = call.getTarget().resolveMember();
                if (member.isPresent() && member.get() instanceof JavaMethod next && seen.add(next.getFullName())) {
                    queue.addLast(next);
                }
            }
        }
        return false;
    }

    // ===== Test-only seams =====

    /** Each seam's owner and methods; a production caller would bind one for everything that follows. */
    private static final Map<String, Set<String>> TEST_SEAMS = Map.ofEntries(
            Map.entry("utils.SsrfGuard",
                    Set.of("permitOriginForTest", "callWithHostsForTest", "callWithUnknownHostsForTest",
                            "callWithUnansweredHostsForTest")),
            Map.entry("tools.jev.JevPage", Set.of("callWithCallLimitForTest")),
            Map.entry("mcp.McpElicitations", Set.of("callWithWaitForTest")),
            Map.entry("services.RestartService",
                    Set.of("callWithTurnWaitForTest", "callWithStopProbeForTest", "callWithHelperExitForTest")),
            Map.entry("channels.BotConnector", Set.of("holdRetriesForTest")),
            Map.entry("channels.TelegramChannel", Set.of("callWithBackgroundCopyWaitForTest")),
            Map.entry("channels.WhatsAppCobaltSession", Set.of("callWithConnectionForTest", "builderForTest")),
            Map.entry("channels.SlackChannel",
                    Set.of("installForTest", "installFileDownloadsForTest", "installFileUploadsForTest", "clearForTest",
                            "drainRefusalsForTest")),
            Map.entry("channels.WhatsAppChannel", Set.of("installForTest", "clearForTest")),
            Map.entry("utils.HttpFactories", Set.of("runWith", "callWith")),
            Map.entry("utils.AppClock", Set.of("runWith", "callWith")),
            Map.entry("tools.PlaywrightBrowserTool", Set.of("callWithFailingScreenForTest")),
            Map.entry("tools.ShellExecTool", Set.of("callWithSentinelGraceForTest")),
            Map.entry("tools.SubagentSpawnTool", Set.of("callWithModelChoiceForTest", "failChildSetupStepForTest",
                    "doomChildSetupForTest", "failChildDiscardForTest", "callWithFailingWakeForTest",
                    "runWithParentWakeHookForTest", "setStopGraceForTest")),
            Map.entry("tools.JclawEditApprovals",
                    Set.of("callWithWaitForTest", "callWithPlayModeForTest", "callWithApplicationFolderForTest")),
            Map.entry("services.EventLogger", Set.of("captureForTest", "captureMatchingForTest")),
            Map.entry("services.SubscriptionValue", Set.of("forgetForTest")),
            Map.entry("services.ConversationQueue",
                    Set.of("callWithBeforeLockHookForTest", "callWithReadHookForTest", "callWithSweepHookForTest")),
            Map.entry("services.ConversationTurnStream",
                    Set.of("observeTerminalFramesForTest", "observeFramesForTest", "observeCuesForTest",
                            "shutdownForTest")),
            Map.entry("services.OperatorAlerts",
                    Set.of("captureMcpAlertsForTest", "capturePersonaAlertsForTest", "captureTaskAlertsForTest",
                            "captureSentForTest")),
            Map.entry("services.secrets.SecretGrants",
                    Set.of("callWithUpstreamForTest", "callWithChosenHookForTest", "callWithCaptureFaultsForTest",
                            "callWithJarFaultsForTest", "openForTest")),
            Map.entry("agents.SkillLoader", Set.of("callWithScanHookForTest")),
            Map.entry("agents.ToolImages",
                    Set.of("callWithLockWaitForTest", "failGoneChecksForTest", "failNameChecksForTest")),
            Map.entry("agents.BackgroundCompletion", Set.of("callWithTakeHookForTest")),
            Map.entry("agents.ConversationSink", Set.of("callWithReplyCommitHookForTest")),
            Map.entry("agents.TurnBroadcast", Set.of("observeStopMarkerCommitsForTest")),
            Map.entry("agents.TurnCancellation", Set.of("callWithThreadsRefusedForTest")),
            Map.entry("agents.AgentRunner", Set.of("observeRequestSavesForTest", "observeRequestCommitsForTest",
                    "observeUnsavedRequestsForTest")),
            Map.entry("agents.QueueDrainOrchestrator", Set.of("observeConversationReadsForTest")),
            Map.entry("controllers.ApiChatController", Set.of("heartbeatChatStreamsEveryForTest")),
            Map.entry("mcp.McpConnectionManager", Set.of("failTurnOffWritesForTest")),
            Map.entry("services.WorkspaceFiles", Set.of("failPersonaWritesForTest", "callWithPathHooksForTest")),
            Map.entry("services.TaskExecutor", Set.of("callWithRunCheckHooksForTest")),
            Map.entry("services.TaskWriteService", Set.of("failFireChecksForTest")),
            Map.entry("services.SessionCompactor", Set.of("callWithPlanHookForTest")),
            Map.entry("memory.graph.GraphLifecycle", Set.of("callWithRetirementReadHookForTest")),
            Map.entry("services.KeptSkillFiles", Set.of("callWithOpenHookForTest")),
            Map.entry("services.AtomicDirSwap", Set.of("callWithMoveHookForTest")),
            Map.entry("services.voice.SpeechEngines", Set.of("callWithStubsForTest")),
            Map.entry("services.voice.WaitingBeat", Set.of("callWithIntervalForTest")),
            Map.entry("services.voice.VoiceTurnSpeaker", Set.of("callWithBackstopForTest")),
            Map.entry("services.BackgroundProcesses", Set.of("callWithLsofForTest")),
            Map.entry("llm.LlmResilience", Set.of("setSweepPeriodForTest")),
            Map.entry("llm.LlmProvider$Fallback", Set.of("observeRequestBuildsForTest")),
            Map.entry("services.CompressionMetrics", Set.of("callWithRebuildProbeForTest")),
            Map.entry("services.search.SearchIndexRebuild", Set.of("callWithBackfillPagesForTest")),
            Map.entry("services.transcription.FfmpegProcess", Set.of("callWithStandInsForTest")),
            Map.entry("services.LocalSidecarDaemon", Set.of("callWithLaunchCommandForTest")),
            Map.entry("services.secrets.SecretProxy", Set.of("portForTest", "caForTest")),
            Map.entry("tools.HarnessSandbox", Set.of("callWithMainFenceProbeForTest", "callWithDisplayEnvironmentForTest",
                    "callWithSandboxProgramForTest")),
            Map.entry("services.UvProbe", Set.of("callWithStandInForTest")),
            Map.entry("services.SidecarCapabilityProbe", Set.of("callWithCommandForTest")),
            Map.entry("services.printing.PrinterDiscovery", Set.of("setFoundForTest")),
            Map.entry("services.AcpCapabilityCatalog", Set.of("setLaunchCommandForTest", "clearLaunchCommandsForTest")),
            Map.entry("tools.MainFenceSignalFilter", Set.of("callWithSourceForTest")),
            Map.entry("tools.MainFenceLandlock",
                    Set.of("callWithHelperForTest", "callWithProbeForTest", "forgetKernelForTest")));

    private static final DescribedPredicate<JavaAccess<?>> TEST_SEAM_ACCESS = seamAccess(TEST_SEAMS);

    /** The rule's predicate over any seam map, so a control can aim the same logic at a target that exists. */
    private static DescribedPredicate<JavaAccess<?>> seamAccess(Map<String, Set<String>> seams) {
        return DescribedPredicate.describe("a call or method reference to a test-only seam",
                access -> seams.getOrDefault(access.getTargetOwner().getName(), Set.of())
                        .contains(access.getTarget().getName()));
    }

    /**
     * Most seams here bind a {@code ScopedValue} for the dynamic extent of a call: an IP-literal
     * origin the SSRF guard would otherwise refuse ({@code SsrfGuard}), the frozen-page bound
     * ({@code JevPage}, both JCLAW-1277), a canned transport ({@code HttpFactories}) or a fixed clock
     * ({@code AppClock}, JCLAW-1282). A test cannot leak one past the call it wraps, but a
     * production caller would hand its binding to everything that runs inside it — every URL screened,
     * every request sent, every time read.
     *
     * <p>A {@code *ForTest} setter that flips process-global state is here only when no test hook in
     * {@code app/} calls it, as {@code ToolImages.failGoneChecksForTest}. One that a hook does call is left
     * out ({@code TelegramChannel.installForTest} reaches {@code TelegramClientCache.installForTest}), since
     * the ban would fail on that caller. Guarding those needs a frozen store, not this list.
     */
    @Test
    void noAppClassCallsATestOnlySeam() {
        // Collected rather than thrown one at a time: two renamed seams should be one run, not two.
        var missing = new TreeSet<String>();
        TEST_SEAMS.forEach((owner, methods) -> methods.stream()
                .filter(method -> !APP_CLASSES.contain(owner) || APP_CLASSES.get(owner).getMethods().stream()
                        .noneMatch(m -> m.getName().equals(method)))
                .forEach(method -> missing.add(owner + "." + method)));
        assertTrue(missing.isEmpty(),
                missing + " is gone, so this rule would pass while guarding nothing. Rename its entry "
                        + "in TEST_SEAMS to the seam's new name, or delete the entry if the seam was removed");

        ArchRule rule = noClasses()
                .should().accessTargetWhere(TEST_SEAM_ACCESS)
                .because("a test-only seam binds a ScopedValue for everything that runs inside it; "
                        + "production never binds one (JCLAW-1277, JCLAW-1282). Remove the call from "
                        + "app/ and let the test bind the seam around the production path");
        rule.check(APP_CLASSES);
    }

    /**
     * The rule above passes when nothing matches, so a predicate that stopped matching would guard
     * nothing and report it in the same green line. Its siblings have a floor for that; this is one
     * (JCLAW-1288).
     *
     * <p>The control aims the rule's own predicate factory at a call {@code app/} certainly makes —
     * {@code AppClock.now()} — and requires a match. That is what a seam access is, minus the ban:
     * if ArchUnit stopped feeding {@code getTargetOwner().getName()} and {@code getTarget().getName()}
     * the way this predicate reads them, the seam rule would match nothing and this fails instead.
     *
     * <p>Deliberately not over the compiled test tree, which is where the real callers are: measured
     * 2026-09-23, {@code playAutotest}, the runner then, did not refresh {@code build/classes/java/test} and pre-push
     * runs {@code compileJava} alone, so that tree is stale, empty or absent exactly when it would
     * have to carry a seam this commit adds.
     */
    @Test
    void theTestSeamPredicateStillMatches() {
        var control = seamAccess(Map.of("utils.AppClock", Set.of("now")));
        var matched = APP_CLASSES.stream()
                .flatMap(javaClass -> javaClass.getAccessesFromSelf().stream())
                .filter(control)
                .findFirst();
        assertTrue(matched.isPresent(),
                "the rule's predicate no longer matches even AppClock.now(), so the seam rule guards nothing. "
                        + "Fix seamAccess for how ArchUnit now names an access's owner and target");
    }

    private static boolean isListed(String owner, String method) {
        return TEST_SEAMS.getOrDefault(owner, Set.of()).contains(method);
    }

    /**
     * A {@code ScopedValue} a test binds is a seam whether or not anyone remembered the list, so the
     * list is checked rather than trusted: a {@code public static *ForTest} method in {@code app/}
     * that binds one must be named in {@link #TEST_SEAMS}, or the rule above silently stops covering
     * it (JCLAW-1288). Production bindings — {@code RoutedTurn}, {@code SubagentRegistry} — are not
     * named {@code *ForTest} and are not seams.
     */
    @Test
    void everyScopedValueSeamInAppIsOnTheList() {
        var unlisted = new TreeSet<String>();
        for (var javaClass : APP_CLASSES) {
            for (var method : javaClass.getMethods()) {
                if (!method.getName().endsWith("ForTest") || !method.getModifiers().contains(JavaModifier.STATIC)
                        || !method.getModifiers().contains(JavaModifier.PUBLIC)) {
                    continue;
                }
                boolean binds = method.getMethodCallsFromSelf().stream()
                        .anyMatch(call -> call.getTargetOwner().getName().equals("java.lang.ScopedValue")
                                || call.getTargetOwner().getName().startsWith("java.lang.ScopedValue$"));
                if (binds && !isListed(javaClass.getName(), method.getName())) {
                    unlisted.add(javaClass.getName() + "." + method.getName());
                }
            }
        }
        assertTrue(unlisted.isEmpty(), unlisted + " binds a ScopedValue for a test but is not in TEST_SEAMS: "
                + "add it there");
    }

    // ===== Graph store reads =====

    private static final String GRAPH_STORE = "memory.graph.GraphStore";
    private static final Set<String> GRAPH_STORE_METHODS = Set.of("read", "update", "index");
    private static final DescribedPredicate<JavaAccess<?>> GRAPH_STORE_READ = DescribedPredicate.describe(
            "a call or method reference to GraphStore's records",
            access -> access.getTargetOwner().getName().equals(GRAPH_STORE)
                    && GRAPH_STORE_METHODS.contains(access.getTarget().getName()));

    /** A raw record set reads former, denied, retracted and guest claims as current facts; GraphView combines them. */
    @Test
    void onlyTheGraphPackagesReadGraphStoreRecords() {
        var missing = new TreeSet<String>();
        GRAPH_STORE_METHODS.stream()
                .filter(method -> !APP_CLASSES.contain(GRAPH_STORE) || APP_CLASSES.get(GRAPH_STORE).getMethods()
                        .stream().noneMatch(m -> m.getName().equals(method)))
                .forEach(method -> missing.add(GRAPH_STORE + "." + method));
        assertTrue(missing.isEmpty(), missing + " is gone, so this rule would pass while guarding nothing. "
                + "Point GRAPH_STORE_METHODS at the methods that now hand out the raw records");
        // The allowed callers prove the predicate still matches something.
        assertFloor(sourceFilesAccessing(GRAPH_STORE_READ, _ -> true), 1, "GraphStore read/update/index callers");

        ArchRule rule = noClasses()
                .that().resideOutsideOfPackages("memory.graph..", "services.grapheval..")
                .should().accessTargetWhere(GRAPH_STORE_READ)
                .because("a Relation's claims are combined by memory.graph.GraphView; reading the raw records "
                        + "takes a former, denied, retracted or guest claim for a current fact (JCLAW-1364). "
                        + "Read the graph through GraphView instead");
        rule.check(APP_CLASSES);
    }

    // ===== The frozen stores' own failures =====

    /** One site on the real import, so each store below lists a violation ArchUnit genuinely reports. */
    private static final ArchRule PROBE_RULE = noClasses()
            .that().haveFullyQualifiedName("utils.AppClock")
            .should().haveSimpleName("AppClock")
            .because("the store tests need exactly one site");

    private static final String GONE_SITE =
            "Method <tools.Gone.run()> calls method <java.lang.ProcessBuilder.start()> in (Gone.java:9)";

    private static List<String> probeSites() {
        var sites = PROBE_RULE.evaluate(APP_CLASSES).getFailureReport().getDetails();
        assertEquals(1, sites.size(), "the probe rule must report exactly one site: " + sites);
        return sites;
    }

    /** A store in {@code folder} listing {@code sites} under {@code description}, updates on only if asked. */
    private static Allowlist storeAt(Path folder, String description, List<String> sites, boolean updates)
            throws IOException {
        var keys = new Properties();
        keys.setProperty(description, "probe");
        try (var out = Files.newOutputStream(folder.resolve("stored.rules"))) {
            keys.store(out, null);
        }
        Files.writeString(folder.resolve("probe"), String.join("\n", sites) + "\n");
        return new Allowlist("probe", Map.of("default.path", folder.toString(),
                "default.allowStoreUpdate", Boolean.toString(updates)));
    }

    private static Properties storedRules(Path folder) throws IOException {
        var keys = new Properties();
        try (var in = Files.newInputStream(folder.resolve("stored.rules"))) {
            keys.load(in);
        }
        return keys;
    }

    @Test
    void aFrozenRuleWhoseStoreStillListsEverySitePasses(@TempDir Path folder) throws IOException {
        var store = storeAt(folder, PROBE_RULE.getDescription(), probeSites(), false);

        FreezingArchRule.freeze(PROBE_RULE).persistIn(store).check(APP_CLASSES);

        assertEquals(probeSites().getFirst() + "\n", Files.readString(folder.resolve("probe")));
    }

    @Test
    void aListedSiteThatStopsMatchingFailsNamingTheLineToDelete(@TempDir Path folder) throws IOException {
        var listed = List.of(probeSites().getFirst(), GONE_SITE);
        var store = storeAt(folder, PROBE_RULE.getDescription(), listed, false);

        var frozen = FreezingArchRule.freeze(PROBE_RULE).persistIn(store);
        var error = assertThrows(AssertionError.class, () -> frozen.check(APP_CLASSES));

        assertEquals("these sites listed in " + folder + "/probe no longer match the rule: delete each line "
                + "from that file by hand. Store updates stay off in conf/archunit.properties, so the allowlist "
                + "shrinks only by an edit someone reviews:\n" + GONE_SITE, error.getMessage());
        assertEquals(String.join("\n", listed) + "\n", Files.readString(folder.resolve("probe")));
    }

    @Test
    void aFrozenRuleWhoseTextChangedFailsNamingTheRegenerationRun(@TempDir Path folder) throws IOException {
        var store = storeAt(folder, "an earlier description of the rule", probeSites(), false);

        var frozen = FreezingArchRule.freeze(PROBE_RULE).persistIn(store);
        var error = assertThrows(AssertionError.class, () -> frozen.check(APP_CLASSES));

        assertEquals(folder + "/stored.rules has no key for this rule, so its description changed: the "
                + "because-text is part of the key. Regenerate the store deliberately: set "
                + "freeze.store.default.allowStoreCreation and allowStoreUpdate to true in conf/archunit.properties, "
                + "run this class alone, set both back, delete the old key (the other line ending =probe) from "
                + "stored.rules, and check that " + folder + "/probe still lists the same sites "
                + "(docs/agents/capabilities.md). The rule now reads: " + PROBE_RULE.getDescription(),
                error.getMessage());
        assertEquals(Set.of("an earlier description of the rule"), storedRules(folder).stringPropertyNames());
    }

    /** What the regeneration run that message asks for does: the sites move to the new key, the old key stays. */
    @Test
    void theRegenerationRunStoresTheSitesUnderTheNewKeyAndLeavesTheOldOne(@TempDir Path folder) throws IOException {
        var store = storeAt(folder, "an earlier description of the rule", List.of(GONE_SITE), true);

        FreezingArchRule.freeze(PROBE_RULE).persistIn(store).check(APP_CLASSES);

        assertEquals(probeSites().getFirst() + "\n", Files.readString(folder.resolve("probe")));
        var keys = storedRules(folder);
        assertEquals(Set.of("an earlier description of the rule", PROBE_RULE.getDescription()),
                keys.stringPropertyNames());
        assertEquals("probe", keys.getProperty(PROBE_RULE.getDescription()));
    }

    // ===== Shared machinery =====

    /**
     * Freezes {@code rule} against {@code archunit_store/<storeFileName>}. The explicit name
     * replaces ArchUnit's default random UUID so the checked-in allowlist can be read, reviewed
     * and counted down as a file rather than chased through {@code stored.rules}.
     */
    static ArchRule frozen(ArchRule rule, String storeFileName) {
        return FreezingArchRule.freeze(rule).persistIn(new Allowlist(storeFileName, Map.of()));
    }

    /**
     * The checked-in store, whose refusal to be rewritten names the fix. ArchUnit's own refusal names
     * the switch that turns store updates on, which is the one fix that re-freezes whatever the run
     * found. {@code overrides} replace {@code freeze.store.*} settings, so a test can aim it at a copy.
     */
    static final class Allowlist implements ViolationStore {
        private final TextFileBasedViolationStore files;
        private final String fileName;
        private final Map<String, String> overrides;
        private boolean updatesAllowed;
        private String folder = "archunit_store";

        Allowlist(String fileName, Map<String, String> overrides) {
            this.files = new TextFileBasedViolationStore(_ -> fileName);
            this.fileName = fileName;
            this.overrides = overrides;
        }

        @Override
        public void initialize(Properties properties) {
            var configured = new Properties();
            configured.putAll(properties);
            configured.putAll(overrides);
            // TextFileBasedViolationStore's own defaults, which it does not expose.
            updatesAllowed = Boolean.parseBoolean(configured.getProperty("default.allowStoreUpdate", "true"));
            folder = configured.getProperty("default.path", "archunit_store");
            files.initialize(configured);
        }

        @Override
        public boolean contains(ArchRule rule) {
            return files.contains(rule);
        }

        @Override
        public List<String> getViolations(ArchRule rule) {
            return files.getViolations(rule);
        }

        @Override
        public void save(ArchRule rule, List<String> violations) {
            if (updatesAllowed) {
                files.save(rule, violations);
                return;
            }
            if (!files.contains(rule)) {
                throw new AssertionError(folder + "/stored.rules has no key for this rule, so its description "
                        + "changed: the because-text is part of the key. Regenerate the store deliberately: set "
                        + "freeze.store.default.allowStoreCreation and allowStoreUpdate to true in "
                        + "conf/archunit.properties, run this class alone, set both back, delete the old key (the "
                        + "other line ending =" + fileName + ") from stored.rules, and check that " + folder + "/"
                        + fileName + " still lists the same sites (docs/agents/capabilities.md). The rule now "
                        + "reads: " + rule.getDescription());
            }
            // FreezingArchRule saves the stored lines that still match, so the rest are the solved ones.
            var solved = new ArrayList<>(files.getViolations(rule));
            solved.removeAll(violations);
            throw new AssertionError("these sites listed in " + folder + "/" + fileName + " no longer match the "
                    + "rule: delete each line from that file by hand. Store updates stay off in "
                    + "conf/archunit.properties, so the allowlist shrinks only by an edit someone reviews:\n"
                    + String.join("\n", solved));
        }
    }

    /**
     * Fails when a predicate matches fewer holders than the baseline recorded. With the store
     * switches pinned off a stale entry already fails the rule; the floor is what protects the
     * deliberate regeneration run, where a predicate that stopped matching would prune its
     * store to empty and then pass forever.
     */
    private static void assertFloor(Set<String> matched, int floor, String what) {
        assertTrue(matched.size() >= floor,
                "expected at least " + floor + " " + what + ", found " + matched.size()
                        + " " + matched + " — the predicate stopped matching, and the frozen rule would "
                        + "prune its baseline to empty and pass. If a holder was genuinely removed, lower "
                        + "the constant to the count found; otherwise fix the predicate until it finds "
                        + "them again");
    }

    private static boolean isToolsClass(JavaClass javaClass) {
        var pkg = javaClass.getPackageName();
        return "tools".equals(pkg) || pkg.startsWith("tools.");
    }

    /** Distinct {@code .java} file names, within {@code scope}, whose compiled classes make a matching access. */
    private static Set<String> sourceFilesAccessing(DescribedPredicate<JavaAccess<?>> predicate,
                                                    Predicate<JavaClass> scope) {
        var files = new TreeSet<String>();
        for (JavaClass javaClass : APP_CLASSES) {
            if (scope.test(javaClass) && javaClass.getAccessesFromSelf().stream().anyMatch(predicate)) {
                javaClass.getSource().flatMap(Source::getFileName).ifPresent(files::add);
            }
        }
        return files;
    }
}
