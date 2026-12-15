import agents.ToolRegistry;
import channels.Channel.SendResult;
import channels.WhatsAppCobaltChannel;
import channels.WhatsAppInbound;
import channels.WhatsAppInboundMessage;
import com.google.gson.JsonObject;
import models.Agent;
import models.AgentToolConfig;
import models.Conversation;
import models.WhatsAppBinding;
import models.WhatsAppTransport;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.ConversationQueue;
import services.Tx;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * JF-1170: a WhatsApp-Web message from the binding's owner number is the owner's, as a Telegram owner's is. Each turn
 * runs through the dispatch the socket calls, on a stand-in model that records what each call offered and was sent,
 * with the Cobalt socket stood in for; the agent's only file tool is the shell.
 */
class WhatsAppOwnerTurnTest extends UnitTest {

    private static final String OWNER = "+15551234567";
    private static final String OWNER_JID = "15551234567@s.whatsapp.net";
    private static final String OTHER_JID = "15559990000@s.whatsapp.net";
    private static final String GROUP_JID = "120363000000001170@g.us";
    private static final String NOT_OWNER = "Only the operator can use this command.";
    private static final String NO_RUNS = "No subagent runs in this conversation.";
    private static final String MISSED_DOCUMENT =
            "[The document attached to this message could not be downloaded, so it is not included.]";
    private static final String CANNOT_OPEN = "[Attached file: terms.pdf — you have no tool that can open files, so"
            + " you cannot read it; tell the sender you cannot open files rather than asking for it again]";

    @BeforeEach
    void canonicalTools() {
        ToolRegistryFixture.canonicalForTest();
    }

    @AfterEach
    void releaseTools() {
        ToolRegistryFixture.release();
    }

    // ── Who the owner is ──

    @Test
    void onlyTheOwnerNumberOnAWhatsAppWebBindingIsTheOwnerInAPrivateChatOrAGroup() {
        var web = binding(WhatsAppTransport.WHATSAPP_WEB, OWNER);
        assertEquals(List.of(true, true, true, false, false), List.of(
                WhatsAppInbound.fromOwner(web, dm(OWNER_JID, "hi")),
                WhatsAppInbound.fromOwner(web, dm("15551234567:7@s.whatsapp.net", "hi")),
                WhatsAppInbound.fromOwner(web, inGroup(OWNER_JID, "hi")),
                WhatsAppInbound.fromOwner(web, dm(OTHER_JID, "hi")),
                WhatsAppInbound.fromOwner(web, dm("15551234567@lid", "hi"))),
                "[the owner, the owner's linked device, the owner in a group, another number, a LID with the owner's"
                        + " digits]");
    }

    @Test
    void noSenderIsTheOwnerOfACloudApiBindingOrOfAWebBindingWithNoOwnerNumber() {
        assertEquals(List.of(false, false, false, false), List.of(
                WhatsAppInbound.fromOwner(binding(WhatsAppTransport.CLOUD_API, OWNER), dm("15551234567", "hi")),
                WhatsAppInbound.fromOwner(binding(WhatsAppTransport.CLOUD_API, OWNER), dm(OWNER_JID, "hi")),
                WhatsAppInbound.fromOwner(binding(WhatsAppTransport.WHATSAPP_WEB, null), dm(OWNER_JID, "hi")),
                WhatsAppInbound.fromOwner(binding(WhatsAppTransport.WHATSAPP_WEB, " "), dm(OWNER_JID, "hi"))),
                "[a Cloud-API sender with the number its row names, the owner's JID there, a Web binding with no"
                        + " owner, one whose owner number is blank]");
    }

    // ── What the owner's turn gets ──

    @Test
    void theOwnersPrivateMessageIsOfferedTheShellAndAnotherNumbersIsNot() throws Exception {
        assertEquals(List.of(true, false), List.of(
                firstCallFrom(OWNER, OWNER_JID).tools().contains(ToolRegistry.EXEC_TOOL),
                firstCallFrom(null, OTHER_JID).tools().contains(ToolRegistry.EXEC_TOOL)));
    }

    @Test
    void theOwnersOwnerOnlyCommandRunsAndAnotherNumbersIsRefused() throws Exception {
        assertEquals(List.of(NO_RUNS, NOT_OWNER), List.of(
                commandReply(OWNER, dm(OWNER_JID, "/subagent")),
                commandReply(null, dm(OTHER_JID, "/subagent"))));
    }

    @Test
    void inAGroupTheOwnersOwnerOnlyCommandRunsAndAMembersIsRefused() throws Exception {
        assertEquals(List.of(NO_RUNS, NOT_OWNER), List.of(
                commandReply(OWNER, inGroup(OWNER_JID, "/subagent")),
                commandReply(OWNER, inGroup(OTHER_JID, "/subagent"))));
    }

