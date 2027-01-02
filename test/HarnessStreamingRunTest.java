import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jobs.ToolRegistrationJob;
import llm.ProviderRegistry;
import models.Agent;
import models.Conversation;
import models.Message;
import models.SubagentRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.AcpCapabilityCatalog;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.EventLogger;
import services.NotificationBus;
import services.Tx;
import tools.HarnessAdapter;
import tools.HarnessEvent;
import tools.SubagentSpawnTool;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.IntStream;

/**
 * JCLAW-662 streaming test: drives the {@code runtime:"acp"} coding-harness path
 * in STREAMING mode ({@code subagent.acp.mode=json}) end to end against a real
 * on-disk fake harness that emits multiple stdout lines, then exits 0.
 *
 * <p>The {@code generic} adapter turns every stdout line into a
 * {@link HarnessEvent.Kind#STEP} regardless of the line's shape, so the harness can
 * print plain deterministic lines (no JSON protocol to mimic) and each one is
 * guaranteed to fan out as exactly one step. Each step is (a) persisted as a
 * {@code codingrun_step} {@link Message} on the run's child {@link Conversation}
 * (Rail B replay) and (b) published on the {@link NotificationBus} as a
 * {@link NotificationBus#BUS_CODINGRUN_STEP} event (Rail B live), with a
 * {@link NotificationBus#BUS_CODINGRUN_DONE} on the terminal. No chat SSE turn is
 * ever registered here, so {@code callbacksFor(runId)} is null throughout — the
 * tab-closed / Rail-B-only case — and both rails must still fire.
 *
 * <p>Each test uses a unique {@code nonce} embedded in every harness line so the
 * process-global {@link NotificationBus} assertions isolate this run's events
 * from what other runs in the JVM, an earlier test's among them, publish.
 */
class HarnessStreamingRunTest extends TransactionalUnitTest {

    /** Distinct stdout lines the fake harness emits per run. */
    private static final int STEP_COUNT = 5;

