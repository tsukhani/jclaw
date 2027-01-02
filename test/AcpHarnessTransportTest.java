import com.agentclientprotocol.sdk.client.transport.AgentParameters;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import tools.AcpHarnessTransport;

import java.util.List;
import java.util.function.Function;

class AcpHarnessTransportTest extends UnitTest {

    /** Told by its length from what any other test JVM starts. */
    private static final String SECONDS = "4795." + ProcessHandle.current().pid();

    private final AcpHarnessTransport transport =
            new AcpHarnessTransport(AgentParameters.builder("sleep").args(SECONDS).build());

    @AfterEach
    void endTheHarness() {
        running().forEach(ProcessHandle::destroyForcibly);
        transport.close();
    }

    @Test
    void aHarnessStillStartingWhenItIsStoppedEndsAsSoonAsItHasStarted() {
        transport.killHarness();
        transport.connect(Function.identity()).block();
        assertHarnesses(0);
    }

    @Test
    void aHarnessNobodyStoppedRunsUntilItIsStopped() {
        transport.connect(Function.identity()).block();
        assertHarnesses(1);
        transport.killHarness();
        assertHarnesses(0);
    }

    /** The SDK waits for the harness to end, which a stop's caller must not. */
    @Test
    void closingAStoppedHarnessWaitsForNoneOfItsContainers() throws Exception {
        try (var docker = new ContainerClientFixture()) {
            var client = docker.command(0);
            var stopped = new AcpHarnessTransport(
                    AgentParameters.builder(client.getFirst()).args(client.subList(1, client.size())).build());
            stopped.connect(Function.identity()).block();
            AwaitFixture.await().untilAsserted(() -> assertEquals(List.of("started"), docker.logged()));

            stopped.killHarness();
            stopped.closeGracefully().block();

            assertFalse(docker.running().isEmpty(), "closed ahead of the container's end");
            AwaitFixture.await().untilAsserted(() -> assertEquals(List.of(), docker.running()));
            assertEquals(List.of("started", "asked", "asked"), docker.logged());
        }
    }

    private static void assertHarnesses(int count) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(count, running().size()));
    }

    private static List<ProcessHandle> running() {
        return ProcessHandle.allProcesses()
                .filter(p -> p.info().arguments().filter(a -> List.of(a).contains(SECONDS)).isPresent())
                .toList();
    }
}
