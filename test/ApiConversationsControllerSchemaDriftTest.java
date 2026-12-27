import agents.SideConversations;
import controllers.ApiConversationsController;
import controllers.ApiConversationsController.ConversationView;
import controllers.ApiConversationsController.MessageAttachmentView;
import controllers.ApiConversationsController.MessageView;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AttachmentService;
import services.WaitingQuestions;

import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * JCLAW-827: the {@code @Schema} records documenting the {@code /conversations}
 * and {@code /messages} responses are hand-maintained beside HashMap-based
 * emitters ({@code conversationToMap}, {@code messageToMap},
 * {@code AttachmentService.toViews}), so a new map key can silently drift out of the
 * OpenAPI contract. These tests populate every optional field, run the real
 * emitters via reflection, and assert the emitted keys are a subset of the
 * corresponding record's component names — failing the moment a map key lacks a
 * documented component.
 */
class ApiConversationsControllerSchemaDriftTest extends UnitTest {

    private static Set<String> componentNames(Class<?> recordClass) {
        return Arrays.stream(recordClass.getRecordComponents())
                .map(RecordComponent::getName)
                .collect(Collectors.toUnmodifiableSet());
    }

    private static Set<String> missing(Set<String> emitted, Set<String> allowed) {
        var diff = new HashSet<>(emitted);
        diff.removeAll(allowed);
        return diff;
    }

    @SuppressWarnings("unchecked")
    private static <T> T invoke(String name, Class<?>[] paramTypes, Object... args) throws Exception {
        Method m = ApiConversationsController.class.getDeclaredMethod(name, paramTypes);
        m.setAccessible(true);
        return (T) m.invoke(null, args);
    }

    @Test
    void messageMapKeysAreSubsetOfMessageView() throws Exception {
        var msg = new Message();
        msg.id = 1L;
        msg.role = "assistant";
        msg.content = "hi";
        msg.toolResults = "call-1";
        msg.toolResultStructured = "{}";
        msg.reasoning = "thinking";
        msg.roundText = "Checking both sites first.";
        msg.createdAt = Instant.now();
        msg.usageJson = "{}";
        msg.subagentRunId = 7L;
        msg.messageKind = "subagent_announce";
        msg.metadata = "{}";
        msg.truncated = true;

        Map<String, Object> emitted = invoke("messageToMap",
                new Class<?>[]{Message.class, List.class}, msg, List.of());

        var allowed = componentNames(MessageView.class);
        assertTrue(allowed.containsAll(emitted.keySet()),
                "map keys not documented in MessageView @Schema record: "
                        + missing(emitted.keySet(), allowed));
    }

    @Test
    void anAgentPageRowsKeysAreSubsetOfMessageView() throws Exception {
        var msg = new Message();
        msg.id = 1L;
        msg.role = "assistant";
        msg.content = "c".repeat(ApiConversationsController.MESSAGE_EXCERPT_CHARS + 1);
        msg.reasoning = "r".repeat(ApiConversationsController.MESSAGE_EXCERPT_CHARS + 1);
        msg.createdAt = Instant.now();

        Map<String, Object> row = invoke("messageToMap",
                new Class<?>[]{Message.class, List.class}, msg, List.of());
        boolean cut = invoke("cutForAgent", new Class<?>[]{Map.class}, row);

        assertTrue(cut);
        var allowed = componentNames(MessageView.class);
        assertTrue(allowed.containsAll(row.keySet()),
                "agent-page keys not documented in MessageView @Schema record: "
                        + missing(row.keySet(), allowed));
    }

    @Test
    void attachmentMapKeysAreSubsetOfMessageAttachmentView() {
        var att = new MessageAttachment();
        att.uuid = "u";
        att.originalFilename = "f.png";
        att.mimeType = "image/png";
        att.sizeBytes = 10L;
        att.kind = "image";
        att.generated = true;
        att.deleted = true;
        att.generationMetadata = "{}";
        att.generationJobId = 5L;

        // JCLAW-1231: the attachment view moved to AttachmentService, where the live SSE
        // frame reads it too — the @Schema record documents both surfaces now.
        List<Map<String, Object>> emitted = AttachmentService.toViews(List.of(att));

        var allowed = componentNames(MessageAttachmentView.class);
        for (var el : emitted) {
            assertTrue(allowed.containsAll(el.keySet()),
                    "attachment keys not documented in MessageAttachmentView @Schema record: "
                            + missing(el.keySet(), allowed));
        }
    }

    @Test
    void conversationMapKeysAreSubsetOfConversationView() throws Exception {
        var agent = new Agent();
        agent.id = 3L;
        agent.name = "agent";
        var parent = new Conversation();
        parent.id = 9L;

        var conv = new Conversation();
        conv.id = 1L;
        conv.agent = agent;
        conv.channelType = "web";
        conv.peerId = "peer";
        conv.createdAt = Instant.now();
        conv.updatedAt = Instant.now();
        conv.messageCount = 4;
        conv.preview = "hello";
        conv.modelProviderOverride = "openrouter";
        conv.modelIdOverride = "gpt-5";
        conv.parentConversation = parent;

        conv.sideInheritedThrough = 40L;

        Map<String, Object> emitted = invoke("conversationToMap",
                new Class<?>[]{Conversation.class, long.class, long.class, long.class, SideConversations.Parent.class,
                        List.class, long.class, int.class, WaitingQuestions.Waiting.class},
                conv, 2L, 9L, 5L, new SideConversations.Parent(9L, "the parent", false), List.of("launch"), 3L, 1,
                new WaitingQuestions.Waiting(2, Instant.parse("2026-12-21T09:00:00Z")));

        assertEquals(2, emitted.get("questionsWaiting"), "the waiting keys are among those checked");
        assertEquals("2026-12-21T09:00:00Z", emitted.get("waitingUntil"));
        var allowed = componentNames(ConversationView.class);
        assertTrue(allowed.containsAll(emitted.keySet()),
                "map keys not documented in ConversationView @Schema record: "
                        + missing(emitted.keySet(), allowed));
    }
}