    private final List<Path> tempScripts = new ArrayList<>();
    private final List<Runnable> unsubscribers = new ArrayList<>();

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        EventLogger.clear();
        ConfigService.clearCache();
        ProviderRegistry.refresh();
        new ToolRegistrationJob().doJob();
    }

    @AfterEach
    void teardown() throws Exception {
        for (var unsub : unsubscribers) unsub.run();
        unsubscribers.clear();
        EventLogger.clear();
        for (var script : tempScripts) Files.deleteIfExists(script);
        tempScripts.clear();
    }

    @Test
    void persistsStreamedSteps() throws Exception {
        var nonce = "streamsteps-" + System.nanoTime();
        var harness = writeStreamingHarness(nonce, STEP_COUNT);
        configureGenericJsonHarness(harness);
        var parent = createAcpAgent("p-stream-persist");
        commitAndReopen();

        var json = spawnAcp(parent.id);
        assertEquals("COMPLETED", json.get("status").getAsString(),
                "runtime=acp/json against a working harness must report COMPLETED");
        long runId = Long.parseLong(json.get("run_id").getAsString());

        assertPersistedSteps(runId, nonce);
    }

    @Test
    void publishesBusSteps() throws Exception {
        var nonce = "streambus-" + System.nanoTime();
        var harness = writeStreamingHarness(nonce, STEP_COUNT);
        configureGenericJsonHarness(harness);
        var parent = createAcpAgent("p-stream-bus");
        commitAndReopen();

        // Subscribe BEFORE spawning: the spawn publishes each step and its DONE before
        // execute returns, and the bus delivers them in order once drained.
        var received = new CopyOnWriteArrayList<String>();
        subscribe(received::add);

        var json = spawnAcp(parent.id);
        NotificationBus.awaitDetachedForTest();
        assertEquals("COMPLETED", json.get("status").getAsString());

        long stepEvents = received.stream()
                .filter(s -> s.contains(NotificationBus.BUS_CODINGRUN_STEP) && s.contains(nonce))
                .count();
        assertEquals(STEP_COUNT, stepEvents,
                "each streamed line must publish exactly one BUS_CODINGRUN_STEP event for this run");

        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(Long.parseLong(json.get("run_id").getAsString()));
        var inStartingChat = "\"conversationId\":" + run.parentConversation.id + ",";
        assertTrue(received.stream()
                        .filter(s -> s.contains(NotificationBus.BUS_CODINGRUN_STEP) && s.contains(nonce))
                        .allMatch(s -> s.contains(inStartingChat)),
                "each step must name the conversation the run was started from, so only that chat shows it");

        var completedRun = "\"runId\":" + json.get("run_id").getAsString() + ",\"status\":\"COMPLETED\"";
        boolean done = received.stream()
                .anyMatch(s -> s.contains(NotificationBus.BUS_CODINGRUN_DONE) && s.contains(completedRun));
        assertTrue(done, "the run's terminal must publish a BUS_CODINGRUN_DONE event carrying its status");
    }

    @Test
    void aRunsStepsWaitForNoEventClientWhoseWritesBlock() throws Exception {
        var nonce = "streamblocked-" + System.nanoTime();
        configureGenericJsonHarness(writeStreamingHarness(nonce, STEP_COUNT));
        var parent = createAcpAgent("p-stream-blocked");
        commitAndReopen();
        var unblock = new CountDownLatch(1);
        // Timed from the first step, so the harness's launch does not count.
        var firstStepAt = new AtomicLong();
        var received = new CopyOnWriteArrayList<String>();
        subscribe(line -> {
            if (!line.contains(nonce)) return;
            firstStepAt.compareAndSet(0L, System.nanoTime());
            try {
                unblock.await();
                received.add(line);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        JsonObject json;
        long afterFirstStepMs;
        try {
            json = spawnAcp(parent.id);
            afterFirstStepMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - firstStepAt.get());
            unblock.countDown();
            NotificationBus.awaitDetachedForTest();
        } finally {
            unblock.countDown();
        }

        assertEquals("COMPLETED", json.get("status").getAsString(), json.toString());
        assertTrue(afterFirstStepMs < NotificationBus.LISTENER_TIMEOUT_MS / 2,
                "the run waited " + afterFirstStepMs + " ms on a blocked client after its first step");
        assertEquals(IntStream.range(0, STEP_COUNT)
                        .mapToObj(i -> NotificationBus.BUS_CODINGRUN_STEP + " " + nonce + "-" + i).toList(),
                received.stream().map(line -> {
                    var event = JsonParser.parseString(line.substring("data: ".length())).getAsJsonObject();
                    return event.get("type").getAsString() + " " + event.getAsJsonObject("data").get("text").getAsString();
                }).toList());
    }

    @Test
    void nullChatCallbacksStillPersist() throws Exception {
        // No chat SSE turn is registered (no ToolContext.conversationId bound on the
        // spawn VT, no registerChatCallbacks), so callbacksFor(runId) is null — the
        // tab-closed / Rail-B-only case. Rail B (persist + bus) must still fire.
        var nonce = "streamnocb-" + System.nanoTime();
        var harness = writeStreamingHarness(nonce, STEP_COUNT);
        configureGenericJsonHarness(harness);
        var parent = createAcpAgent("p-stream-nocb");
        commitAndReopen();

        var received = new CopyOnWriteArrayList<String>();
        subscribe(received::add);

        var json = spawnAcp(parent.id);
        NotificationBus.awaitDetachedForTest();
        assertEquals("COMPLETED", json.get("status").getAsString());
        long runId = Long.parseLong(json.get("run_id").getAsString());

        assertPersistedSteps(runId, nonce);

        long stepEvents = received.stream()
                .filter(s -> s.contains(NotificationBus.BUS_CODINGRUN_STEP) && s.contains(nonce))
                .count();
        assertEquals(STEP_COUNT, stepEvents,
                "with no chat SSE watching, the bus must still carry every streamed step");
    }

    @Test
    void anOutputLineTheReaderCannotHandleFailsTheRunWithItsReasonAndStopsTheHarness() throws Exception {
        var adapter = (HarnessAdapter) Proxy.newProxyInstance(HarnessAdapter.class.getClassLoader(),
                new Class<?>[] {HarnessAdapter.class}, (_, _, _) -> {
                    throw new IllegalArgumentException("bad frame");
                });
        var read = Class.forName("tools.SubagentAcpRunner").getDeclaredMethod("streamStdout", Process.class,
                Long.class, HarnessAdapter.class, Consumer.class);
        read.setAccessible(true);
        var harness = new ProcessBuilder("/bin/sh", "-c", "echo frame; exec sleep 60").start();
        try {
            var reply = (CompletableFuture<?>) read.invoke(null, harness, -1L, adapter, null);

            var failure = assertThrows(ExecutionException.class, () -> reply.get(10, TimeUnit.SECONDS));
            assertEquals("JClaw could not read the coding harness's output: bad frame", failure.getCause().getMessage());
            assertTrue(harness.waitFor(Duration.ofSeconds(10)), "the harness goes on with nobody reading it");
        } finally {
            harness.destroyForcibly();
        }
    }

    // --- assertions --------------------------------------------------------

    /** Assert the run is COMPLETED and exactly {@link #STEP_COUNT} codingrun_step
     *  rows are persisted on the child Conversation in order, with strictly
     *  increasing metadata {@code seq} and the harness line as content. */
    private void assertPersistedSteps(long runId, String nonce) {
        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(runId);
        assertNotNull(run, "the acp streaming spawn must persist a SubagentRun row");
        assertEquals(SubagentRun.Status.COMPLETED, run.status,
                "the persisted acp streaming run must be COMPLETED");

        List<Message> steps = Message.find(
                "conversation = ?1 AND messageKind = ?2 ORDER BY id ASC",
                run.childConversation, SubagentSpawnTool.MESSAGE_KIND_CODINGRUN_STEP).fetch();
        assertEquals(STEP_COUNT, steps.size(),
                "each streamed harness line must persist exactly one codingrun_step Message");

        int prevSeq = -1;
        for (int i = 0; i < STEP_COUNT; i++) {
            Message m = steps.get(i);
            assertEquals(nonce + "-" + i, m.content,
                    "step " + i + " content must be the verbatim harness line");
            var meta = JsonParser.parseString(m.metadata).getAsJsonObject();
            assertEquals("step", meta.get("kind").getAsString(),
                    "generic-adapter steps carry kind=step in their metadata");
            int seq = meta.get("seq").getAsInt();
            assertTrue(seq > prevSeq,
                    "metadata seq must strictly increase (row " + i + " seq=" + seq
                            + " prev=" + prevSeq + ")");
            prevSeq = seq;
        }
    }

    @Test
    void streamedReplyTokensPersistAsOneRowPerBlock() throws Exception {
        // pi's JSONL streams the reply as text_delta tokens. Each token still reaches the chat
        // live, but the monitor and the transcript get one token event per block: the tokens
        // before a tool call, and the tokens after it, at the seq of each block's first token.
        Assumptions.assumeTrue(AcpCapabilityCatalog.stdioAcpLaunchCommand("pi") == null,
                "a pi-acp adapter on PATH would route this run over ACP instead of the wrapper");
        var nonce = "streamtok-" + System.nanoTime();
        var harness = writeScript("#!/bin/sh\ncat >/dev/null\n"
                + piToken(nonce + "-Hel") + piToken("lo ")
                + "printf '%s\\n' '{\"type\":\"tool_execution_start\",\"toolName\":\"write\"}'\n"
                + piToken("wor") + piToken("ld"));
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "pi");
        ConfigService.set(SubagentSpawnTool.ACP_MODE_KEY, "json");
        var parent = createAcpAgent("p-stream-tokens");
        commitAndReopen();
        var received = new CopyOnWriteArrayList<String>();
        subscribe(received::add);

        var json = spawnAcp(parent.id);
        NotificationBus.awaitDetachedForTest();
        assertEquals("COMPLETED", json.get("status").getAsString(), json.toString());
        assertEquals(nonce + "-Hello world", json.get("reply").getAsString(),
                "the reply is still every token, in order");
        long runId = Long.parseLong(json.get("run_id").getAsString());

        JPA.em().clear();
        SubagentRun run = SubagentRun.findById(runId);
        assertNotNull(run);
        List<Message> rows = Message.find("conversation = ?1 AND messageKind = ?2 ORDER BY id ASC",
                run.childConversation, SubagentSpawnTool.MESSAGE_KIND_CODINGRUN_STEP).fetch();
        var kinds = rows.stream().map(m -> JsonParser.parseString(m.metadata).getAsJsonObject().get("kind").getAsString()).toList();
        assertEquals(List.of("token", "tool_call", "token"), kinds,
                "one token row per block around the tool call, not one per token: " + rows.stream().map(m -> m.content).toList());
        assertEquals(nonce + "-Hello ", rows.getFirst().content);
        assertEquals("world", rows.get(2).content);
        assertEquals(1, JsonParser.parseString(rows.getFirst().metadata).getAsJsonObject().get("seq").getAsInt(),
                "a block is filed at its first token's seq");
        assertEquals(4, JsonParser.parseString(rows.get(2).metadata).getAsJsonObject().get("seq").getAsInt());

        long tokenBusEvents = received.stream()
                .filter(e -> e.contains(NotificationBus.BUS_CODINGRUN_STEP) && e.contains("\"kind\":\"token\"")
                        && (e.contains(nonce) || e.contains("world")))
                .count();
        assertEquals(2, tokenBusEvents, "the monitor sees one token event per block: " + received);
        assertTrue(received.stream().anyMatch(e -> e.contains("\"text\":\"" + nonce + "-Hello \"")),
                "the first block reaches the bus as one event carrying the whole text: " + received);
    }

    /** Longer than a pipe holds, so writing it cannot end before the harness reads it or stops. */
    private static final String LONG_TASK = "t".repeat(200_000);

    /** As the Linux mount check refuses a run: it says why, and exits with its status before it reads the task. */
    @ParameterizedTest
    @ValueSource(strings = {"batch", "json", "rpc"})
    void aHarnessThatStopsBeforeItReadsItsTaskFailsWithItsOwnReason(String mode) throws Exception {
        assertEquals("FAILED: ACP harness exited 126: refused before it started",
                outcomeOf(mode, "echo 'refused before it started' >&2\nexit 126\n"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"batch", "json", "rpc"})
    void aHarnessThatEndsWellWithoutReadingItsTaskIsNotFailedForIt(String mode) throws Exception {
        assertEquals("COMPLETED: nothing to do", outcomeOf(mode, "echo 'nothing to do'\nexit 0\n"));
    }

    /** Its reason alone fills a pipe, so it can exit only while that is being read. */
    @ParameterizedTest
    @ValueSource(strings = {"batch", "json", "rpc"})
    void aLongReasonIsReadWhileTheTaskIsStillBeingWritten(String mode) throws Exception {
        assertEquals("FAILED: ACP harness exited 126: " + "r".repeat(100_000),
                outcomeOf(mode, "head -c 100000 /dev/zero | tr '\\0' 'r' >&2\nexit 126\n"));
    }

    @Test
    @DisabledOnOs(value = OS.LINUX, disabledReason = "bwrap holds the run's input open until the harness ends, so the write waits")
    void aHarnessThatClosesItsInputAndRunsOnFailsForTheWrite() throws Exception {
        assertEquals("FAILED: ACP harness failed: Broken pipe", outcomeOf("batch", "exec 0<&-\nexec sleep 300\n"));
    }

    @Test
    void aHarnessThatAsksForPermissionReadsTheAnswerAndGoesOn() throws Exception {
        var request = "{\"type\":\"permission_request\",\"id\":\"req-1\",\"tool\":\"bash\",\"input\":{\"cmd\":\"ls\"}}";

        assertEquals("COMPLETED: " + request + "\nanswered", outcomeOf("rpc",
                "read -r task\necho '" + request + "'\nread -r decision\necho answered\n"));
    }

    /** Its child holds the pipe the task is still being written to, as the harness itself does under bwrap. */
    @ParameterizedTest
    @ValueSource(strings = {"batch", "json", "rpc"})
    void aHarnessThatNeverReadsItsTaskIsStoppedAtTheRunsTimeLimit(String mode) throws Exception {
        var sleep = "sleep 300." + System.nanoTime();
        assertEquals("TIMEOUT: Subagent run exceeded its 1-second idle budget (no activity)",
                outcomeOf(mode, sleep + "\ntrue\n", 1));
        assertNoneRunning(sleep);
    }

    /** Its child holds the run's output open too, as the harness itself does under bwrap. */
    @ParameterizedTest
    @ValueSource(strings = {"json", "rpc"})
    void aHarnessThatPrintsPastTheOutputLimitIsStoppedWithWhatItStarted(String mode) throws Exception {
        var sleep = "sleep 300." + System.nanoTime();
        assertEquals("FAILED: ACP harness printed more than 400,000 bytes and was killed.", outcomeOf(mode, """
                read -r task
                yes "$(head -c 10000 /dev/zero | tr '\\0' x)" | head -n 45
                %s
                true
                """.formatted(sleep)));
        assertNoneRunning(sleep);
    }

    /** {@code set -e} ends the script once a write fails, as a real coding program ends; a plain script runs on. */
    @ParameterizedTest
    @ValueSource(strings = {"json", "rpc"})
    void aHarnessThatWritesPastTheOutputLimitToStderrCompletes(String mode) throws Exception {
        assertEquals("COMPLETED: all done", outcomeOf(mode, """
                set -e
                head -c 1000000 /dev/zero | tr '\\0' e >&2
                echo all done
                """));
    }

    private static void assertNoneRunning(String command) {
        AwaitFixture.await().untilAsserted(() -> assertEquals(0, ProcessHandle.allProcesses()
                .filter(p -> p.info().commandLine().orElse("").contains(command)).count(), "processes the run left behind"));
    }

    /** The status, then the error or the reply, of a run given {@link #LONG_TASK} whose harness is a script of {@code body}. */
    private String outcomeOf(String mode, String body) throws Exception {
        return outcomeOf(mode, body, SubagentSpawnTool.DEFAULT_TIMEOUT_SECONDS);
    }

    private String outcomeOf(String mode, String body, int runTimeoutSeconds) throws Exception {
        // Pi is the harness whose rpc mode keeps its input open.
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "rpc".equals(mode) ? "pi" : "generic");
        if ("rpc".equals(mode)) {
            Assumptions.assumeTrue(AcpCapabilityCatalog.stdioAcpLaunchCommand("pi") == null, "pi here speaks ACP itself");
        }
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, writeScript("#!/bin/sh\n" + body).toString());
        ConfigService.set(SubagentSpawnTool.ACP_MODE_KEY, mode);
        var parent = createAcpAgent("p-unread-task");
        commitAndReopen();
        var args = new JsonObject();
        args.addProperty("task", LONG_TASK);
        args.addProperty("runtime", "acp");
        args.addProperty("runTimeoutSeconds", runTimeoutSeconds);
        var run = JsonParser.parseString(invokeOnVirtualThread(parent.id, args.toString())).getAsJsonObject();
        var status = run.get("status").getAsString();
        return status + ": " + run.get("COMPLETED".equals(status) ? "reply" : "error").getAsString();
    }

    /** One pi JSONL text_delta line printing {@code text}. */
    private static String piToken(String text) {
        return "printf '%s\\n' '{\"type\":\"message_update\",\"assistantMessageEvent\":{\"type\":\"text_delta\",\"delta\":\""
                + text + "\"}}'\n";
    }

    /** An executable temp script with {@code body}, deleted in teardown. */
    private Path writeScript(String body) throws Exception {
        var script = Files.createTempFile("jclaw-stream-harness-", ".sh");
        Files.writeString(script, body);
        script.toFile().setExecutable(true, false);
        tempScripts.add(script);
        return script;
    }

    // --- fixtures / helpers ------------------------------------------------

    /** Point the acp runtime at {@code harness} and select the generic adapter in
     *  streaming (json) mode. */
    private static void configureGenericJsonHarness(Path harness) {
        ConfigService.set(SubagentSpawnTool.ACP_COMMAND_KEY, harness.toString());
        ConfigService.set(SubagentSpawnTool.ACP_HARNESS_KEY, "generic");
        ConfigService.set(SubagentSpawnTool.ACP_MODE_KEY, "json");
    }

    /** A non-main agent granted the acp capability, with a resolvable web conversation. */
    private Agent createAcpAgent(String name) {
        var agent = AgentService.create(name, "test-provider", "test-model");
        agent.enabled = true;
        agent.acpAllowed = true;
        agent.save();
        ConversationService.create(agent, "web", "u-" + name);
        return agent;
    }

    /** Fake streaming harness: drain the task off stdin, then print {@code n}
     *  distinct nonce-tagged lines and exit 0. No sleeps — the reader sees all
     *  {@code n} lines then EOF. */
    private Path writeStreamingHarness(String nonce, int n) throws Exception {
        var sb = new StringBuilder("#!/bin/sh\ncat >/dev/null\n");
        IntStream.range(0, n).forEach(i ->
                sb.append("printf '%s\\n' '").append(nonce).append('-').append(i).append("'\n"));
        var script = Files.createTempFile("jclaw-stream-harness-", ".sh");
        Files.writeString(script, sb.toString());
        script.toFile().setExecutable(true, false);
        tempScripts.add(script);
        return script;
    }

    /** Spawn synchronously on a VT with runtime=acp and parse the tool's JSON reply. */
    private JsonObject spawnAcp(Long parentAgentId) throws Exception {
        var reply = invokeOnVirtualThread(parentAgentId,
                "{\"task\":\"stream-check\",\"runtime\":\"acp\"}");
        return JsonParser.parseString(reply).getAsJsonObject();
    }

    private Runnable subscribe(Consumer<String> listener) {
        var unsub = NotificationBus.subscribe(listener);
        unsubscribers.add(unsub);
        return unsub;
    }

    /** Commit pending setup rows so the VT-dispatched child run sees them. */
    private static void commitAndReopen() {
        JPA.em().getTransaction().commit();
        JPA.em().getTransaction().begin();
    }

    /** Drive SubagentSpawnTool.execute on a VT so its child run observes committed
     *  rows through its own persistence context. */
    private String invokeOnVirtualThread(Long parentAgentId, String argsJson) throws Exception {
        var resultRef = new AtomicReference<String>();
        var errorRef = new AtomicReference<Exception>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                var parent = Tx.run(() -> (Agent) Agent.findById(parentAgentId));
                var tool = new SubagentSpawnTool();
                resultRef.set(tool.execute(argsJson, parent));
            } catch (Exception e) {
                errorRef.set(e);
            }
        });
        thread.join(30_000);
        assertFalse(thread.isAlive(), "acp streaming spawn must complete within 30s");
        if (errorRef.get() != null) throw errorRef.get();
        return resultRef.get();
    }
}
