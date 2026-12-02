import agents.ToolRegistry;
import jobs.ToolRegistrationJob;

import java.util.List;

/**
 * Stubs {@link ToolRegistry}'s native tools for a test and puts the canonical set back after it (JCLAW-894).
 * The registry holds its tool map in process-global statics, which outlive a class: {@code ToolSystemTest} once
 * published a four-tool stub in {@code @BeforeEach} and never restored it, so every class its JVM ran after it saw
 * the stub, and {@code ToolResultVerifierTest} asked for {@code exec} and got null.
 *
 * <h2>Restore is {@code registerAll()}, not a snapshot</h2>
 *
 * <p>The snapshot idiom several classes used — {@code var saved =
 * ToolRegistry.listTools()} … {@code ToolRegistry.publish(saved)} — is itself
 * wrong. {@code listTools()} returns the MERGED map (natives + MCP-discovered
 * external groups), while {@code publish()} replaces only the NATIVE map. Round-
 * tripping through it therefore promotes every external tool into the native slot,
 * where nothing will ever unpublish it. {@link ToolRegistrationJob#registerAll()}
 * rebuilds the canonical native set and leaves external groups untouched, which is
 * what "restore" actually means here.
 */
public final class ToolRegistryFixture {

    private ToolRegistryFixture() {}

    /** Install {@code tools} as the native set. Call in {@code @BeforeEach}; pair with {@link #release()}. */
    public static void publishForTest(List<ToolRegistry.Tool> tools) {
        ToolRegistry.publish(tools);
    }

    /** Install the canonical native set, for a test that asserts a tool is registered rather than stubbing it. */
    public static void canonicalForTest() {
        ToolRegistrationJob.registerAll();
    }

    /**
     * Restore the canonical native set. Call in {@code @AfterEach}, which JUnit runs even when the test or a later
     * {@code @BeforeEach} fails, so a stub never outlives its test.
     */
    public static void release() {
        ToolRegistrationJob.registerAll();
    }

    /** Scoped form for a single test that stubs the registry inline rather than in {@code @BeforeEach}. */
    public static void withTools(List<ToolRegistry.Tool> tools, ThrowingBody body) throws Exception {
        publishForTest(tools);
        try {
            body.run();
        } finally {
            release();
        }
    }

    /** Scoped form for a test that needs the canonical registry, not a stub. */
    public static void withCanonicalTools(ThrowingBody body) throws Exception {
        canonicalForTest();
        try {
            body.run();
        } finally {
            release();
        }
    }

    /** Test bodies routinely throw checked exceptions, so {@link Runnable} does not fit. */
    @FunctionalInterface
    public interface ThrowingBody {
        void run() throws Exception;
    }
}
