import channels.SlackChannel;
import channels.SlackChannel.TestModeRefusal;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.platform.commons.support.AnnotationSupport;
import play.Play;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Fails the test in which a Slack call was refused in test mode, which otherwise only logs an error line (JF-1457):
 * see {@code SlackChannel.refuseInTestMode}. A refusal made outside every test of a class, in an {@code @BeforeAll}
 * or {@code @AfterAll} or on a thread a test left running, fails the class once its tests have run. A test that makes
 * such a call on purpose declares {@link ExpectsSlackRefusals}.
 *
 * <p>Jupiter registers it for every class of Gradle's test task, through {@code test/META-INF/services} and the
 * auto-detection build.gradle.kts turns on for this class alone. It finds it through the test worker thread's loader,
 * the system one, so this class comes from Gradle's compile of test/, whose {@code SlackChannel} is not the one the
 * application runs: it hands each callback to {@link Checks} as Play's loader defines it, the loader the fork's
 * runner loads the test classes and the application through.
 */
public final class SlackRefusalGuard implements BeforeAllCallback, BeforeEachCallback, AfterEachCallback,
        AfterAllCallback {

    private final Object checks;

    public SlackRefusalGuard() throws ReflectiveOperationException {
        var loader = Play.classloader != null ? Play.classloader : SlackRefusalGuard.class.getClassLoader();
        checks = Class.forName(Checks.class.getName(), true, loader).getConstructor().newInstance();
    }

    @Override
    public void beforeAll(ExtensionContext context) throws Exception {
        ((BeforeAllCallback) checks).beforeAll(context);
    }

    @Override
    public void beforeEach(ExtensionContext context) throws Exception {
        ((BeforeEachCallback) checks).beforeEach(context);
    }

    @Override
    public void afterEach(ExtensionContext context) throws Exception {
        ((AfterEachCallback) checks).afterEach(context);
    }

    @Override
    public void afterAll(ExtensionContext context) throws Exception {
        ((AfterAllCallback) checks).afterAll(context);
    }

    /** The checks themselves, on the refusals the application's {@code SlackChannel} kept. */
    public static final class Checks implements BeforeAllCallback, BeforeEachCallback, AfterEachCallback,
            AfterAllCallback {

        private static final ExtensionContext.Namespace NAMESPACE = ExtensionContext.Namespace.create(Checks.class);

        /** The class that last ended in this JVM: a refusal made before the next one began most likely came from it. */
        private static volatile String lastClass = "none";

        /** The refusals made in a class outside its tests; a test's context reads it from its class's store. */
        private record OutsideTests(List<String> refusals) {}

        @Override
        public void beforeAll(ExtensionContext context) {
            var outside = new OutsideTests(new ArrayList<>());
            context.getStore(NAMESPACE).put(OutsideTests.class, outside);
            describe(SlackChannel.drainRefusalsForTest(), "before the class began; the class before it here: "
                    + lastClass, outside.refusals());
        }

        @Override
        public void beforeEach(ExtensionContext context) {
            describe(SlackChannel.drainRefusalsForTest(), "outside a test: in @BeforeAll or on a thread a test left"
                    + " running", outsideTests(context));
        }

        @Override
        public void afterEach(ExtensionContext context) {
            var refused = new ArrayList<String>();
            describe(SlackChannel.drainRefusalsForTest(), "during the test", refused);
            var expected = AnnotationSupport.isAnnotated(context.getTestMethod(), ExpectsSlackRefusals.class);
            if (expected && refused.isEmpty()) {
                throw new AssertionError("The test declares @ExpectsSlackRefusals, and test mode refused none of its"
                        + " Slack calls: drop the annotation, or make the call it was meant to make");
            }
            if (!expected && !refused.isEmpty()) {
                throw new AssertionError(failure(refused));
            }
        }

        @Override
        public void afterAll(ExtensionContext context) {
            var outside = outsideTests(context);
            describe(SlackChannel.drainRefusalsForTest(), "after its last test: in @AfterAll or on a thread a test"
                    + " left running", outside);
            lastClass = context.getRequiredTestClass().getName();
            if (!outside.isEmpty()) {
                throw new AssertionError(failure(outside));
            }
        }

        private static List<String> outsideTests(ExtensionContext context) {
            return Objects.requireNonNull(context.getStore(NAMESPACE).get(OutsideTests.class, OutsideTests.class),
                    "beforeAll stores it for every class").refusals();
        }

        private static void describe(List<TestModeRefusal> refusals, String when, List<String> into) {
            refusals.forEach(r -> into.add(r.message() + " [thread " + r.thread() + ", " + when + "]"));
        }

        private static String failure(List<String> refusals) {
            return "Test mode refused " + refusals.size() + " Slack call(s) with no stand-in. Install one"
                    + " (SlackWebApiStandIn, SlackChannel.installForTest) and wait for the calls before putting it"
                    + " back, or, for a test that makes the call on purpose, declare @ExpectsSlackRefusals:\n  "
                    + String.join("\n  ", refusals);
        }
    }
}