    @Test
    void inAGroupTheOwnersTurnIsStillNotOfferedTheShell() throws Exception {
        try (var bound = new Bound(OWNER, false)) {
            WhatsAppInbound.dispatchMessage(bound.binding, inGroup(OWNER_JID, "hi"));
            bound.awaitReplies(1, GROUP_JID);
            assertFalse(bound.calls.getFirst().tools().contains(ToolRegistry.EXEC_TOOL), bound.calls.toString());
        }
    }

    @Test
    void aMessageTheOwnerQueuesBehindARunningTurnRunsAsTheOwnersAndAGuestsDoesNot() throws Exception {
        assertEquals(List.of(List.of(true, true), List.of(false, false)), List.of(
                shellOfferedToEachOfTwoMessages(OWNER, OWNER_JID),
                shellOfferedToEachOfTwoMessages(null, OTHER_JID)));
    }

    @Test
    void aDocumentTheOwnerSendsAnAgentWhoseOnlyFileToolIsTheShellIsNotOneItCannotOpen() throws Exception {
        assertEquals(List.of("please review\n\n" + MISSED_DOCUMENT, "please review\n\n" + CANNOT_OPEN), List.of(
                firstCallFrom(OWNER, document(OWNER_JID)).userText(),
                firstCallFrom(null, document(OTHER_JID)).userText()));
    }

    // ── Helpers ──

    /** What one call to the model offered and the user message it ended on. */
    private record Call(Set<String> tools, String userText) {}

    private static Call firstCallFrom(@Nullable String ownerNumber, String from) throws Exception {
        return firstCallFrom(ownerNumber, dm(from, "hi"));
    }

    private static Call firstCallFrom(@Nullable String ownerNumber, WhatsAppInboundMessage msg) throws Exception {
        try (var bound = new Bound(ownerNumber, false)) {
            WhatsAppInbound.dispatchMessage(bound.binding, msg);
            bound.awaitReplies(1, msg.from());
            assertEquals(1, bound.calls.size(), bound.calls.toString());
            return bound.calls.getFirst();
        }
    }

    private static String commandReply(@Nullable String ownerNumber, WhatsAppInboundMessage msg) throws Exception {
        try (var bound = new Bound(ownerNumber, false)) {
            WhatsAppInbound.dispatchMessage(bound.binding, msg);
            assertTrue(await(() -> !bound.sent.isEmpty()), "the command was never answered");
            assertEquals(List.of(), bound.calls, "a command reaches no model");
            return bound.sent.getFirst();
        }
    }

    /**
     * Whether the shell is offered to the turn of {@code from}'s first message and to the turn its second runs in once
     * it has waited behind the first.
     */
    private static List<Boolean> shellOfferedToEachOfTwoMessages(@Nullable String ownerNumber, String from)
            throws Exception {
        try (var bound = new Bound(ownerNumber, true)) {
            WhatsAppInbound.dispatchMessage(bound.binding, dm(from, "first"));
            assertTrue(bound.model.called.await(30, TimeUnit.SECONDS), "the first turn never reached the model");
            var conversationId = bound.conversationId(from);
            WhatsAppInbound.dispatchMessage(bound.binding, dm(from, "second"));
            assertTrue(await(() -> ConversationQueue.snapshot(conversationId, "whatsapp").queueSize() == 1),
                    "the second message never queued behind the first");
            bound.model.release();
            bound.awaitReplies(2, from);
            assertEquals(List.of("first", "second"), bound.calls.stream().map(Call::userText).toList());
            return bound.calls.stream().map(call -> call.tools().contains(ToolRegistry.EXEC_TOOL)).toList();
        }
    }

    private static WhatsAppBinding binding(WhatsAppTransport transport, @Nullable String ownerNumber) {
        var b = new WhatsAppBinding();
        b.transport = transport;
        b.ownerNumber = ownerNumber;
        return b;
    }

    private static WhatsAppInboundMessage dm(String from, String text) {
        return new WhatsAppInboundMessage("wamid.jf1170-" + System.nanoTime(), from, from,
                WhatsAppInboundMessage.CHAT_DIRECT, null, WhatsAppInboundMessage.MessageType.TEXT, text, null, null,
                List.of(), false, null, null);
    }

    private static WhatsAppInboundMessage inGroup(String from, String text) {
        return new WhatsAppInboundMessage("wamid.jf1170-" + System.nanoTime(), from, GROUP_JID,
                WhatsAppInboundMessage.CHAT_GROUP, null, WhatsAppInboundMessage.MessageType.TEXT, text, null, null,
                List.of(), true, null, null);
    }

    /** A document whose download fails, as every WhatsApp-Web download does with no live session for the binding. */
    private static WhatsAppInboundMessage document(String from) {
        return new WhatsAppInboundMessage("wamid.jf1170-" + System.nanoTime(), from, from,
                WhatsAppInboundMessage.CHAT_DIRECT, null, WhatsAppInboundMessage.MessageType.DOCUMENT,
                "please review", null, null,
                List.of(new WhatsAppInboundMessage.PendingMedia("m-doc", "application/pdf", 0, "terms.pdf", false)),
                false, null, null);
    }

