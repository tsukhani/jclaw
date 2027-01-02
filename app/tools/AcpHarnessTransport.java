package tools;

import com.agentclientprotocol.sdk.client.transport.AgentParameters;
import com.agentclientprotocol.sdk.client.transport.StdioAcpClientTransport;
import com.agentclientprotocol.sdk.spec.AcpSchema.JSONRPCMessage;
import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Mono;
import utils.ProcessTree;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/** The ACP SDK's stdio transport, started without JClaw's own environment and stoppable with all the harness started. */
public final class AcpHarnessTransport extends StdioAcpClientTransport {

    /** The SDK ends the harness alone and hands its process to nobody, so what the harness started would stay (JF-1769). */
    private static final VarHandle PROCESS = processField();

    private volatile boolean killed;
    private final AtomicReference<@Nullable CompletableFuture<Void>> stopped = new AtomicReference<>();

    public AcpHarnessTransport(AgentParameters params) {
        super(params);
    }

    /**
     * JCLAW-779: the SDK spawns the harness with {@code pb.environment().putAll(params.getEnv())} on top of the full
     * inherited host env, and putAll never removes, so host secrets would survive. An empty base leaves only the
     * launch's own environment, already secret-filtered.
     */
    @Override
    protected ProcessBuilder getProcessBuilder() {
        var pb = super.getProcessBuilder();
        pb.environment().clear();
        return pb;
    }

    /** The SDK starts the harness on a thread of its own, so {@link #killHarness} can come before there is one to kill. */
    @Override
    public Mono<Void> connect(Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>> handler) {
        return super.connect(handler).doOnSuccess(_ -> {
            if (killed) killHarness();
        });
    }

    /**
     * Stops the harness and all it started, its containers included, without waiting for those ({@link ProcessTree#stop}).
     * Called before the client closes: once the harness has ended, nothing leads to them.
     */
    public void killHarness() {
        killed = true;
        var harness = harness();
        if (harness != null) stopped.set(ProcessTree.stop(harness.toHandle()));
    }

    /**
     * The SDK gives a harness nobody stopped time to end by itself, and then waits for its end. The containers such a one
     * leaves running are ended after it; a stopped one's closing waits elsewhere, so that no stop is held by it (JF-1804).
     */
    @Override
    public Mono<Void> closeGracefully() {
        return Mono.defer(() -> {
            var stop = stopped.get();
            if (stop != null && !stop.isDone()) {
                stop.thenRun(() -> super.closeGracefully().subscribe());
                return Mono.empty();
            }
            var harness = harness();
            var clients = harness == null ? List.<ProcessHandle>of() : ProcessTree.containerClients(harness.toHandle());
            return super.closeGracefully().doFinally(_ -> ProcessTree.endContainers(clients));
        });
    }

    private @Nullable Process harness() {
        return (@Nullable Process) PROCESS.getVolatile(this);
    }

    private static VarHandle processField() {
        try {
            return MethodHandles.privateLookupIn(StdioAcpClientTransport.class, MethodHandles.lookup())
                    .findVarHandle(StdioAcpClientTransport.class, "process", Process.class);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("this acp-core keeps the harness's process elsewhere", e);
        }
    }
}
