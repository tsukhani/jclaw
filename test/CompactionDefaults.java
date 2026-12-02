import services.ConfigService;
import services.ConversationService;
import services.SessionCompactor;

import java.util.List;

/**
 * Puts the keys deciding when and how a chat compacts ({@link #KEYS}) back to the shipped defaults: the token
 * trigger's two halves, the row-limit switch, the history limits the row trigger counts against (JF-154, JF-159), the
 * summary budget past which segments merge and the tool-result length a transcript carries (JF-161), and the kept
 * tail's share and the summary minimum, automatic and {@code /compact}'s (JF-416). The keys are Config-DB state read on
 * every turn, and the JVM's database outlives a class, so a limit one class lowers would compact the chats of the
 * classes its JVM runs after it. Call {@link #reset()} in {@code @BeforeEach} and {@code @AfterEach}.
 */
public final class CompactionDefaults {

    private static final List<String> KEYS = List.of(SessionCompactor.TRIGGER_TOKENS_KEY,
            SessionCompactor.TRIGGER_PERCENT_KEY, SessionCompactor.ON_ROW_LIMIT_KEY, ConversationService.KEY_GLOBAL_MAX,
            ConversationService.KEY_DM_LIMIT, ConversationService.KEY_GROUP_LIMIT, SessionCompactor.SUMMARY_BUDGET_KEY,
            SessionCompactor.SUMMARY_BUDGET_PERCENT_KEY, SessionCompactor.FACTS_BUDGET_PERCENT_KEY,
            SessionCompactor.FACTS_CEILING_PERCENT_KEY,
            SessionCompactor.TOOL_RESULT_CHARS_KEY, SessionCompactor.KEEP_PERCENT_KEY,
            SessionCompactor.MIN_SUMMARY_TOKENS_KEY, SessionCompactor.FORCED_KEEP_PERCENT_KEY,
            SessionCompactor.FORCED_MIN_SUMMARY_TOKENS_KEY, SessionCompactor.VERBATIM_USER_TOKENS_KEY,
            SessionCompactor.CHECK_SUMMARY_KEY);

    private CompactionDefaults() {}

    /** Delete the keys, so each reads its shipped default. */
    public static void reset() {
        for (var key : KEYS) ConfigService.delete(key);
    }
}