    private static boolean await(BooleanSupplier condition) throws InterruptedException {
        var deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(50);
        }
        return false;
    }

    /**
     * An agent on a stand-in model, its only file tool the shell, bound to an enabled WhatsApp-Web binding with
     * {@code ownerNumber}; every model call waits for {@link HeldModel#release} when {@code holding}.
     */
    private static final class Bound implements AutoCloseable {

        final List<Call> calls = new CopyOnWriteArrayList<>();
        final List<String> sent = new CopyOnWriteArrayList<>();
        final HeldModel model;
        final WhatsAppBinding binding;
        private final Agent agent;
        private final Field senderField;
        private final Object originalSender;

        Bound(@Nullable String ownerNumber, boolean holding) throws Exception {
            senderField = WhatsAppCobaltChannel.class.getDeclaredField("textSender");
            senderField.setAccessible(true);
            originalSender = senderField.get(null);
            model = new HeldModel((held, exchange, request) -> {
                // A call with no tools is no turn's: a title or a memory pass.
                if (request.has("tools")) calls.add(callOf(request));
                if (holding) held.awaitRelease();
                LlmReplyFixture.send(exchange, HeldModel.replyCompletion());
            });
            try {
                senderField.set(null, (WhatsAppCobaltChannel.TextSender) (_, _, text) -> {
                    sent.add(text);
                    return SendResult.OK;
                });
                agent = Tx.run(() -> {
                    var created = AgentService.create("jf1170-wa-" + System.nanoTime(), model.provider,
                            HeldModel.MODEL);
                    created.enabled = true;
                    created.save();
                    Map.of("filesystem", false, "documents", false, ToolRegistry.EXEC_TOOL, true)
                            .forEach((tool, on) -> {
                                var row = AgentToolConfig.findByAgentAndTool(created, tool);
                                if (row == null) {
                                    row = new AgentToolConfig();
                                    row.agent = created;
                                    row.toolName = tool;
                                }
                                row.enabled = on;
                                row.save();
                            });
                    return created;
                });
                ToolRegistry.invalidateDisabledToolsCache(agent);
                binding = Tx.run(() -> {
                    var b = new WhatsAppBinding();
                    b.transport = WhatsAppTransport.WHATSAPP_WEB;
                    b.agent = Agent.findById(agent.id);
                    b.ownerNumber = ownerNumber;
                    b.enabled = true;
                    b.save();
                    return b;
                });
            } catch (Exception | AssertionError e) {
                senderField.set(null, originalSender);
                model.close();
                throw e;
            }
        }

        /** The conversation the agent keeps with {@code peerId}, once its first turn has opened it. */
        Long conversationId(String peerId) throws InterruptedException {
            var found = new Long[1];
            assertTrue(await(() -> (found[0] = Tx.run(() -> {
                Conversation c = Conversation.find("agent.id = ?1 AND channelType = ?2 AND peerId = ?3",
                        agent.id, "whatsapp", peerId).first();
                return c == null ? null : c.id;
            })) != null), "no conversation with " + peerId);
            return found[0];
        }

        /** Waits for {@code count} replies in the chat with {@code peerId}, then for its queue to empty. */
        void awaitReplies(int count, String peerId) throws InterruptedException {
            assertTrue(await(() -> sent.size() >= count), "expected " + count + " replies, got " + sent);
            var conversationId = conversationId(peerId);
            assertTrue(await(() -> !ConversationQueue.isBusy(conversationId)), "the turn never ended");
        }

        private static Call callOf(JsonObject request) {
            var tools = new TreeSet<String>();
            request.getAsJsonArray("tools").forEach(
                    t -> tools.add(t.getAsJsonObject().getAsJsonObject("function").get("name").getAsString()));
            var userText = "";
            for (var m : request.getAsJsonArray("messages")) {
                var message = m.getAsJsonObject();
                var content = message.get("content");
                // The turn's clock rides in a user message of its own after the sender's.
                if ("user".equals(message.get("role").getAsString()) && content != null && content.isJsonPrimitive()
                        && !content.getAsString().strip().startsWith("## Current Date and Time")) {
                    userText = content.getAsString();
                }
            }
            return new Call(tools, userText);
        }

        @Override
        public void close() throws Exception {
            model.release();
            try {
                Tx.run(() -> {
                    WhatsAppBinding b = WhatsAppBinding.findById(binding.id);
                    if (b != null) b.delete();
                    List<Conversation> chats = Conversation.find("agent.id = ?1", agent.id).fetch();
                    for (var chat : chats) ConversationQueue.forgetForTest(chat.id);
                    Agent a = Agent.findById(agent.id);
                    if (a != null) AgentService.delete(a);
                    return null;
                });
            } finally {
                senderField.set(null, originalSender);
                model.close();
            }
        }
    }
}
