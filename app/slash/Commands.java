package slash;

import agents.CompactionGate;
import agents.ContextWindowManager;
import agents.DangerousActionGate;
import agents.PromptAnchor;
import agents.SideConversations;
import agents.SideQuestion;
import agents.SummaryModels;
import agents.SystemPromptAssembler;
import channels.QuotedReply;
import channels.TelegramModelKeyboard;
import channels.TelegramModelSelector;
import com.google.gson.JsonParser;
import com.google.gson.annotations.SerializedName;
import llm.LlmTypes.ModelInfo;
import llm.ProviderRegistry;
import llm.TokenUsageEstimator;
import llm.routing.ModelRouter;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import models.EventLog;
import models.Message;
import models.Prompt;
import models.SubagentRun;
import org.jspecify.annotations.Nullable;
import services.CompactionProgress;
import services.ConversationDeletedException;
import services.ConversationQueue;
import services.ConversationService;
import services.ConversationTurnStream;
import services.EventLogger;
import services.ModelOverrideResolver;
import services.SessionCompactor;
import services.SideThreads;
import services.SubagentRegistry;
import services.Tx;
import services.WorkspaceFiles;
import utils.AppClock;
import utils.ErrorTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Chat slash-command registry and dispatcher (JCLAW-26).
 *
 * <p>Commands are parsed at the channel entry points (web SSE, web sync,
 * Telegram streaming, generic channel) BEFORE the LLM round fires. A
 * recognized command short-circuits the turn: the caller persists a canned
 * assistant response, optionally mutates conversation state, and returns
 * without starting a turn in it. Only /compact, /btw and /side, which starts
 * one beside it, call a model. Unknown slash-prefixed input falls through
 * as normal user text — no hard rejection.
 *
 * <p>The "do nothing if not mine" contract is important: slash literals
 * like {@code /start} (Telegram bot-open auto-message) MUST pass through
 * to the LLM unless a future ticket handles them here explicitly.
 *
 * <h2>Persistence model</h2>
 * The user's slash text is <b>not</b> persisted as a message — it's a
 * control signal, not conversation content. The bot's canned response IS
 * persisted as an assistant message in the target conversation so history
 * reload shows the acknowledgment, unless {@link Result#saved} says not:
 * /btw's side answer never is, so no later turn sees it.
 *
 * <h2>/reset ordering</h2>
 * /reset's acknowledgment is never persisted, so it stays out of the next LLM
 * context window.
 */
public final class Commands {

    // Event-log category for all entries emitted by the slash dispatcher.
    private static final String EVENT_CATEGORY_SLASH = "SLASH_COMMAND";

    // Suffix appended to log messages when a conversation id is in scope; the
    // call sites concatenate ` for conversation ` + current.id to keep grep-able.
    private static final String FOR_CONVERSATION_SUFFIX = " for conversation ";
    private static final String IN_A_NEW_CONVERSATION = " in a New conversation";
    private static final String CONVERSATION_OVERRIDE = "Conversation override active";
    private static final String PICKED_FOR_NEW_CONVERSATION = "Picked for this New conversation";

    // Capability-display tokens used in the /model output and reused across vision/audio/thinking.
    private static final String CAP_SUPPORTED = "supported";
    private static final String CAP_NOT_SUPPORTED = "not supported";

    // Trailing-token line suffix in the /usage response — each line ends "<n> tokens\n".
    private static final String TOKENS_LINE_SUFFIX = " tokens\n";

    // Common error responses from the /subagent subcommand parser.
    private static final String MISSING_RUN_ID_MSG = "Missing run id.";
    private static final String NOT_FOUND_SUFFIX = " not found.";

    // Reply to an owner-only command invoked by a turn the channel could not attribute to the owner.
    private static final String NOT_OWNER_MSG = "Only the operator can use this command.";

    public static final String INTERRUPT_ON_TELEGRAM = interruptOn("/");
    public static final String INTERRUPT_OFF_TELEGRAM = interruptOff("/");
    /** Slack takes the commands with a {@code !} prefix (JCLAW-349), so its replies name them so. */
    public static final String INTERRUPT_ON_SLACK = interruptOn("!");
    public static final String INTERRUPT_OFF_SLACK = interruptOff("!");
    public static final String INTERRUPT_ON_WEB = "Always interrupt is on for this conversation: each message you send stops "
            + "the running reply and runs next. /interrupt off turns it off.";
    public static final String INTERRUPT_OFF_WEB = "Always interrupt is off for this conversation: a message you send waits "
            + "for the running reply. /interrupt on turns it on.";
    public static final String INTERRUPT_NOT_HERE = "/interrupt is for Telegram, Slack and web chat. Here a new message "
            + "waits for the reply; /stop cuts in.";

    /** WhatsApp's own pair: the connection's setting, which no command changes (JF-1823). */
    public static final String INTERRUPT_ON_WHATSAPP = "Interrupt is on: a new message of yours stops the reply to your "
            + "last one, and both are answered together. This is set on the WhatsApp connection, not in the chat.";
    public static final String INTERRUPT_OFF_WHATSAPP = "Interrupt is off: a new message waits until the reply is done; "
            + "/stop cuts in. This is set on the WhatsApp connection, not in the chat.";

    private static String interruptOn(String prefix) {
        return "Interrupt is on: a new message of yours stops the reply to your last one, which is deleted, and both "
                + "are answered together. " + prefix + "interrupt off makes new messages wait instead.";
    }

    private static String interruptOff(String prefix) {
        return "Interrupt is off: a new message waits until the reply is done. " + prefix
                + "interrupt on lets it stop the reply instead.";
    }

    private Commands() {}

    /**
     * Recognized commands. Unknown slash-prefixed input returns empty
     * Optional from {@link #parse}.
     *
     * <p>The {@code shortDescription} is the string shown in Telegram's
     * native autocomplete dropdown when the user types {@code /}
     * (JCLAW-99). Keep them short — Telegram truncates long descriptions.
     */
    public enum Command {
        NEW("/new", "Start a fresh conversation"),
        RESET("/reset", "Clear the LLM's memory for this conversation"),
        COMPACT("/compact", "Summarize older turns to free context"),
        HELP("/help", "Show available commands"),
        MODEL("/model", "Show current model and its capabilities"),
        THINK("/think", "Set reasoning effort for this conversation"),
        USAGE("/usage", "Show context usage for this conversation"),
        STOP("/stop", "Stop the current reply"),
        QUEUE("/queue", "Show or clear your waiting messages"),
        INTERRUPT("/interrupt", "Show or set whether a new message stops the reply"),
        BTW("/btw", "Ask a side question without interrupting the reply"),
        SIDE("/side", "Start a side conversation in web chat"),
        SUBAGENT("/subagent", "Inspect, kill, or read transcripts of subagent runs"),
        // Deliberately channel-neutral: the web composer inserts the text for
        // editing, every other channel replies with it to copy — a bot cannot
        // prefill a message box on Telegram or Slack (JCLAW-1073).
        PROMPT("/prompt", "Use a saved prompt from your library"),
        HISTORY("/history", "Find a message you sent in this conversation, in web chat");

        public final String literal;
        public final String shortDescription;
        Command(String literal, String shortDescription) {
            this.literal = literal;
            this.shortDescription = shortDescription;
        }

        /** Name without the leading slash — the form Telegram's BotCommand expects. */
        public String bareName() { return literal.substring(1); }
    }

    /** Canned response text for {@link Command#HELP}. */
    public static final String HELP_TEXT = """
            Available commands:
            • /new — start a fresh conversation (creates a new thread)
            • /reset — clear the LLM's memory for this conversation (keeps the thread)
            • /compact — summarize older turns to free context (optional: /compact focus-hint)
            • /help — show this message
            • /model — show current model and its capabilities (/model NAME switches this conversation)
            • /think — reasoning effort for this conversation (/think off, /think level, /think reset)
            • /usage — show context usage for this conversation
            • /stop — interrupt the current generation (in a group, only a reply to your own message)
            • /queue — show the waiting messages (/queue clear drops them; in a group, only your own)
            • /interrupt — whether a new message of yours stops the reply and runs next (/interrupt on, /interrupt off; on WhatsApp the connection's settings decide)
            • /btw — ask a side question; the answer is not saved to the conversation (/btw your-question)
            • /side — start a side conversation beside this one, in web chat (/side your-prompt)
            • /subagent — inspect, kill, or read transcripts (list, info ID, log ID, kill ID, history ID)
            • /prompt — use a saved prompt from your library (/prompt search-words)
            • /history — find a message you sent in this conversation, in web chat (/history search-words)""";

    /**
     * Canned response for {@link Command#NEW}. The leading {@code >} line
     * becomes an HTML {@code <blockquote>} via {@code TelegramMarkdownFormatter},
     * which Telegram renders with a colored vertical bar on the left edge —
     * a native, unmistakable session-boundary marker. Web chat renders the
     * same markdown with its own blockquote styling, so the visual cue
     * works across both channels without channel-specific content.
     */
    public static final String NEW_TEXT = """
            > New Conversation

            What would you like to discuss?""";

    /** Canned response for {@link Command#RESET}. See {@link #NEW_TEXT} for the blockquote rationale. */
    public static final String RESET_TEXT = """
            > Context Cleared

            I no longer remember our earlier exchange in this conversation.""";

    private static final String NO_SUBAGENT_RUNS = "No subagent runs in this conversation.";

    public static final String HISTORY_WEB_ONLY = "`/history` works in web chat. Type it in the message box there to "
            + "find a message you sent in that conversation.";

    /** {@code /stop}'s reply when the conversation runs no turn. */
    public static final String NOTHING_TO_STOP = "Nothing to stop.";

    /** Heads a {@code /btw} answer, so a channel's reader can tell it from the conversation's replies. */
    public static final String SIDE_ANSWER_LABEL = "> Side answer\n\n";

    public static final String BTW_USAGE = "Put the question after the command, for example `/btw what are you working on?`. "
            + "It is answered without stopping the reply, and nothing is saved to the conversation.";

    public static final String BTW_NO_CONVERSATION = "Send a message first: `/btw` asks about a conversation, and this one has "
            + "none yet.";

    /** {@code /queue}'s reply when no message waits. */
    private static final String NOTHING_WAITING = "Nothing is waiting.";

    // Names no one: a member must not learn whose message the running reply answers.
    private static final String STOP_ONLY_YOUR_OWN_IN_GROUPS =
            "In group chats, you can only stop a reply to your own message.";

    /** Longest excerpt of a waiting message {@code /queue} shows, in characters. */
    private static final int QUEUE_EXCERPT_CHARS = 80;

    /** A reply and whether it was saved as the conversation's assistant row. */
    private record Canned(String text, boolean saved) {}

    /**
     * Outcome of handling a slash command.
     *
     * @param conversation  the (possibly new) Conversation the command
     *                      ran against — slash commands like {@code /new}
     *                      open a fresh Conversation, so the caller
     *                      must use this rather than the request's
     *                      original conversation
     * @param responseText  user-visible reply text (markdown) the
     *                      transport should render
     * @param command       which {@link Command} the input parsed as
     * @param saved         whether {@code responseText} was also saved as the conversation's assistant row, which
     *                      the chat page may then pair with the reply it shows (JF-202)
     * @param pick          the model or thinking pick a command typed in an empty New conversation answered with,
     *                      for the page to hold as that conversation's pick ({@link #executeInNewChat}); null otherwise
     * @param sideAnswer    the exchange a {@code /btw} added to the conversation's side thread; null otherwise
     * @param sideFailure   the template a {@code /btw} whose model call failed rendered its reply from; null otherwise
     * @param side          the side conversation a {@code /side} started; null otherwise
     */
    public record Result(@Nullable Conversation conversation, String responseText, Command command, boolean saved,
                         @Nullable Pick pick, @Nullable CompactionOutcome compaction,
                         SideThreads.@Nullable Exchange sideAnswer, @Nullable ErrorTemplate sideFailure,
                         SideConversations.@Nullable Started side) {
        public Result(@Nullable Conversation conversation, String responseText, Command command, boolean saved,
                      @Nullable Pick pick, @Nullable CompactionOutcome compaction,
                      SideThreads.@Nullable Exchange sideAnswer, @Nullable ErrorTemplate sideFailure) {
            this(conversation, responseText, command, saved, pick, compaction, sideAnswer, sideFailure, null);
        }

        public Result(@Nullable Conversation conversation, String responseText, Command command, boolean saved,
                      @Nullable Pick pick, @Nullable CompactionOutcome compaction) {
            this(conversation, responseText, command, saved, pick, compaction, null, null);
        }

        public Result(@Nullable Conversation conversation, String responseText, Command command, boolean saved,
                      @Nullable Pick pick) {
            this(conversation, responseText, command, saved, pick, null, null, null);
        }

        public Result(@Nullable Conversation conversation, String responseText, Command command, boolean saved) {
            this(conversation, responseText, command, saved, null, null, null, null);
        }

        /** A reply delivered but not saved. */
        public Result(@Nullable Conversation conversation, String responseText, Command command) {
            this(conversation, responseText, command, false, null, null, null, null);
        }
    }

    /**
     * What a {@code /compact} that stored a summary did to the prompt, for the web chat's card: its tokens before and
     * after in the provider's units, as the chat's meter counts them, counted from the last reply's provider count
     * when the compaction trigger can count from it and estimated otherwise.
     */
    public record CompactionOutcome(int tokensBefore, int tokensAfter, long ms) {
    }

    /**
     * A pick for the chat page to hold for an empty New conversation until its first message carries it, as its
     * model picker and Think pill hold one. {@code of} names what it sets; with that value null it clears the one
     * held, so the agent's default applies. Flat on the wire, as the page's {@code CommandPick} reads it, so it
     * repeats {@link Picks}'s fields rather than holding one.
     */
    public record Pick(Of of, @Nullable String modelProvider, @Nullable String modelId,
                       @Nullable String thinkingMode) {
        public enum Of {
            @SerializedName("model") MODEL,
            @SerializedName("thinking") THINKING
        }

        static Pick model(@Nullable String provider, @Nullable String modelId) {
            return new Pick(Of.MODEL, provider, modelId, null);
        }

        static Pick thinking(@Nullable String mode) {
            return new Pick(Of.THINKING, null, null, mode);
        }
    }

    /**
     * The model and thinking picks an empty New conversation holds, which its first message, or a command typed
     * there, carries: the model's pair or neither, and a thinking level or none.
     */
    public record Picks(@Nullable String modelProvider, @Nullable String modelId, @Nullable String thinkingMode) {
        public static final Picks NONE = new Picks(null, null, null);

        /** The conversation these picks will make, never saved, for the replies that describe one. */
        Conversation asConversation() {
            var picked = new Conversation();
            picked.modelProviderOverride = modelProvider;
            picked.modelIdOverride = modelId;
            picked.thinkingModeOverride = thinkingMode;
            return picked;
        }

        /** A web conversation with {@code peerId}, created carrying these picks as its overrides. Caller owns the tx. */
        public Conversation create(Agent agent, String peerId) {
            var conversation = ConversationService.create(agent, ChannelType.WEB.value, peerId);
            if (modelProvider != null) ConversationService.setModelOverride(conversation, modelProvider, modelId);
            if (thinkingMode != null) ConversationService.setThinkingOverride(conversation, thinkingMode);
            return conversation;
        }
    }

    /**
     * Parse the first token of {@code text} as a recognized command.
     * Case-insensitive. Leading/trailing whitespace ignored. Anything
     * after the command (e.g. {@code "/help foo bar"}) is discarded —
     * {@link #extractArgs} reads them.
     */
    public static Optional<Command> parse(String text) {
        if (text == null) return Optional.empty();
        var trimmed = text.strip();
        if (!trimmed.startsWith("/")) return Optional.empty();
        var firstSpace = indexOfWhitespace(trimmed);
        var head = firstSpace < 0 ? trimmed : trimmed.substring(0, firstSpace);
        var name = stripBotSuffix(head);
        return Arrays.stream(Command.values()).filter(cmd -> cmd.literal.equalsIgnoreCase(name)).findFirst();
    }

    /**
     * JCLAW-367: Telegram addresses a bot in a group as {@code /cmd@botname}.
     * Strip the trailing {@code @<botusername>} from a command token so the
     * enum match sees the bare {@code /cmd}. A token without an {@code @}
     * suffix is returned unchanged; the {@code @} is only stripped from a
     * leading-slash command token, never from arguments (those aren't passed
     * here — {@code head} is the first whitespace-delimited token).
     */
    private static String stripBotSuffix(String head) {
        if (!head.startsWith("/")) return head;
        int at = head.indexOf('@');
        return at < 0 ? head : head.substring(0, at);
    }

    private static int indexOfWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) return i;
        }
        return -1;
    }

    /**
     * Convenience: {@link #parse} + {@link #execute}. Returns empty when
     * the text is not a recognized slash command (including unknown
     * slash-prefixed input) — caller should proceed with the normal LLM
     * flow in that case.
     *
     * @param current may be null only for channels that haven't resolved a
     *                conversation yet; {@code /reset} and {@code /help}
     *                will be treated as no-ops in that case.
     */
    public static Optional<Result> handle(String text, Agent agent, String channelType,
                                           String peerId, @Nullable Conversation current) {
        return parse(text).map(cmd -> execute(cmd, agent, channelType, peerId, current, extractArgs(text)));
    }

    /**
     * Extract the argument portion of a slash-command text — everything after
     * the first whitespace. Returns null when the command has no arguments.
     * {@code /model openrouter/gpt-5} yields {@code "openrouter/gpt-5"};
     * {@code /model} yields null.
     *
     * <p>Public so callers that already {@link #parse} can thread the raw
     * user text through the args-carrying {@link #execute} overload
     * without re-running the parser.
     */
    public static @Nullable String extractArgs(String text) {
        if (text == null) return null;
        var trimmed = text.strip();
        var firstSpace = indexOfWhitespace(trimmed);
        if (firstSpace < 0) return null;
        var rest = trimmed.substring(firstSpace + 1).strip();
        return rest.isEmpty() ? null : rest;
    }

    /**
     * JCLAW-349: Slack reserves {@code /}-prefixed input for native slash commands,
     * which Slack refuses to deliver inside a thread — and the Assistant pane is a
     * thread, so {@code /reset} can never reach the bot there. On Slack the lifecycle
     * commands are therefore typed with a {@code !} prefix in an ordinary message,
     * which Slack delivers normally. Rewrite a leading {@code !<known-command>} to
     * its canonical {@code /<command>} form so the shared interception
     * ({@link #parse}/{@link #execute}) handles it unchanged — args survive
     * ({@code !model x/y} → {@code /model x/y}). Anything else — a bare {@code !}, an
     * unknown {@code !foo}, or non-{@code !} text — is returned verbatim so it flows
     * to the LLM as normal content.
     */
    public static String rewriteBangCommand(String text) {
        if (text == null || text.length() < 2 || text.charAt(0) != '!') return text;
        var candidate = "/" + text.substring(1);
        return parse(candidate).isPresent() ? candidate : text;
    }

    /**
     * True when {@code text}'s first token is {@code /start} (case-insensitive).
     *
     * <p>{@code /start} is deliberately NOT a {@link Command}: on Telegram it
     * must fall through to the LLM once a conversation exists, so it can't go
     * through the always-short-circuiting {@link #execute} path. The channel
     * entry point checks this and runs the {@link #startIntroPrompt} turn on a
     * fresh conversation.
     */
    public static boolean isStart(String text) {
        if (text == null) return false;
        var trimmed = text.strip();
        var firstSpace = indexOfWhitespace(trimmed);
        var head = firstSpace < 0 ? trimmed : trimmed.substring(0, firstSpace);
        // JCLAW-367: tolerate the Telegram group form /start@botname.
        head = stripBotSuffix(head);
        return "/start".equalsIgnoreCase(head);
    }

    /** Execute a previously-parsed command. See class javadoc for side effects. */
    public static Result execute(Command cmd, Agent agent, String channelType,
                                  String peerId, @Nullable Conversation current) {
        return execute(cmd, agent, channelType, peerId, current, null);
    }

    /**
     * Argument-aware execute overload (JCLAW-108). {@code args} is the text
     * following the command literal with leading/trailing whitespace stripped;
     * null or empty when none. {@code /model}, {@code /think}, {@code /compact},
     * {@code /subagent} and {@code /prompt} consume it.
     *
     * <p>Treats the turn as owner-initiated; a channel that can carry a guest calls the
     * {@code ownerInitiated} overload instead.
     */
    public static Result execute(Command cmd, Agent agent, String channelType,
                                  String peerId, @Nullable Conversation current, @Nullable String args) {
        return execute(cmd, agent, channelType, peerId, current, args, true);
    }

    /**
     * JCLAW-1228: owner-gated execute. {@code ownerInitiated} is false whenever the channel
     * could not attribute the turn to the binding owner — a guest in a Telegram group, a
     * WhatsApp sender other than a WhatsApp-Web binding's owner number, or a user of an owner-less Slack binding.
     * Owner-only commands are refused for such a turn; every other command runs unchanged.
     */
    public static Result execute(Command cmd, Agent agent, String channelType, String peerId,
                                  @Nullable Conversation current, @Nullable String args,
                                  boolean ownerInitiated) {
        return execute(cmd, agent, channelType, peerId, current, args, ownerInitiated, null);
    }

    /**
     * {@link #execute(Command, Agent, String, String, Conversation, String, boolean)} for a command typed in Chat, whose
     * {@code /stop} names {@code stopTurn}, the turn the page shows: it stops that turn only while it still runs, and
     * answers {@link #NOTHING_TO_STOP} once it has ended (JF-226). Null stops whatever runs; every other command
     * ignores it.
     */
    @SuppressWarnings("java:S107") // execute's call surface plus the turn a /stop names
    public static Result execute(Command cmd, Agent agent, String channelType, String peerId,
                                  @Nullable Conversation current, @Nullable String args,
                                  boolean ownerInitiated, @Nullable Long stopTurn) {
        if (refuses(cmd, args, channelType, peerId, ownerInitiated)) {
            EventLogger.warn(EVENT_CATEGORY_SLASH, Agent.nameOf(agent), channelType,
                    "Refused %s from a non-owner turn on peer=%s".formatted(cmd.literal, peerId));
            // Not persisted: a guest's refused command must not write into the owner's transcript.
            return new Result(current, NOT_OWNER_MSG, cmd);
        }
        return switch (cmd) {
            case NEW -> executeNew(agent, channelType, peerId, current);
            case RESET -> executeReset(agent, channelType, current);
            case COMPACT -> executeCompact(agent, channelType, current, args);
            case HELP -> executeHelp(agent, channelType, current);
            case MODEL -> executeModel(agent, channelType, current, args);
            case THINK -> executeThink(agent, channelType, current, args);
            case USAGE -> executeUsage(agent, channelType, current);
            case STOP -> executeStop(agent, channelType, current, stopTurn, memberInGroup(channelType, peerId, ownerInitiated));
            case QUEUE -> executeQueue(agent, channelType, peerId, current, args);
            case INTERRUPT -> executeInterrupt(agent, channelType, current, args);
            case BTW -> executeBtw(agent, channelType, current, args);
            case SIDE -> executeSide(agent, channelType, peerId, current, args);
            case SUBAGENT -> executeSubagent(agent, channelType, current, args);
            case PROMPT -> executePrompt(agent, channelType, current, args);
            // Chat's message box answers /history itself, with a list to pick from, so only another channel gets here.
            case HISTORY -> new Result(current, HISTORY_WEB_ONLY, cmd);
        };
    }

    /**
     * A command typed in the chat page's empty New conversation, which has no conversation yet (JF-202): it acts on
     * that conversation, never on another one, so it runs with none and creates none, {@code /new} aside. {@code
     * /model <provider>/<id>} and {@code /think <level>} are checked as the picker checks a pick, and their {@code
     * reset} forms clear one; each answers with its {@link Result#pick} and writes nothing. Bare {@code /model},
     * {@code /model status} and {@code /think} describe the model and thinking {@code held} would give it.
     *
     * <p>Only for a web chat message that names no conversation. {@code ownerInitiated} is whether its sender is the
     * operator, as {@link #execute} takes it; the chat page's routes sit behind AuthCheck, so theirs pass true.
     */
    public static Result executeInNewChat(Command cmd, Agent agent, String peerId, @Nullable String args, Picks held,
                                          boolean ownerInitiated) {
        boolean picks = cmd == Command.MODEL || cmd == Command.THINK;
        if (!picks || (!ownerInitiated && ownerOnly(cmd, args))) {
            return execute(cmd, agent, ChannelType.WEB.value, peerId, null, args, ownerInitiated);
        }
        var form = args == null ? "" : args.strip();
        boolean describes = form.isEmpty() || cmd == Command.MODEL && form.equalsIgnoreCase("status");
        if (describes) {
            var text = Tx.run(() -> cmd == Command.MODEL
                    ? buildModelResponse(agent, ChannelType.WEB.value, held.asConversation(), PICKED_FOR_NEW_CONVERSATION)
                    : buildThinkResponse(agent, held.asConversation(), PICKED_FOR_NEW_CONVERSATION));
            logInNewConversation(agent, cmd, form);
            return new Result(null, text, cmd);
        }
        if (form.equalsIgnoreCase("reset")) {
            logInNewConversation(agent, cmd, form);
            return cmd == Command.MODEL ? clearModelPick(agent, held) : clearThinkingPick(agent, held);
        }
        if (cmd == Command.MODEL) return pickModel(agent, form);
        boolean modelHeld = held.modelProvider() != null;
        return pickThinking(agent, form.toLowerCase(Locale.ROOT),
                modelHeld ? held.modelProvider() : agent.modelProvider, modelHeld ? held.modelId() : agent.modelId);
    }

    private static void logInNewConversation(Agent agent, Command cmd, String form) {
        EventLogger.info(EVENT_CATEGORY_SLASH, agent.name, ChannelType.WEB.value,
                cmd.literal + (form.isEmpty() ? "" : " " + form) + IN_A_NEW_CONVERSATION);
    }

    private static Result pickModel(Agent agent, String args) {
        var result = switch (Tx.run(() -> chooseModel(ChannelType.WEB.value, args))) {
            case RefusedModel(var why) -> new Result(null, why, Command.MODEL);
            case ChosenModel(var provider, var modelId, _) -> new Result(null,
                    "This New conversation will use `" + provider + "/" + modelId + "`.\nAgent default ("
                            + agent.modelProvider + "/" + agent.modelId + ") is unchanged.",
                    Command.MODEL, false, Pick.model(provider, modelId));
        };
        logInNewConversation(agent, Command.MODEL, args);
        return result;
    }

    private static Result pickThinking(Agent agent, String mode, @Nullable String provider, @Nullable String modelId) {
        var rejection = Tx.run(() -> ConversationService.thinkingOverrideRejection(provider, modelId, mode));
        logInNewConversation(agent, Command.THINK, mode);
        if (rejection != null) {
            return new Result(null, rejection + " Use `/think off` or `/think <level>`; `/model` lists the levels.",
                    Command.THINK);
        }
        var what = Conversation.THINKING_OFF.equals(mode)
                ? "Thinking is off for this New conversation."
                : "Thinking effort for this New conversation is `" + mode + "`.";
        return new Result(null, what + "\nAgent default (" + describeAgentThinking(agent) + ") is unchanged.",
                Command.THINK, false, Pick.thinking(mode));
    }

    private static Result clearModelPick(Agent agent, Picks held) {
        var agentDefault = "The agent default (" + agent.modelProvider + "/" + agent.modelId + ") applies.";
        var text = held.modelProvider() != null
                ? "Cleared the model picked for this New conversation. " + agentDefault
                : "This New conversation has no model picked. " + agentDefault;
        return new Result(null, text, Command.MODEL, false, Pick.model(null, null));
    }

    private static Result clearThinkingPick(Agent agent, Picks held) {
        var agentDefault = "The agent default (" + describeAgentThinking(agent) + ") applies.";
        var text = held.thinkingMode() != null
                ? "Cleared the thinking level picked for this New conversation. " + agentDefault
                : "This New conversation has no thinking level picked. " + agentDefault;
        return new Result(null, text, Command.THINK, false, Pick.thinking(null));
    }

    /**
     * Whether {@link #execute} answers {@code cmd} with only {@link #NOT_OWNER_MSG}: an owner-only command on a turn the
     * channel could not attribute to the owner.
     */
    public static boolean refuses(Command cmd, @Nullable String args, String channelType, String peerId,
                                  boolean ownerInitiated) {
        return !ownerInitiated && (ownerOnly(cmd, args) || ownerOnlyInTelegramOrWhatsAppGroup(cmd, channelType, peerId));
    }

    /** {@code /subagent} reaches every run on the instance, {@code /prompt} returns the
     *  operator's library, {@code /btw} spends a model call over the conversation (JF-213) and {@code /side} a turn
     *  with its tools over a copy of it (JF-233); of the
     *  {@code /model} forms only the writes (NAME, reset) qualify — bare and {@code status} just read. Of
     *  {@code /interrupt}'s, the on and off that set it for the whole chat, a group's every member included (JF-1399). */
    private static boolean ownerOnly(Command cmd, @Nullable String args) {
        return switch (cmd) {
            case SUBAGENT, PROMPT, BTW, SIDE -> true;
            case MODEL -> args != null && !args.isBlank() && !args.equalsIgnoreCase("status");
            case INTERRUPT -> args != null && !args.isBlank();
            case NEW, RESET, COMPACT, HELP, THINK, USAGE, STOP, QUEUE, HISTORY -> false;
        };
    }

    /**
     * Commands that reshape the group's one shared conversation: a Telegram or WhatsApp group member who is not the
     * owner is refused them, as they could never run there before commands parsed in those groups (JF-237). A Slack
     * channel has always run them for every member and keeps doing so.
     */
    private static boolean ownerOnlyInTelegramOrWhatsAppGroup(Command cmd, String channelType, String peerId) {
        return switch (cmd) {
            case NEW, RESET, COMPACT, THINK -> (ChannelType.TELEGRAM.value.equals(channelType)
                    || ChannelType.WHATSAPP.value.equals(channelType)) && isGroupChat(channelType, peerId);
            case HELP, USAGE, MODEL, STOP, QUEUE, INTERRUPT, BTW, SIDE, SUBAGENT, PROMPT, HISTORY -> false;
        };
    }

    /** {@code /new}, whose conversation keeps the chat's {@code /interrupt} choice, so it never turns back on unasked. */
    private static Result executeNew(Agent agent, String channelType, String peerId, @Nullable Conversation current) {
        var result = greetNew(agent, channelType, peerId, () -> ConversationService.create(agent, channelType, peerId));
        var choice = current == null ? null : current.newMessageInterrupts;
        var created = result.conversation();
        if (choice != null && created != null) ConversationService.setNewMessageInterrupts(created.id, choice);
        return result;
    }

    /**
     * {@code /new} typed in the chat page's empty New conversation that holds {@code picks} (JF-202): its conversation,
     * carrying them, and its greeting there, committed together. The caller has checked the picks.
     */
    public static Result executeNewWith(Agent agent, String peerId, Picks picks) {
        return greetNew(agent, ChannelType.WEB.value, peerId, () -> picks.create(agent, peerId));
    }

    private static Result greetNew(Agent agent, String channelType, String peerId, Supplier<Conversation> conversation) {
        var newConv = Tx.run(() -> {
            var conv = conversation.get();
            ConversationService.appendAssistantMessage(conv, NEW_TEXT, null);
            return conv;
        });
        EventLogger.info(EVENT_CATEGORY_SLASH, Agent.nameOf(agent), channelType,
                "/new → new conversation %d for peer=%s".formatted(newConv.id, peerId));
        return new Result(newConv, NEW_TEXT, Command.NEW, true);
    }

    /**
     * The synthetic instruction that drives the {@code /start} self-introduction
     * (JCLAW-430). Sent to the LLM in place of the bare {@code /start} so the
     * agent introduces itself in its own voice — its identity/persona comes from
     * its md-file system prompt, already assembled — and lists the slash commands
     * (supplied here so they're always accurate). ChannelInboundDispatcher's /start
     * path runs it as a normal streaming turn on a fresh conversation.
     */
    public static String startIntroPrompt() {
        return """
                A new user just opened a chat with you by sending /start. Introduce \
                yourself in your own voice: briefly say who you are and what you can \
                help them with, drawing on your identity and instructions. Then list \
                the slash commands they can use:
                • /new — start a fresh conversation
                • /reset — clear your memory for this chat
                • /compact — summarize older turns to free up context
                • /help — show the command list
                • /model — show the current model
                • /think — set reasoning effort for this chat
                • /usage — show context usage for this chat
                • /stop — interrupt a response in progress
                • /queue — show or clear the messages waiting for a reply
                • /btw — ask a side question without interrupting a reply
                • /side — start a side conversation, in web chat
                • /subagent — inspect, kill, or read subagent transcripts
                • /prompt — use a saved prompt from your library
                Keep it concise and friendly.""";
    }

    private static Result executeReset(Agent agent, String channelType, @Nullable Conversation current) {
        if (current == null) {
            var fallback = "Nothing to reset yet. Send a message first.";
            EventLogger.warn(EVENT_CATEGORY_SLASH, Agent.nameOf(agent), channelType,
                    "/reset with no current conversation");
            return new Result(null, fallback, Command.RESET);
        }
        final Long convId = current.id;
        var updated = Tx.run(() -> {
            // Locked before it is stamped, so no summary stored while this waits for the row is dated after the reset.
            var conv = ConversationService.findByIdForUpdate(convId);
            if (conv == null) return null;
            // The ack text is delivered to the user by the caller (via SSE
            // complete frame on web, sink.seal on Telegram) but NOT persisted
            // as a Message row. /reset is a control signal; storing it as
            // content created a timing-sensitive filter rule (the ack's
            // createdAt had to align with contextSince across JDBC driver
            // rounding) that flaked on lower-resolution Linux clocks.
            // Keeping it transient sidesteps the problem entirely — the
            // event_log entry below is the durable record of the reset.
            conv.contextSince = AppClock.now();
            conv.checklist = null;
            conv.checklistUpdatedAt = null;
            conv.save();
            return conv;
        });
        // The thread's answers came from the context /reset just cleared, so the next /btw must not see them either.
        SideThreads.forget(List.of(convId));
        EventLogger.info(EVENT_CATEGORY_SLASH, Agent.nameOf(agent), channelType,
                "/reset for conversation %d".formatted(convId));
        return new Result(updated != null ? updated : current, RESET_TEXT, Command.RESET);
    }

    /**
     * {@code /btw <question>} — answer a side question about the conversation without touching it (JF-213): no row is
     * written, the queue and a running turn are left alone, and the exchange joins the conversation's side thread
     * ({@link SideThreads}). The reply carries {@link #SIDE_ANSWER_LABEL}, which a channel shows it under; the web
     * page reads the bare exchange from {@link Result#sideAnswer}.
     */
    private static Result executeBtw(Agent agent, String channelType, @Nullable Conversation current,
                                     @Nullable String question) {
        if (agent.serviceAgent) return new Result(current, SideConversations.SERVICE_AGENT, Command.BTW);
        if (question == null || question.isBlank()) return new Result(current, BTW_USAGE, Command.BTW);
        if (current == null) return new Result(null, BTW_NO_CONVERSATION, Command.BTW);
        var outcome = SideQuestion.ask(agent, current.id, question, channelType);
        EventLogger.info(EVENT_CATEGORY_SLASH, Agent.nameOf(agent), channelType, "/btw" + FOR_CONVERSATION_SUFFIX
                + current.id + (outcome instanceof SideQuestion.Answered ? "" : ", not answered"));
        return switch (outcome) {
            case SideQuestion.Answered(var exchange) -> new Result(current, SIDE_ANSWER_LABEL + exchange.answer(),
                    Command.BTW, false, null, null, exchange, null);
            case SideQuestion.Unanswered(var reply, var failure) -> new Result(current, reply, Command.BTW, false,
                    null, null, null, failure);
        };
    }

    /**
     * {@code /side <prompt>} — start a side conversation of {@code current} answering the prompt (JF-233), which
     * {@link SideConversations} runs beside it; nothing is saved here. Web chat's alone: elsewhere it says so (M1 D24).
     */
    private static Result executeSide(Agent agent, String channelType, String peerId, @Nullable Conversation current,
                                      @Nullable String prompt) {
        if (agent.serviceAgent) return new Result(current, SideConversations.SERVICE_AGENT, Command.SIDE);
        if (!ChannelType.WEB.value.equals(channelType)) return new Result(current, SideConversations.WEB_ONLY, Command.SIDE);
        if (prompt == null || prompt.isBlank()) return new Result(current, SideConversations.USAGE, Command.SIDE);
        if (current == null) return new Result(null, SideConversations.NO_CONVERSATION, Command.SIDE);
        if (!ChannelType.WEB.value.equals(current.channelType)) {
            return new Result(current, SideConversations.NOT_CHATS_OWN, Command.SIDE);
        }
        SideConversations.Started started;
        try {
            started = SideConversations.start(agent, current, prompt.strip(), peerId);
        } catch (WorkspaceFiles.WorkspaceRefusedException e) {
            return new Result(current, "The side conversation did not start: " + e.getMessage() + ".", Command.SIDE);
        }
        if (started == null) return new Result(current, SideConversations.GONE, Command.SIDE);
        return new Result(current, started.running() ? SideConversations.STARTED : SideConversations.NOT_STARTED,
                Command.SIDE, false, null, null, null, null, started);
    }

    /**
     * {@code /stop} — the chat's Stop button (JF-202): typed in Chat, it tells the person on a channel conversation, as
     * the button does; sent on the channel, its own "Stopped." is their answer, so the stop adds none (JF-197b). On a
     * conversation the button does not apply to ({@link ConversationQueue#operatorStoppable}), an app's, whose turn
     * stays unstoppable, it stops nothing and says so.
     *
     * <p>Like {@code /reset}, the ack is delivered via the channel transport
     * (SSE complete frame on web, sink.seal on Telegram) but NOT persisted
     * as a Message row — {@code /stop} is a control signal, not conversation
     * content, and persisting "Stopped." next to whatever partial assistant
     * content the canceled stream left behind would clutter history and
     * skew {@code /usage} accounting.
     */
    private static Result executeStop(Agent agent, String channelType, @Nullable Conversation current,
                                      @Nullable Long stopTurn, ConversationQueue.@Nullable OwnMessageOnly ownMessageOnly) {
        if (current == null) {
            EventLogger.info(EVENT_CATEGORY_SLASH, Agent.nameOf(agent), channelType,
                    "/stop with no current conversation");
            return new Result(null, "No active conversation. Nothing to stop.", Command.STOP);
        }
        boolean typedInChat = ChannelType.WEB.value.equals(channelType);
        var outcome = ConversationQueue.stopOperatorTurn(current.id, current.channelType, typedInChat, stopTurn,
                ownMessageOnly);
        EventLogger.info(EVENT_CATEGORY_SLASH, Agent.nameOf(agent), channelType,
                "/stop for conversation %d: %s".formatted(current.id, outcome));
        var reply = switch (outcome) {
            case STOPPED -> "Stopped.";
            case IDLE -> NOTHING_TO_STOP;
            case UNSTOPPABLE -> "This turn can't be stopped.";
            case NOT_YOURS -> STOP_ONLY_YOUR_OWN_IN_GROUPS;
        };
        return new Result(current, reply, Command.STOP);
    }

    /**
     * {@code /queue} lists the messages waiting behind the running turn, in the order they will be answered, and
     * {@code /queue clear} drops them; the running turn carries on either way (JF-227). In a one-to-one chat the queue is
     * the sender's own; typed in Chat it is the open conversation's, whatever its channel. Like {@code /stop}'s, the
     * reply is not saved.
     */
    private static Result executeQueue(Agent agent, String channelType, String peerId, @Nullable Conversation current,
                                       @Nullable String args) {
        var form = args == null ? "" : args.strip();
        boolean clear = form.equalsIgnoreCase("clear");
        if (!form.isEmpty() && !clear) {
            var prefix = ChannelType.SLACK.value.equals(channelType) ? "!" : "/";
            return new Result(current, "Use %squeue to see the waiting messages, or %squeue clear to drop them."
                    .formatted(prefix, prefix), Command.QUEUE);
        }
        // Chat's queue is the operator's, every sender's; a channel sender's is their own, and in a group, where the
        // peer is the chat, the owner's included (JF-237).
        var senderChannel = ChannelType.WEB.value.equals(channelType) ? null : channelType;
        var own = isGroupChat(channelType, peerId) ? new ConversationQueue.OwnMessageOnly(DangerousActionGate.senderId()) : null;
        String reply;
        if (current == null) {
            reply = NOTHING_WAITING;
        } else if (clear) {
            int dropped = ConversationQueue.clearWaiting(current.id, senderChannel, peerId, own);
            var plural = dropped == 1 ? "" : "s";
            reply = dropped == 0 ? NOTHING_WAITING : "Dropped %d waiting message%s.".formatted(dropped, plural);
        } else {
            reply = renderWaiting(ConversationQueue.waitingLine(current.id, senderChannel, peerId, own),
                    ConversationQueue.EXTERNAL_CHANNELS.contains(current.channelType));
        }
        EventLogger.info(EVENT_CATEGORY_SLASH, Agent.nameOf(agent), channelType,
                "/queue" + (clear ? " clear" : "") + (current != null ? FOR_CONVERSATION_SUFFIX + current.id : "")
                        + ": " + reply.lines().findFirst().orElse(""));
        return new Result(current, reply, Command.QUEUE);
    }

    /**
     * {@code /interrupt}: on Telegram (JF-1399) and Slack, as {@code !interrupt} (JF-1403), whether a new message stops
     * the running reply to its sender's message and runs next ({@code Conversation.newMessageInterrupts}, on by
     * default); in web chat, the Queue panel's Always interrupt. {@code on} and {@code off} set it for this
     * conversation, which {@code /new} carries over. On WhatsApp it only shows the connection's setting (JF-1823).
     */
    private static Result executeInterrupt(Agent agent, String channelType, @Nullable Conversation current,
                                           @Nullable String args) {
        var form = args == null ? "" : args.strip().toLowerCase(Locale.ROOT);
        boolean web = ChannelType.WEB.value.equals(channelType);
        boolean slack = ChannelType.SLACK.value.equals(channelType);
        boolean channel = slack || ChannelType.TELEGRAM.value.equals(channelType);
        var prefix = slack ? "!" : "/";
        String reply;
        if (ChannelType.WHATSAPP.value.equals(channelType)) {
            reply = ConversationService.whatsAppInterrupts(agent) ? INTERRUPT_ON_WHATSAPP : INTERRUPT_OFF_WHATSAPP;
        } else if (!channel && !web) {
            reply = INTERRUPT_NOT_HERE;
        } else if (!form.isEmpty() && !form.equals("on") && !form.equals("off")) {
            reply = "Use %sinterrupt to see the setting, or %sinterrupt on or %sinterrupt off to change it."
                    .formatted(prefix, prefix, prefix);
        } else if (current == null) {
            reply = "Send a message first: %sinterrupt applies to a conversation once it has started.".formatted(prefix);
        } else {
            boolean on = form.isEmpty() ? interruptsNow(current, channel)
                    : setInterrupts(current, form.equals("on"), channel);
            reply = interruptReply(on, web, slack);
        }
        EventLogger.info(EVENT_CATEGORY_SLASH, Agent.nameOf(agent), channelType,
                "/interrupt" + (form.isEmpty() ? "" : " " + form)
                        + (current != null ? FOR_CONVERSATION_SUFFIX + current.id : "") + ": " + reply);
        return new Result(current, reply, Command.INTERRUPT);
    }

    /** A channel's own setting, or web chat's Always interrupt, as {@code current} stores it. */
    private static boolean interruptsNow(Conversation current, boolean channel) {
        var stored = Tx.run(() -> ConversationService.findById(current.id));
        return stored != null && (channel ? ConversationService.newMessageInterrupts(stored) : stored.alwaysInterrupt);
    }

    private static boolean setInterrupts(Conversation current, boolean on, boolean channel) {
        if (channel) {
            ConversationService.setNewMessageInterrupts(current.id, on);
        } else {
            ConversationService.setAlwaysInterrupt(current.id, on);
            ConversationQueue.cueReread(current.id);
        }
        return on;
    }

    private static String interruptReply(boolean on, boolean web, boolean slack) {
        if (web) return on ? INTERRUPT_ON_WEB : INTERRUPT_OFF_WEB;
        if (slack) return on ? INTERRUPT_ON_SLACK : INTERRUPT_OFF_SLACK;
        return on ? INTERRUPT_ON_TELEGRAM : INTERRUPT_OFF_TELEGRAM;
    }

    /**
     * The waiting list, numbered in the order it runs. On a Telegram, Slack or WhatsApp conversation one person's messages
     * in a row run as one turn with one reply (JF-245), so the header says so rather than promise a reply each. A request
     * paused in Chat's Queue keeps its place but runs only once resumed (JF-228), so the header promises the order only
     * to the others.
     */
    private static String renderWaiting(List<ConversationQueue.WaitingRequest> waiting, boolean batchedBySender) {
        if (waiting.isEmpty()) return NOTHING_WAITING;
        boolean anyPaused = waiting.stream().anyMatch(ConversationQueue.WaitingRequest::paused);
        String header;
        if (waiting.size() == 1) {
            header = "1 message is waiting:";
        } else if (batchedBySender) {
            header = waiting.size() + " messages are waiting, in the order they will be answered. Messages one"
                    + " person sent in a row get a single reply:";
        } else if (anyPaused) {
            header = waiting.size() + " messages are waiting. A paused one runs only once you resume it; the others are"
                    + " answered in this order:";
        } else {
            header = waiting.size() + " messages are waiting, answered in this order:";
        }
        var sb = new StringBuilder(header);
        // A number is a place in the order the header promises, which a paused request holds no place in.
        int place = 0;
        for (var request : waiting) {
            sb.append('\n');
            if (request.paused()) sb.append("- ").append(excerpt(request.message())).append(" (paused)");
            else sb.append(++place).append(". ").append(excerpt(request.message()));
        }
        return sb.toString();
    }

    /**
     * One line of {@code message}, cut short: the sender's words, after the quote a reply carries ahead of them, as Chat's
     * Queued row shows them; with no words, its attachments' names; with neither, a quote's whole text.
     */
    private static String excerpt(ConversationQueue.QueuedMessage message) {
        var words = QuotedReply.wordsAfterBlock(message.text());
        var line = oneLine(words != null ? words : message.text());
        if (line.isEmpty()) {
            var names = message.attachmentNames();
            line = words != null && names.isEmpty() ? oneLine(message.text()) : "(" + String.join(", ", names) + ")";
        }
        if (line.length() <= QUEUE_EXCERPT_CHARS) return line;
        int cut = QUEUE_EXCERPT_CHARS - 1;
        if (Character.isHighSurrogate(line.charAt(cut - 1))) cut--;
        return line.substring(0, cut) + "…";
    }

    private static String oneLine(String text) {
        return text.replaceAll("(?U)\\s+", " ").strip();
    }

    /** A non-owner's {@code /stop} in a group chat stops only the reply to their own message (JF-237); null otherwise. */
    private static ConversationQueue.@Nullable OwnMessageOnly memberInGroup(String channelType, String peerId,
                                                                           boolean ownerInitiated) {
        return !ownerInitiated && isGroupChat(channelType, peerId)
                ? new ConversationQueue.OwnMessageOnly(DangerousActionGate.senderId()) : null;
    }

    /** Web and voice are never group chats. */
    private static boolean isGroupChat(String channelType, String peerId) {
        return Boolean.TRUE.equals(SystemPromptAssembler.isGroupChat(channelType, peerId));
    }

    /**
     * {@code /compact [hint]} — manually trigger session compaction
     * (JCLAW-38). Bypasses the auto-trigger's too-few-turns guard so
     * users can summarize on demand even on smaller conversations, and
     * accepts an optional guidance hint that's appended to the
     * summarization prompt (e.g. {@code /compact focus on the SQL
     * migration work}).
     *
     * <p>Cycle-safety is preserved — boundaries still anchor at user
     * messages, so tool_call/tool_result pairs are never split. Unlike the
     * automatic trigger it is not bound by {@code MAX_SUMMARY_CALLS}: it
     * summarizes until the kept tail (JF-161). The response states the rows
     * summarized, the calls made, the rough size of the summaries and any rows
     * left unsummarized; the segments are in the DB
     * ({@link models.SessionCompaction}) and re-injected into the next
     * turn's system prompt by {@link services.SessionCompactor#appendSummaryToPrompt}.
     *
     * <p>Runs the summarization LLM call synchronously on the caller's
     * thread — the channel's response shows up only after the
     * summarizer returns. This matches {@code /model NAME}'s validation
     * latency and is acceptable for an explicit user-requested action.
     */
    private static Result executeCompact(Agent agent, String channelType, @Nullable Conversation current,
                                          @Nullable String args) {
        if (current == null) {
            var fallback = "Nothing to compact yet. Send a message first.";
            EventLogger.warn(EVENT_CATEGORY_SLASH, Agent.nameOf(agent), channelType,
                    "/compact with no current conversation");
            return new Result(null, fallback, Command.COMPACT);
        }

        // No inbound chat channel here, so dispatcher_wait for the summary call records under "unknown".
        var configured = ModelOverrideResolver.configured(current, agent);
        var summary = SummaryModels.resolve(agent, current, () -> SummaryModels.ownModel(agent, configured), null);
        if (summary.isEmpty()) {
            var providerName = configured.provider();
            var msg = "> Compaction failed\n\nNo LLM provider is configured for this agent"
                    + (providerName != null ? " ('" + TelegramModelKeyboard.providerNameShown(channelType, providerName)
                            + "' is not set up)" : "")
                    + ", and it has no configured fallback. Add one in Settings.";
            boolean saved = persistCompactAckAndLog(agent, channelType, current, msg, "no-provider");
            return new Result(current, msg, Command.COMPACT, saved);
        }

        // The request automatic compaction sends (JF-154), so one /compact summary shows what the trigger would write.
        var turn = CompactionGate.nextTurnRequest(agent, current.id);
        if (turn == null) {
            EventLogger.warn(EVENT_CATEGORY_SLASH, Agent.nameOf(agent), channelType,
                    "/compact on conversation %d, which is gone".formatted(current.id));
            return new Result(null, "Nothing to compact: this conversation was deleted.", Command.COMPACT);
        }
        // Counted as the meter counts the conversation, on the model its turns run on, not the summary's.
        var own = SummaryModels.ownModel(agent, configured);
        var counted = own != null ? own : summary.first();
        var providerName = counted.provider().config().name();
        var modelId = counted.modelId();
        var anchor = Tx.run(() -> {
            var conv = ConversationService.findById(current.id);
            return conv != null ? PromptAnchor.find(conv, providerName, modelId) : null;
        });
        var before = CompactionGate.measure(anchor, providerName, modelId, counted.info(), turn);
        int tokensBefore = before.estimatedTokens();
        long startNs = System.nanoTime();
        var progress = CompactionProgress.open(tokensBefore);
        var result = progress.around(() -> CompactionGate.runExclusive(current.id, () -> SessionCompactor.compact(
                current.id, summary.first().label(), turn, summary, /*force*/ true, args, summary.callTokens(counted.info()),
                Integer.MAX_VALUE)));
        long tookMs = (System.nanoTime() - startNs) / 1_000_000L;
        int[] tokensAfter = {0};
        if (result.compacted()) {
            CompactionGate.logCompacted(Agent.nameOf(agent), channelType, summary, result, tookMs);
            var after = CompactionGate.nextTurnRequest(agent, current.id);
            tokensAfter[0] = after == null ? 0 : before.toTriggerUnits(ContextWindowManager.adjustedPromptTokens(
                    providerName, modelId, ContextWindowManager.asSent(
                            TokenUsageEstimator.estimateChatRequest(modelId, after.messages(), after.tools()),
                            counted.info())));
            progress.done(tokensAfter[0], tookMs);
        } else {
            progress.skipped(result.skipReason());
        }
        var responseText = buildCompactResponseText(result, args);
        boolean saved = persistCompactAckAndLog(agent, channelType, current, responseText,
                result.compacted() ? "compacted %d turns".formatted(result.turnsCompacted())
                        : "skipped: " + result.skipReason());

        return new Result(current, responseText, Command.COMPACT, saved, null,
                result.compacted() ? new CompactionOutcome(tokensBefore, tokensAfter[0], tookMs) : null);
    }

    /**
     * Format the canned ack for {@link #executeCompact} — Telegram and
     * web both render the leading {@code >} as a blockquote for a clear
     * visual boundary.
     */
    private static String buildCompactResponseText(SessionCompactor.CompactionResult result, @Nullable String args) {
        if (!result.compacted()) {
            var reason = result.skipReason();
            if (SessionCompactor.NO_CUT_REASON.equals(reason)) {
                return "> Nothing to compact\n\nThis conversation doesn't have enough earlier messages to summarize yet.";
            }
            if (reason != null && reason.startsWith(SessionCompactor.FAILED_REASON_PREFIX)) {
                return "> Compaction failed\n\n" + reason;
            }
            return "> Compaction skipped\n\n" + (reason != null ? reason : "unknown reason");
        }
        var approxTokens = Math.max(1, result.summaryChars() / 4);
        var hintNote = (args != null && !args.isBlank()) ? " (guidance: " + args.strip() + ")" : "";
        var text = new StringBuilder("""
                > Conversation Compacted%s

                Summarized %d earlier messages in %d summary %s; the summaries the agent reads in their place come to ~%d tokens. Older messages remain in history and will stop being shipped to the model starting next turn."""
                .formatted(hintNote, result.turnsCompacted(), result.calls(), result.calls() == 1 ? "call" : "calls",
                        approxTokens));
        if (result.rowsLeft() > 0) {
            text.append("\n\n%d earlier messages could not be summarized this time; /compact again continues from them."
                    .formatted(result.rowsLeft()));
        }
        if (result.rowsSkipped() > 0) {
            text.append("""


                    %d of the oldest messages could not be summarized and are left out: they hold no message from you \
                    to end a summary on.""".formatted(result.rowsSkipped()));
        }
        return text.toString();
    }

    /** @return whether the ack was saved as an assistant row */
    private static boolean persistCompactAckAndLog(Agent agent, String channelType,
                                                   Conversation current, String text, String outcome) {
        final Long convId = current.id;
        boolean saved = Tx.run(() -> persistCannedResponseInTx(current, text));
        // A /compact can outlast the request that runs it (JF-429): an open chat reads the reply as it reads any row
        // saved outside its stream.
        if (saved) ConversationTurnStream.rowsSaved(convId);
        EventLogger.info(EVENT_CATEGORY_SLASH, Agent.nameOf(agent), channelType,
                "/compact for conversation %d: %s".formatted(convId, outcome));
        return saved;
    }

    /**
     * {@code /prompt <query>} — reply with a saved prompt's text so the user can
     * copy, edit and send it (JCLAW-1073).
     *
     * <p>Replying rather than running it keeps the property the web picker
     * protects: the user sees and adjusts the prompt before the model does. The
     * web composer intercepts {@code /prompt} client-side and inserts the text
     * directly, so this branch is what every other channel gets — a bot cannot
     * prefill a message box on Telegram or Slack.
     *
     * <p>Ambiguity is reported, never guessed: running the wrong 2000-character
     * prompt costs a model call and a confusing answer.
     *
     * <p>Every reply but an empty library's quotes the library, which main writes too, so it marks the conversation
     * it is saved in (JF-717).
     */
    private static Result executePrompt(Agent agent, String channelType, @Nullable Conversation current,
                                         @Nullable String args) {
        // Prompt.findAllOrdered issues a JPQL query and needs an active
        // EntityManager, so the whole handler is wrapped exactly as /usage is:
        // the Telegram polling thread has no request-scoped transaction, and
        // Tx.run joins the web one rather than opening a second.
        var reply = Tx.run(() -> {
            var all = Prompt.findAllOrdered();
            String response;
            if (all.isEmpty()) {
                response = "No saved prompts yet. Add some on the Prompts page.";
            } else if (args == null) {
                response = "Usage: /prompt <search words>\n\nSaved prompts:\n" + titleList(all);
            } else {
                var matches = matchPrompts(all, args);
                response = switch (matches.size()) {
                    case 0 -> "No saved prompt matches \"" + args + "\".\n\nSaved prompts:\n" + titleList(all);
                    case 1 -> renderPrompt(matches.getFirst());
                    default -> "Several prompts match \"" + args + "\" — narrow the search:\n" + titleList(matches);
                };
            }
            return new Canned(response, persistCannedResponseInTx(current, response, !all.isEmpty()));
        });
        EventLogger.info(EVENT_CATEGORY_SLASH, Agent.nameOf(agent), channelType,
                "/prompt " + (args == null ? "(list)" : args)
                        + (current != null ? FOR_CONVERSATION_SUFFIX + current.id : ""));
        return new Result(current, reply.text(), Command.PROMPT, reply.saved());
    }

    /** Title/tag substring match, case-insensitive — the same rule the web picker uses. */
    private static List<Prompt> matchPrompts(List<Prompt> all, String query) {
        var q = query.strip().toLowerCase();
        return all.stream()
                .filter(p -> p.title.toLowerCase().contains(q)
                        || (p.tags != null && p.tags.toLowerCase().contains(q)))
                .toList();
    }

    private static String titleList(List<Prompt> prompts) {
        return prompts.stream().map(p -> "• " + p.title).collect(Collectors.joining("\n")).stripTrailing();
    }

    /**
     * Title, then the body inside a fenced block. The fence is what makes this
     * copyable: Telegram and Slack both render it as a code block with a
     * one-tap copy control, and the content is a prompt to reuse verbatim.
     */
    private static String renderPrompt(Prompt p) {
        return "**" + p.title + "**\n\n```\n" + p.content + "\n```";
    }

    private static Result executeHelp(Agent agent, String channelType, @Nullable Conversation current) {
        var helpText = helpTextFor(channelType);
        boolean saved = current != null && Tx.run(() -> persistCannedResponseInTx(current, helpText));
        EventLogger.info(EVENT_CATEGORY_SLASH, Agent.nameOf(agent), channelType,
                "/help" + (current != null ? FOR_CONVERSATION_SUFFIX + current.id : ""));
        return new Result(current, helpText, Command.HELP, saved);
    }

    /**
     * Channel-appropriate help listing. On Slack the lifecycle commands are invoked
     * with a {@code !} prefix (JCLAW-349 — slash commands don't reach threads), so
     * the Slack help lists the {@code !} forms; every other channel uses the
     * canonical {@code /} forms ({@link #HELP_TEXT}). The Slack listing is built from
     * {@link Command} so it can't drift from the actual command set.
     */
    public static String helpTextFor(String channelType) {
        if (!"slack".equals(channelType)) return HELP_TEXT;
        var sb = new StringBuilder(
                "Available commands — Slack reserves / for slash commands (which don't work in "
                + "threads), so use a ! prefix:\n");
        for (var c : Command.values()) {
            sb.append("• !").append(c.bareName()).append(" — ").append(c.shortDescription).append('\n');
        }
        return sb.toString();
    }

    /**
     * {@code /model} — three argument forms (JCLAW-107 for the first, JCLAW-108
     * for the other two):
     * <ul>
     *   <li>{@code /model} — show the current model's identity, capabilities,
     *       context window, and pricing. Honors any conversation-scoped
     *       override when displaying.</li>
     *   <li>{@code /model NAME} — set the conversation-scoped override to
     *       {@code NAME} (parsed as {@code provider/model-id}). Validates
     *       the pair exists in the provider registry; writes both override
     *       columns atomically; includes a shrinkage warning when the new
     *       model's context window is smaller than the current input-token
     *       estimate.</li>
     *   <li>{@code /model reset} — clear the override, reverting to the
     *       agent's default.</li>
     * </ul>
     * Validation failures render a helpful response; no state is mutated.
     */
    private static Result executeModel(Agent agent, String channelType, @Nullable Conversation current,
                                        @Nullable String args) {
        if (args == null || args.isBlank()) {
            return executeModelSummary(agent, channelType, current);
        }
        if (args.equalsIgnoreCase("status")) {
            // /model status — the full detail view, callable explicitly on any channel.
            return executeModelStatus(agent, channelType, current);
        }
        if (args.equalsIgnoreCase("reset")) {
            return executeModelReset(agent, channelType, current);
        }
        return executeModelSwitch(agent, channelType, current, args);
    }

    /**
     * JCLAW-109: on Telegram, render the short summary with an inline-keyboard selector.
     * The handler sends the keyboard message itself via TelegramChannel.sendMessageWithKeyboard,
     * so we return an empty responseText — processInboundForAgentStreaming skips the default
     * sink.seal when the text is empty. Web/tests/no-conversation fall back to full detail.
     */
    private static Result executeModelSummary(Agent agent, String channelType, @Nullable Conversation current) {
        if ("telegram".equals(channelType) && current != null && agent != null) {
            var delivered = TelegramModelSelector.sendSummary(agent, current);
            EventLogger.info(EVENT_CATEGORY_SLASH, agent.name, channelType,
                    "/model (summary+keyboard) for conversation " + current.id
                            + (delivered ? "" : " — delivery failed"));
            return new Result(current, delivered ? "" : buildModelResponse(agent, channelType, current), Command.MODEL);
        }
        return persistAndLogModel(agent, channelType, current, "/model",
                () -> buildModelResponse(agent, channelType, current));
    }

    private static Result executeModelStatus(Agent agent, String channelType, @Nullable Conversation current) {
        return persistAndLogModel(agent, channelType, current, "/model status",
                () -> buildModelResponse(agent, channelType, current));
    }

    private static Result executeModelReset(Agent agent, String channelType, @Nullable Conversation current) {
        return persistAndLogModel(agent, channelType, current, "/model reset",
                () -> performModelReset(agent, current));
    }

    private static Result executeModelSwitch(Agent agent, String channelType, @Nullable Conversation current,
                                              String args) {
        return persistAndLogModel(agent, channelType, current, "/model " + args,
                () -> performModelSwitch(agent, current, args));
    }

    /** Tx-wrap response build, persist a canned assistant message, and emit the SLASH_COMMAND event log. */
    private static Result persistAndLogModel(Agent agent, String channelType, @Nullable Conversation current,
                                             String logPrefix, Supplier<String> build) {
        return persistAndLog(agent, channelType, current, logPrefix, build, Command.MODEL);
    }

    private static Result persistAndLog(Agent agent, String channelType, @Nullable Conversation current,
                                        String logPrefix, Supplier<String> build, Command command) {
        var reply = Tx.run(() -> {
            var text = build.get();
            return new Canned(text, persistCannedResponseInTx(current, text));
        });
        EventLogger.info(EVENT_CATEGORY_SLASH, Agent.nameOf(agent), channelType,
                logPrefix + (current != null ? FOR_CONVERSATION_SUFFIX + current.id : ""));
        return new Result(current, reply.text(), command, reply.saved());
    }

    // ---- /think (JCLAW-1196): the conversation's reasoning effort, never the agent's default ----

    private static Result executeThink(Agent agent, String channelType, @Nullable Conversation current,
                                       @Nullable String args) {
        var trimmed = args == null ? "" : args.strip();
        return persistAndLog(agent, channelType, current, "/think" + (trimmed.isEmpty() ? "" : " " + trimmed),
                () -> performThink(agent, current, trimmed), Command.THINK);
    }

    /** Body of {@code /think}: no argument reports, {@code reset} clears, anything else sets. */
    public static String performThink(@Nullable Agent agent, @Nullable Conversation current, String args) {
        if (agent == null) return "No agent bound to this conversation.";
        if (args.isEmpty()) return buildThinkResponse(agent, current);
        if (current == null) return "No active conversation — cannot change thinking without a target.";
        var managed = (Conversation) Conversation.findById(current.id);
        if (managed == null) return "Conversation disappeared mid-change — try again.";
        if (args.equalsIgnoreCase("reset")) {
            boolean hadOverride = managed.thinkingModeOverride != null;
            ConversationService.setThinkingOverride(managed, null);
            return hadOverride
                    ? "Cleared the conversation's thinking override. Reverted to agent default ("
                            + describeAgentThinking(agent) + ")."
                    : "This conversation had no thinking override. The agent default ("
                            + describeAgentThinking(agent) + ") remains in effect.";
        }
        var mode = args.toLowerCase(Locale.ROOT);
        var provider = ModelOverrideResolver.provider(current, agent);
        var rejection = ConversationService.thinkingOverrideRejection(provider,
                TelegramModelKeyboard.providerNameShown(current.channelType, provider),
                ModelOverrideResolver.modelId(current, agent), mode);
        if (rejection != null) {
            return rejection + " Use `/think off`, `/think <level>` or `/think reset`; `/model` lists the levels.";
        }
        ConversationService.setThinkingOverride(managed, mode);
        var what = Conversation.THINKING_OFF.equals(mode)
                ? "Thinking is off for this conversation."
                : "Thinking effort for this conversation is now `" + mode + "`.";
        return what + "\nAgent default (" + describeAgentThinking(agent)
                + ") is unchanged. Use `/think reset` to revert this conversation.";
    }

    static String buildThinkResponse(Agent agent, @Nullable Conversation current) {
        return buildThinkResponse(agent, current, CONVERSATION_OVERRIDE);
    }

    private static String buildThinkResponse(Agent agent, @Nullable Conversation current, String overridden) {
        var model = resolveModel(agent, current);
        var effective = ModelOverrideResolver.thinkingMode(current, agent);
        var sb = new StringBuilder("Thinking: ");
        if (model.isEmpty() || !model.orElseThrow().supportsThinking()) {
            sb.append("not supported by ").append(effectiveProviderName(agent, current))
                    .append('/').append(effectiveModelIdFor(agent, current));
        } else {
            sb.append(effective == null ? "off" : "effort " + effective);
            var levels = model.orElseThrow().effectiveThinkingLevels();
            if (!levels.isEmpty()) sb.append("\nLevels: ").append(String.join(", ", levels));
        }
        if (ModelOverrideResolver.hasThinkingOverride(current)) {
            sb.append("\n(").append(overridden).append(" — agent default is ")
                    .append(describeAgentThinking(agent)).append(')');
        }
        sb.append("\nUse `/think off`, `/think <level>` or `/think reset`.");
        return sb.toString();
    }

    private static String describeAgentThinking(Agent agent) {
        return agent.thinkingMode == null || agent.thinkingMode.isBlank() ? "off" : agent.thinkingMode;
    }

    /**
     * {@code /usage} — render the current conversation's context usage. Sums
     * the latest assistant turn's {@code prompt} and {@code completion} tokens
     * (current context size, not lifetime — lifetime cost is JCLAW-108's
     * aggregator) and expresses the prompt as a percentage of the resolved
     * model's {@code contextWindow}. Divide-by-zero is guarded: if the
     * discovered model has no context window, the percentage is rendered as
     * "unknown (model metadata incomplete)".
     */
    private static Result executeUsage(Agent agent, String channelType, @Nullable Conversation current) {
        // buildUsageResponse calls ConversationService.loadRecentMessages,
        // which issues a JPQL query and needs an active EntityManager. Wrap
        // the full handler in Tx.run so the polling-thread entry point
        // (Telegram) gets a transaction — the web SSE path already runs
        // inside a request-scoped tx, and Tx.run joins that instead of
        // opening a new one.
        var reply = Tx.run(() -> {
            var text = buildUsageResponse(agent, current);
            return new Canned(text, persistCannedResponseInTx(current, text));
        });
        EventLogger.info(EVENT_CATEGORY_SLASH, Agent.nameOf(agent), channelType,
                "/usage" + (current != null ? FOR_CONVERSATION_SUFFIX + current.id : ""));
        return new Result(current, reply.text(), Command.USAGE, reply.saved());
    }

    /**
     * Persist a canned (slash-command) assistant reply when the caller has
     * already opened a transaction. Avoids a redundant Tx.run() nesting when
     * the handler body is itself wrapped in one (the {@code /usage} case,
     * which reads message history).
     *
     * @return whether the row was added: not with no conversation, or one deleted meanwhile
     */
    private static boolean persistCannedResponseInTx(@Nullable Conversation current, String responseText) {
        if (current == null) return false;
        var conv = (Conversation) Conversation.findById(current.id);
        if (conv == null) return false;
        try {
            ConversationService.appendAssistantMessage(conv, responseText, null);
            return true;
        } catch (ConversationDeletedException _) {
            return false;
        }
    }

    /**
     * {@link #persistCannedResponseInTx(Conversation, String)}, marking the conversation when the reply quotes words
     * a child agent or main may have written (JF-717): whoever typed the command, every later turn reads them there.
     */
    private static boolean persistCannedResponseInTx(@Nullable Conversation current, String responseText,
                                                     boolean quotesAgentText) {
        boolean saved = persistCannedResponseInTx(current, responseText);
        if (saved && quotesAgentText && current != null) ConversationService.markReadOutsideContent(current.id);
        return saved;
    }

    /**
     * Lookup the effective model in its provider's configured model list.
     * Honors the conversation-scoped override (JCLAW-108) when present;
     * otherwise falls back to the agent's default model.
     */
    private static Optional<ModelInfo> resolveModel(Agent agent, @Nullable Conversation current) {
        return ModelRouter.findModel(effectiveProviderName(agent, current), effectiveModelIdFor(agent, current));
    }

    /** Resolve the effective provider name — override when present, else agent default. */
    private static @Nullable String effectiveProviderName(Agent agent, @Nullable Conversation current) {
        return ModelOverrideResolver.provider(current, agent);
    }

    /** Resolve the effective model id — override when present, else agent default. */
    private static @Nullable String effectiveModelIdFor(Agent agent, @Nullable Conversation current) {
        return ModelOverrideResolver.modelId(current, agent);
    }

    public static String buildModelResponse(Agent agent, String channelType, @Nullable Conversation current) {
        return buildModelResponse(agent, channelType, current, CONVERSATION_OVERRIDE);
    }

    /** {@code overridden} heads the line that says {@code current} overrides the agent's model. */
    private static String buildModelResponse(Agent agent, String channelType, @Nullable Conversation current,
                                             String overridden) {
        if (agent == null) return "No agent bound to this conversation.";
        var providerName = effectiveProviderName(agent, current);
        var modelId = effectiveModelIdFor(agent, current);
        var overrideActive = ModelOverrideResolver.hasOverride(current);
        var model = resolveModel(agent, current);
        if (model.isEmpty()) {
            if (!overrideActive) {
                return ("Model not found in provider config (%s/%s). Re-assign the agent's model or restore the "
                        + "provider entry.").formatted(providerName, modelId);
            }
            var whose = CONVERSATION_OVERRIDE.equals(overridden)
                    ? "this conversation's override" : "picked for this New conversation";
            return ("Model not found in provider config (%s/%s), %s. Pick another with `/model <provider>/<model-id>`, "
                    + "return to the agent default (%s/%s) with `/model reset`, or restore the provider entry.")
                    .formatted(providerName, modelId, whose, agent.modelProvider, agent.modelId);
        }
        var m = model.orElseThrow();
        var thinkingScope = CONVERSATION_OVERRIDE.equals(overridden)
                ? ", conversation override" : ", picked for this New conversation";
        var thinkingLine = m.supportsThinking()
                ? CAP_SUPPORTED + renderThinkingSelection(agent, current, m, thinkingScope)
                : CAP_NOT_SUPPORTED;
        var sb = new StringBuilder();
        sb.append("Model: ").append(providerName).append('/').append(modelId).append('\n');
        if (overrideActive) {
            // Make the scope explicit — users coming from OpenClaw expect
            // session-scoped switches; JClaw's override is conversation-scoped
            // and a /model reset returns to the agent default.
            sb.append('(').append(overridden).append(" — agent default is ")
                    .append(agent.modelProvider).append('/').append(agent.modelId)
                    .append(")\n");
        }
        if (m.name() != null && !m.name().isBlank() && !m.name().equals(modelId)) {
            sb.append("Display name: ").append(m.name()).append('\n');
        }
        sb.append("Provider: ").append(TelegramModelKeyboard.providerNameShown(channelType, providerName)).append('\n');
        sb.append("Context window: ").append(formatTokenCapacity(m.contextWindow())).append('\n');
        sb.append("Max output: ").append(formatTokenCapacity(m.maxTokens())).append('\n');
        sb.append("Thinking: ").append(thinkingLine).append('\n');
        sb.append("Vision: ").append(m.supportsVision() ? CAP_SUPPORTED : CAP_NOT_SUPPORTED).append('\n');
        sb.append("Audio: ").append(m.supportsAudio() ? CAP_SUPPORTED : CAP_NOT_SUPPORTED).append('\n');
        sb.append("Video: ").append(m.supportsVideo() ? CAP_SUPPORTED : CAP_NOT_SUPPORTED).append('\n');
        sb.append("Tools: ").append(m.toolCallingSupported() ? CAP_SUPPORTED : CAP_NOT_SUPPORTED).append('\n');
        sb.append("Pricing (per 1M tokens): ").append(formatPricing(m));
        return sb.toString();
    }

    /**
     * Execute {@code /model NAME} — parse NAME as {@code provider/model-id},
     * validate, write the override, and return a confirmation (possibly with
     * a shrinkage warning). Validation failures return an explanatory message
     * without mutating state. Caller is responsible for opening the transaction.
     */
    public static String performModelSwitch(Agent agent, @Nullable Conversation current, String args) {
        if (current == null) {
            return "No active conversation — cannot switch models without a target.";
        }
        if (agent == null) {
            return "No agent bound to this conversation — cannot switch models.";
        }
        return switch (chooseModel(current.channelType, args)) {
            case RefusedModel(var why) -> why;
            case ChosenModel(var newProvider, var newModelId, var model) ->
                    switchModel(agent, current, newProvider, newModelId, model);
        };
    }

    /** What {@code /model <args>} names: a configured model, or the reply saying why it names none. */
    private sealed interface ModelChoice permits ChosenModel, RefusedModel {}

    private record ChosenModel(String provider, String modelId, ModelInfo model) implements ModelChoice {}

    private record RefusedModel(String why) implements ModelChoice {}

    /** Read {@code args} as {@code provider/model-id} and check it names a configured model. Caller owns the tx. */
    private static ModelChoice chooseModel(String channelType, String args) {
        int slash = args.indexOf('/');
        if (slash <= 0 || slash == args.length() - 1) {
            return new RefusedModel("Unrecognized model format. Use `/model provider/model-id` "
                    + "(for example `/model openrouter/google-flash-preview`) "
                    + "or `/model reset` to revert to the agent default.");
        }
        var provider = args.substring(0, slash).strip();
        var modelId = args.substring(slash + 1).strip();
        if (provider.isEmpty() || modelId.isEmpty()) {
            return new RefusedModel("Unrecognized model format. Use `/model provider/model-id` "
                    + "(for example `/model openrouter/google-flash-preview`).");
        }
        if (!ModelRouter.PROVIDER.equals(provider) && ProviderRegistry.get(provider) == null) {
            return new RefusedModel("Provider `%s` is not configured. Available providers appear under Settings → Providers; "
                    .formatted(TelegramModelKeyboard.providerNameShown(channelType, provider))
                    + "add one there before switching to it.");
        }
        var resolved = ModelRouter.findModel(provider, modelId);
        if (resolved.isEmpty()) {
            return new RefusedModel("Provider `%s` has no model with id `%s`. Run `/model` to see the current model "
                    .formatted(TelegramModelKeyboard.providerNameShown(channelType, provider), modelId)
                    + "or check Settings → Providers for the available list.");
        }
        return new ChosenModel(provider, modelId, resolved.orElseThrow());
    }

    private static String switchModel(Agent agent, Conversation current, String newProvider, String newModelId,
                                      ModelInfo model) {
        // Warn if the new model's context window is smaller than the estimated
        // current context size — the next turn's trim will drop oldest messages.
        var shrinkage = computeShrinkageWarning(model, current);

        // Reload the persistence-context entity so the save() below writes to
        // the managed instance, not a detached copy.
        var managed = (Conversation) Conversation.findById(current.id);
        if (managed == null) {
            return "Conversation disappeared mid-switch — try again.";
        }
        ConversationService.setModelOverride(managed, newProvider, newModelId);

        var sb = new StringBuilder();
        sb.append("Switched this conversation to `").append(newProvider).append('/').append(newModelId).append("`.\n");
        sb.append("Agent default (").append(agent.modelProvider).append('/').append(agent.modelId)
                .append(") is unchanged. Use `/model reset` to revert this conversation.");
        if (shrinkage != null) sb.append('\n').append(shrinkage);
        return sb.toString();
    }

    /**
     * Execute {@code /model reset} — clear both override columns, revert to the
     * agent default, and return a confirmation. Caller owns the transaction.
     */
    static String performModelReset(Agent agent, @Nullable Conversation current) {
        if (current == null) {
            return "No active conversation — nothing to reset.";
        }
        if (agent == null) {
            return "No agent bound to this conversation — cannot reset.";
        }
        var managed = (Conversation) Conversation.findById(current.id);
        if (managed == null) {
            return "Conversation disappeared mid-reset — try again.";
        }
        boolean hadOverride = managed.modelProviderOverride != null && managed.modelIdOverride != null;
        ConversationService.clearModelOverride(managed);
        if (!hadOverride) {
            return "This conversation had no override. The agent default (" + agent.modelProvider
                    + "/" + agent.modelId + ") remains in effect.";
        }
        return "Cleared the conversation's model override. Reverted to agent default "
                + agent.modelProvider + "/" + agent.modelId + ".";
    }

    /**
     * Compute a human-readable shrinkage warning when switching to a model
     * whose context window is smaller than the estimated current context size.
     * The size estimate is the latest assistant turn's {@code prompt} — i.e.
     * what was actually in the model's view on the last turn, same signal
     * JCLAW-107's {@code /usage} uses. Returns null when no warning applies.
     */
    private static @Nullable String computeShrinkageWarning(ModelInfo newModel, Conversation current) {
        int newWindow = newModel.contextWindow();
        if (newWindow <= 0) return null;
        var messages = ConversationService.loadRecentMessages(current);
        var latest = findLatestAssistantUsage(messages);
        if (latest.isEmpty()) return null;
        int currentInput = latest.orElseThrow().prompt();
        if (currentInput <= newWindow) return null;
        return "Warning: %s's %s context window is smaller than the current context (%s estimated). "
                .formatted(newModel.id(), formatTokenCapacity(newWindow), formatTokens(currentInput))
                + "Older messages will be trimmed on the next turn.";
    }

    private static String renderThinkingSelection(Agent agent, @Nullable Conversation current, ModelInfo m,
                                                  String overridden) {
        var mode = ModelOverrideResolver.thinkingMode(current, agent);
        var scope = ModelOverrideResolver.hasThinkingOverride(current) ? overridden : "";
        if (mode == null || mode.isBlank()) return " (not currently enabled" + scope + ")";
        var levels = m.thinkingLevels();
        if (levels != null && !levels.isEmpty() && !levels.contains(mode)) {
            return " (current setting %s is not advertised by this model — effectively off%s)"
                    .formatted(mode, scope);
        }
        return " (effort: %s%s)".formatted(mode, scope);
    }

    private static String formatPricing(ModelInfo m) {
        if (m.promptPrice() < 0 && m.completionPrice() < 0
                && m.cachedReadPrice() < 0 && m.cacheWritePrice() < 0) {
            return "unknown";
        }
        var parts = new ArrayList<String>(4);
        parts.add("input " + formatPrice(m.promptPrice()));
        parts.add("output " + formatPrice(m.completionPrice()));
        parts.add("cache read " + formatPrice(m.cachedReadPrice()));
        parts.add("cache write " + formatPrice(m.cacheWritePrice()));
        return String.join(", ", parts);
    }

    private static String formatPrice(double perMillion) {
        if (perMillion < 0) return "n/a";
        if (perMillion == 0) return "free";
        // Keep two decimals up to $9.99, three for sub-dollar granularity.
        return perMillion < 1.0
                ? "$%.3f".formatted(perMillion)
                : "$%.2f".formatted(perMillion);
    }

    static String buildUsageResponse(Agent agent, @Nullable Conversation current) {
        if (current == null) return "Nothing used yet. Send a message first.";
        // JCLAW-108: resolveModel honors the conversation override; the Model
        // line below also reflects the effective id so switching mid-chat
        // shows the new model in subsequent /usage output.
        var model = resolveModel(agent, current);
        var effectiveProvider = effectiveProviderName(agent, current);
        var effectiveModel = effectiveModelIdFor(agent, current);
        var messages = ConversationService.loadRecentMessages(current);
        var latest = findLatestAssistantUsage(messages);
        int prompt = latest.map(TokenUsage::prompt).orElse(0);
        int completion = latest.map(TokenUsage::completion).orElse(0);
        int total = prompt + completion;

        var sb = new StringBuilder();
        sb.append("Input: ").append(formatTokens(prompt)).append(TOKENS_LINE_SUFFIX);
        sb.append("Output: ").append(formatTokens(completion)).append(TOKENS_LINE_SUFFIX);
        sb.append("Total: ").append(formatTokens(total)).append(TOKENS_LINE_SUFFIX);
        sb.append("Context: ").append(renderContextLine(prompt, model.orElse(null))).append('\n');
        sb.append("Model: ")
                .append(effectiveProvider != null ? effectiveProvider : "?")
                .append('/')
                .append(effectiveModel != null ? effectiveModel : "?");
        return sb.toString();
    }

    private record TokenUsage(int prompt, int completion) {}

    /**
     * Walk messages newest-first, returning a {@code TokenUsage} from the
     * most recent assistant turn that has usage data. Skips user, tool, and
     * assistant-without-usage rows (fresh conversations, turns without provider
     * usage, slash-command acks). Returns an empty Optional when no such turn
     * exists — callers render zeros in that case.
     */
    private static Optional<TokenUsage> findLatestAssistantUsage(List<Message> messages) {
        if (messages == null || messages.isEmpty()) return Optional.empty();
        for (var m : messages.reversed()) {
            if (!"assistant".equals(m.role)) continue;
            if (m.usageJson == null || m.usageJson.isBlank()) continue;
            try {
                var obj = JsonParser.parseString(m.usageJson).getAsJsonObject();
                // Skip durationMs-only rows (canceled turns, turns where the
                // provider didn't return usage). Those carry no "prompt" field
                // and reporting them as "current context = 0" would mislead
                // the user when the actual last successful turn had real
                // context. Keep scanning back for a turn with real tokens.
                if (!obj.has("prompt")) continue;
                int prompt = obj.get("prompt").getAsInt();
                int completion = obj.has("completion") ? obj.get("completion").getAsInt() : 0;
                return Optional.of(new TokenUsage(prompt, completion));
            } catch (Exception _) {
                // Malformed usageJson — skip and keep scanning.
            }
        }
        return Optional.empty();
    }

    private static String renderContextLine(int prompt, @Nullable ModelInfo model) {
        if (model == null || model.contextWindow() <= 0) {
            return "unknown (model metadata incomplete)";
        }
        int cw = model.contextWindow();
        var pct = (int) Math.round(prompt * 100.0 / cw);
        return "%d%% of %s tokens used".formatted(pct, formatTokenCapacity(cw));
    }

    /**
     * Render a token count as a human-friendly capacity string: {@code 200000} →
     * {@code "200K"}, {@code 1000000} → {@code "1M"}, {@code 2048000} →
     * {@code "2.0M"}. Uses decimal (1K = 1000) matching provider-published
     * context-window values like Anthropic's "200K" and Google's "2M". Returns
     * {@code "?"} when the value is non-positive.
     */
    private static String formatTokenCapacity(int tokens) {
        if (tokens <= 0) return "?";
        if (tokens >= 1_000_000) {
            double m = tokens / 1_000_000.0;
            return m == Math.floor(m) ? "%.0fM".formatted(m) : "%.1fM".formatted(m);
        }
        if (tokens >= 1_000) return "%dK".formatted(tokens / 1_000);
        return Integer.toString(tokens);
    }

    private static String formatTokens(int tokens) {
        return "%,d".formatted(tokens);
    }

    // ── /subagent ─────────────────────────────────────────────────────────
    //
    // JCLAW-271: operator-facing introspection + kill surface for subagent runs:
    //   list           — RUNNING + recently-terminal rows scoped to current
    //   info <id>      — full metadata for a single run
    //   log <id>       — chronological EventLog rows matching run id
    //   kill <id>      — flip RUNNING → KILLED through the cancel flag, emit event
    //   history <id>   — JCLAW-274: child conversation transcript as plain text
    // The SubagentRuns admin page reads the same data from /api/subagent-runs.

    /** Max EventLog rows returned by {@code /subagent log}. Chosen so the
     *  output stays readable in a chat bubble while still covering a
     *  multi-turn child run's typical event-rate. */
    private static final int SUBAGENT_LOG_LIMIT = 50;

    /** JCLAW-274: max messages rendered inline by {@code /subagent history}.
     *  Long transcripts get the first N + a footer pointing at the admin
     *  page's "View transcript" link. Lower than {@link #SUBAGENT_LOG_LIMIT}
     *  because per-message content is far chunkier than per-event lines. */
    private static final int SUBAGENT_HISTORY_LIMIT = 20;

    /** JCLAW-274: per-message content hard cap when rendering inline. The
     *  full content stays accessible via the conversation viewer; this just
     *  keeps a runaway LLM essay from monopolizing a chat bubble. */
    private static final int SUBAGENT_HISTORY_CONTENT_CAP = 500;

    private static Result executeSubagent(Agent agent, String channelType,
                                           @Nullable Conversation current, @Nullable String args) {
        var sub = parseSubagentArgs(args);
        var reply = Tx.run(() -> {
            var built = buildSubagentResponse(agent, current, sub);
            return new Canned(built.text(), persistCannedResponseInTx(current, built.text(), built.quotesRun()));
        });
        EventLogger.info(EVENT_CATEGORY_SLASH, Agent.nameOf(agent), channelType,
                "/subagent " + (sub.kind() != null ? sub.kind() : "(no-args)")
                        + (sub.id() != null ? " " + sub.id() : "")
                        + (current != null ? FOR_CONVERSATION_SUFFIX + current.id : ""));
        return new Result(current, reply.text(), Command.SUBAGENT, reply.saved());
    }

    /** Outcome of parsing the subcommand portion of {@code /subagent ARGS}. */
    private record SubagentArgs(@Nullable String kind, @Nullable Long id, @Nullable String error) {

        /** The subcommand, non-null whenever {@link #error()} is null — every branch
         *  that leaves {@code kind} unset sets {@code error}. */
        String resolvedKind() {
            if (kind == null) throw new IllegalStateException("SubagentArgs.kind is null; check error() first");
            return kind;
        }
    }

    private static SubagentArgs parseSubagentArgs(@Nullable String args) {
        if (args == null || args.isBlank()) {
            return new SubagentArgs("list", null, null);
        }
        var trimmed = args.strip();
        var space = indexOfWhitespace(trimmed);
        var head = (space < 0 ? trimmed : trimmed.substring(0, space)).toLowerCase();
        var rest = space < 0 ? "" : trimmed.substring(space + 1).strip();
        return switch (head) {
            case "list" -> new SubagentArgs("list", null, null);
            case "info", "log", "kill", "history" -> {
                if (rest.isEmpty()) {
                    yield new SubagentArgs(head, null,
                            "Missing run id. Usage: /subagent " + head + " <run-id>");
                }
                try {
                    yield new SubagentArgs(head, Long.parseLong(rest), null);
                } catch (NumberFormatException _) {
                    yield new SubagentArgs(head, null,
                            "Invalid run id '" + rest + "' — expected a numeric SubagentRun id.");
                }
            }
            default -> new SubagentArgs(null, null,
                    "Unknown subcommand '" + head + "'. "
                            + "Available: list, info <id>, log <id>, kill <id>, history <id>.");
        };
    }

    /**
     * A {@code /subagent} reply, and whether it quotes the run's own words: its outcome or its child's transcript.
     * The list names only runs this conversation spawned, whose spawn calls marked it already, and the log prints
     * each event's fixed message, never the reason its details hold.
     */
    private record SubagentReply(String text, boolean quotesRun) {
        static SubagentReply own(String text) {
            return new SubagentReply(text, false);
        }
    }

    /** Build the reply for a parsed {@code /subagent} call. Must run
     *  inside a Tx so the DB lookups have an active EntityManager. */
    private static SubagentReply buildSubagentResponse(Agent agent, @Nullable Conversation current,
                                                       SubagentArgs sub) {
        var error = sub.error();
        if (error != null) {
            return SubagentReply.own(error);
        }
        return switch (sub.resolvedKind()) {
            case "list" -> SubagentReply.own(renderSubagentList(current));
            case "info" -> renderSubagentInfo(sub.id());
            case "log" -> SubagentReply.own(renderSubagentLog(sub.id()));
            case "kill" -> SubagentReply.own(renderSubagentKill(agent, sub.id()));
            case "history" -> renderSubagentHistory(agent, sub.id());
            default -> SubagentReply.own("Unknown /subagent subcommand.");
        };
    }

    private static String renderSubagentList(@Nullable Conversation current) {
        if (current == null) return NO_SUBAGENT_RUNS;
        // AC: scoped to the current parent conversation. RUNNING first, then
        // most recent. JPQL doesn't allow enum literals in ORDER BY, so we
        // fetch with a startedAt-DESC sort and re-sort in Java to lift the
        // RUNNING rows to the top (stable, small N — limit 50). Limit a
        // generous 50 so a long-running parent's history still fits;
        // anything more goes to the admin page.
        List<SubagentRun> runs = SubagentRun.find(
                "parentConversation = ?1 ORDER BY startedAt DESC",
                current).fetch(50);
        if (runs.isEmpty()) {
            return NO_SUBAGENT_RUNS;
        }
        runs = new ArrayList<>(runs);
        runs.sort((a, b) -> {
            int aRunning = a.status == SubagentRun.Status.RUNNING ? 0 : 1;
            int bRunning = b.status == SubagentRun.Status.RUNNING ? 0 : 1;
            if (aRunning != bRunning) return Integer.compare(aRunning, bRunning);
            // Tie-break: newer first. startedAt is non-null per @PrePersist.
            return b.startedAt.compareTo(a.startedAt);
        });
        var sb = new StringBuilder();
        sb.append("Subagent runs for this conversation:\n");
        for (var run : runs) {
            sb.append('\n').append(formatRunSummary(run));
        }
        return sb.toString();
    }

    private static SubagentReply renderSubagentInfo(@Nullable Long runId) {
        if (runId == null) return SubagentReply.own(MISSING_RUN_ID_MSG);
        var run = (SubagentRun) SubagentRun.findById(runId);
        if (run == null) return SubagentReply.own("Run " + runId + NOT_FOUND_SUFFIX);
        // Pull mode/context from the most recent SUBAGENT_SPAWN event for this
        // run id. Those fields aren't on SubagentRun directly — the typed
        // EventLogger helpers stash them in the JSON details payload.
        var spawnEvent = findSpawnEventDetails(runId);
        String mode = spawnEvent != null ? extractJsonField(spawnEvent, "mode") : null;
        String context = spawnEvent != null ? extractJsonField(spawnEvent, "context") : null;

        var sb = new StringBuilder();
        sb.append("Subagent run #").append(run.id).append('\n');
        sb.append("Parent agent: ").append(run.parentAgent != null ? run.parentAgent.name : "?").append('\n');
        sb.append("Child agent: ").append(run.childAgent != null ? run.childAgent.name : "?").append('\n');
        if (run.parentTaskRun != null) {
            sb.append("Parent task run: ").append(run.parentTaskRun.id).append('\n');
        } else {
            sb.append("Parent conversation: ").append(run.parentConversation != null ? run.parentConversation.id : "?").append('\n');
        }
        sb.append("Child conversation: ").append(run.childConversation != null ? run.childConversation.id : "?").append('\n');
        sb.append("Mode: ").append(mode != null ? mode : "?").append('\n');
        sb.append("Context: ").append(context != null ? context : "?").append('\n');
        sb.append("Status: ").append(run.status.name()).append('\n');
        sb.append("Started: ").append(run.startedAt != null ? run.startedAt.toString() : "?").append('\n');
        sb.append("Ended: ").append(run.endedAt != null ? run.endedAt.toString() : "—").append('\n');
        sb.append("Outcome: ").append(formatRunOutcome(run.outcome));
        return new SubagentReply(sb.toString(), true);
    }

    /**
     * Truncate long outcomes so an LLM-essay reply doesn't blow up the chat
     * bubble; the full text is on the child Conversation page anyway. Returns
     * a dash when no outcome has been recorded.
     */
    private static String formatRunOutcome(String outcome) {
        if (outcome == null || outcome.isBlank()) return "—";
        return outcome.length() > 500 ? outcome.substring(0, 497) + "..." : outcome;
    }

    private static String renderSubagentLog(@Nullable Long runId) {
        if (runId == null) return MISSING_RUN_ID_MSG;
        // The run must exist before we promise log rows for it; surface a
        // clear 404 rather than an empty list (which an operator would
        // misread as "no events" when the id is actually a typo).
        var run = (SubagentRun) SubagentRun.findById(runId);
        if (run == null) return "Run " + runId + NOT_FOUND_SUFFIX;

        // EventLog.details is a JSON blob containing run_id. H2's LIKE on a
        // small set of rows is cheap; we filter further in Java to extract
        // the canonical run_id field rather than matching string prefixes
        // that could collide with a substring elsewhere in the payload.
        List<EventLog> rows = EventLog.find(
                "details LIKE ?1 AND category LIKE 'SUBAGENT_%' ORDER BY timestamp ASC",
                runIdLikePattern(runId)).fetch(SUBAGENT_LOG_LIMIT);
        if (rows.isEmpty()) {
            return "No events for run " + runId + ".";
        }
        var sb = new StringBuilder();
        sb.append("Events for subagent run #").append(runId).append(":\n");
        for (var row : rows) {
            sb.append('\n')
                    .append(row.timestamp != null ? row.timestamp.toString() : "?")
                    .append(' ').append(row.level)
                    .append(' ').append(row.category)
                    .append(" — ").append(row.message != null ? row.message : "");
        }
        return sb.toString();
    }

    private static String renderSubagentKill(Agent agent, @Nullable Long runId) {
        if (runId == null) return MISSING_RUN_ID_MSG;
        var reason = agent != null
                ? "Killed by operator via /subagent kill (agent " + agent.name + ")"
                : "Killed by operator via /subagent kill";
        var result = SubagentRegistry.kill(runId, reason);
        return result.message();
    }

    /**
     * JCLAW-274: {@code /subagent history <id>} — render the child
     * conversation's transcript inline as plain text. Permission mirrors
     * the {@link tools.ConversationHistoryTool} tool path: the calling agent
     * must own the run. JClaw is single-operator and has no operator-role /
     * multi-user concept, so this parent-agent ownership is the whole gate.
     *
     * <p>Renders up to {@link #SUBAGENT_HISTORY_LIMIT} messages with each
     * one's content capped at {@link #SUBAGENT_HISTORY_CONTENT_CAP} chars.
     * For longer transcripts the footer points at {@code /subagents}'s
     * "View transcript" link so the operator gets the full thing in the
     * standard conversation viewer.
     */
    private static SubagentReply renderSubagentHistory(Agent agent, @Nullable Long runId) {
        if (runId == null) return SubagentReply.own(MISSING_RUN_ID_MSG);
        var run = (SubagentRun) SubagentRun.findById(runId);
        if (run == null) return SubagentReply.own("Run " + runId + NOT_FOUND_SUFFIX);
        // Same parent-owned gate as ConversationHistoryTool.
        if (agent == null
                || run.parentAgent == null
                || !agent.id.equals(run.parentAgent.id)) {
            return SubagentReply.own("Run " + runId + " is not owned by the calling agent.");
        }
        var childConv = run.childConversation;
        if (childConv == null) {
            return SubagentReply.own("Run " + runId + " has no child conversation (audit row is malformed).");
        }

        // Fetch one beyond the limit so we know whether to render the
        // "more available" footer without a separate count query.
        int fetchLimit = SUBAGENT_HISTORY_LIMIT + 1;
        List<Message> rows = Message.find(
                "conversation = ?1 ORDER BY createdAt ASC", childConv).fetch(fetchLimit);
        if (rows.isEmpty()) {
            return SubagentReply.own("Subagent run #" + runId + " transcript: (no messages yet)");
        }
        boolean hasMore = rows.size() > SUBAGENT_HISTORY_LIMIT;
        var rendered = hasMore ? rows.subList(0, SUBAGENT_HISTORY_LIMIT) : rows;

        var sb = new StringBuilder();
        sb.append("Transcript for subagent run #").append(runId)
                .append(" (child conversation ").append(childConv.id).append("):");
        for (var msg : rendered) {
            sb.append("\n\n").append(formatHistoryMessage(msg));
        }
        if (hasMore) {
            var total = (int) Message.count("conversation = ?1", childConv);
            int remaining = total - SUBAGENT_HISTORY_LIMIT;
            sb.append("\n\n(... ").append(remaining)
                    .append(" more messages — view full at /subagents → View transcript)");
        }
        return new SubagentReply(sb.toString(), true);
    }

    /** Compact plain-text rendering of a single transcript Message. Tool
     *  calls/results are summarized rather than printed verbatim (they're
     *  often JSON walls that drown out the actual reasoning). */
    private static String formatHistoryMessage(Message msg) {
        var sb = new StringBuilder();
        sb.append('[')
                .append(msg.createdAt != null ? msg.createdAt.toString() : "?")
                .append("] ")
                .append(msg.role != null ? msg.role : "?")
                .append(':');
        if (msg.content != null && !msg.content.isBlank()) {
            sb.append(' ').append(truncateContent(msg.content));
        }
        if (msg.toolCalls != null && !msg.toolCalls.isBlank()) {
            sb.append("\n  tool_calls: ").append(summarizeToolField(msg.toolCalls));
        }
        if (msg.toolResults != null && !msg.toolResults.isBlank()) {
            sb.append("\n  tool_results: ").append(summarizeToolField(msg.toolResults));
        }
        return sb.toString();
    }

    private static String truncateContent(String s) {
        if (s.length() <= SUBAGENT_HISTORY_CONTENT_CAP) return s;
        return s.substring(0, SUBAGENT_HISTORY_CONTENT_CAP - 3) + "...";
    }

    /** Tool-call / tool-result fields are JSON. For chat-bubble display we
     *  only want a compact length-and-prefix marker so the operator can
     *  tell *that* a tool ran without dumping its full payload. */
    private static String summarizeToolField(String s) {
        var len = s.length();
        var preview = s.length() > 120 ? s.substring(0, 117) + "..." : s;
        // Collapse whitespace so a pretty-printed JSON blob stays on a
        // single line in the bubble.
        preview = preview.replaceAll("\\s+", " ").trim();
        return "(" + len + " chars) " + preview;
    }

    /** Compact one-line summary of a SubagentRun for the {@code list} view. */
    private static String formatRunSummary(SubagentRun run) {
        var label = run.childAgent != null ? run.childAgent.name : "(unnamed)";
        var sb = new StringBuilder();
        sb.append("#").append(run.id)
                .append(' ').append(run.status.name())
                .append(' ').append(label)
                .append(" started=").append(run.startedAt != null ? run.startedAt.toString() : "?");
        if (run.endedAt != null) {
            var durSec = Duration.between(run.startedAt, run.endedAt).toSeconds();
            sb.append(" duration=").append(durSec).append('s');
        }
        return sb.toString();
    }

    /** LIKE pattern matching the canonical {@code "run_id":"<id>"} marker inside
     *  an EventLog.details JSON blob. Single owner for the marker shape so the
     *  two finders can't drift from the EventLogger writer's contract. */
    private static String runIdLikePattern(Long runId) {
        return "%\"run_id\":\"" + runId + "\"%";
    }

    /** Find the most recent SUBAGENT_SPAWN event for a given run id and
     *  return its {@code details} JSON, or null when no event exists yet. */
    private static @Nullable String findSpawnEventDetails(Long runId) {
        List<EventLog> rows = EventLog.find(
                "category = ?1 AND details LIKE ?2 ORDER BY timestamp DESC",
                "SUBAGENT_SPAWN", runIdLikePattern(runId)).fetch(1);
        return rows.isEmpty() ? null : rows.getFirst().details;
    }

    /** A top-level field of a SUBAGENT_* details payload (always a flat object), or null on a
     *  missing key or unparseable input. */
    private static @Nullable String extractJsonField(String json, String key) {
        if (json == null || json.isBlank()) return null;
        try {
            var obj = JsonParser.parseString(json).getAsJsonObject();
            if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
            return obj.get(key).getAsString();
        } catch (Exception _) {
            return null;
        }
    }
}
