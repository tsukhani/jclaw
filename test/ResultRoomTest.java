import agents.ResultRoom;
import llm.LlmProvider;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ProviderConfig;
import llm.TokenUsageEstimator;
import models.Agent;
import models.Conversation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import services.AgentService;
import services.ConfigService;
import services.ConversationService;
import services.SessionCompactor;

import java.util.List;

/**
 * JF-1745: how much room a turn's request has before its tool results are shortened: a share of what lies between the
 * system prompt and tools and the size at which a summary fires.
 */
class ResultRoomTest extends TransactionalUnitTest {

    private static final String MODEL = "gpt-4o"; // OpenAI: its own encoding, so no safety multiplier
    private static final List<ChatMessage> MESSAGES = List.of(ChatMessage.system("You help. ".repeat(500)),
            ChatMessage.user("find it"));
    private static final int FIXED = TokenUsageEstimator.estimateChatRequest(MODEL, MESSAGES, List.of()).fixedTokens();

    private Agent agent;
    private Conversation conversation;

    @BeforeEach
    void setup() {
        agent = AgentService.create("room-agent-" + System.nanoTime(), "room-provider", MODEL);
        conversation = ConversationService.create(agent, "web", "room-peer");
    }

    @AfterEach
    void teardown() {
        ConfigService.delete(ResultRoom.PERCENT_KEY);
        ConfigService.delete(SessionCompactor.TRIGGER_TOKENS_KEY);
    }

    private ResultRoom roomFor(int contextWindow) {
        var provider = LlmProvider.forConfig(new ProviderConfig("room-provider", "http://127.0.0.1:1", "sk-test",
                List.of(new ModelInfo(MODEL, MODEL, contextWindow, 4096, false))));
        return ResultRoom.of(MESSAGES, List.of(), agent, conversation, provider, MODEL);
    }

    @Test
    void aLargeWindowGetsHalfTheRoomBelowTheSummaryTrigger() {
        var room = roomFor(1_000_000);
        assertEquals(FIXED + (150_000 - FIXED) / 2, room.limit());
        assertEquals((150_000 - FIXED) * 15 / 100, room.step());
        assertEquals(0, room.toolTokens());
    }

    @Test
    void aSmallerWindowGetsALowerLimit() {
        int summaryAt = FIXED + (60_000 - FIXED) / 2;
        var room = roomFor(60_000);
        assertEquals(FIXED + (summaryAt - FIXED) / 2, room.limit());
        assertEquals((summaryAt - FIXED) * 15 / 100, room.step());
    }

    @Test
    void theShareIsTheOperators() {
        ConfigService.set(ResultRoom.PERCENT_KEY, "20");
        assertEquals(FIXED + (150_000 - FIXED) / 5, roomFor(1_000_000).limit());
        ConfigService.set(ResultRoom.PERCENT_KEY, "250");
        assertEquals(150_000, roomFor(1_000_000).limit(), "never past the size at which a summary fires");
    }

    @Test
    void thereIsNoRoomWithTheShareOffAnUnknownWindowOrAFixedPartPastTheTrigger() {
        assertNull(roomFor(0));
        ConfigService.set(SessionCompactor.TRIGGER_TOKENS_KEY, String.valueOf(FIXED));
        assertNull(roomFor(1_000_000));
        ConfigService.set(SessionCompactor.TRIGGER_TOKENS_KEY, String.valueOf(FIXED + 2));
        assertEquals(FIXED + 1, roomFor(1_000_000).limit());
        ConfigService.set(ResultRoom.PERCENT_KEY, "0");
        assertNull(roomFor(1_000_000));
    }
}
