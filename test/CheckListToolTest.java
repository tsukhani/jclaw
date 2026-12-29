import agents.CurrentTimeInjector;
import agents.ToolContext;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.FunctionCall;
import llm.LlmTypes.ToolCall;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.db.jpa.JPA;
import services.AgentService;
import services.ConversationQueue;
import services.ConversationService;
import tools.CheckListTool;
import tools.SubagentSpawnTool;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

/** JCLAW-1569: the checklist is stored per conversation and put back in front of the model. */
class CheckListToolTest extends TransactionalUnitTest {

    private static final String TWO_ITEMS = """
            {"items":[
              {"content":"Run tests","status":"completed","activeForm":"Running tests","extra":"dropped"},
              {"content":"Fix the parser","status":"in_progress","activeForm":"Fixing the parser"}
            ]}""";

    private Conversation conversation;

    @BeforeEach
    void setup() {
        Agent agent = AgentService.create("checklist-" + UUID.randomUUID(), "openrouter", "test-model");
        conversation = ConversationService.create(agent, "web", "user1");
    }

    @Test
    void aSuccessfulCallStoresTheListOnItsConversation() {
        var result = ToolContext.withConversation(conversation.id,
                () -> new CheckListTool().execute(TWO_ITEMS, conversation.agent));

        assertEquals("Checklist updated successfully (2 items).", result);
        var reloaded = reload();
        assertNotNull(reloaded.checklistUpdatedAt, "the call is dated, so an abandoned list can expire");
        var stored = CheckListTool.storedItems(reloaded.checklist);
        assertNotNull(stored);
        assertEquals(2, stored.size());
        assertEquals("Fixing the parser", stored.get(1).getAsJsonObject().get("activeForm").getAsString());
        assertFalse(stored.get(0).getAsJsonObject().has("extra"), "only the three item fields are stored");
    }

    @Test
    void aRefusedCallLeavesTheStoredListAlone() {
        ToolContext.withConversation(conversation.id, () -> new CheckListTool().execute(TWO_ITEMS, conversation.agent));
        var before = reload().checklist;

        var refused = ToolContext.withConversation(conversation.id, () -> new CheckListTool().execute("""
                {"items":[
                  {"content":"A","status":"in_progress","activeForm":"Doing A"},
                  {"content":"B","status":"in_progress","activeForm":"Doing B"}
                ]}""", conversation.agent));

        assertTrue(refused.startsWith("Error: At most one item"), refused);
        assertEquals(before, reload().checklist);
    }

    @Test
    void aCallOutsideAConversationStoresNothingAndStillSucceeds() {
        assertEquals("Checklist updated successfully (2 items).",
                new CheckListTool().execute(TWO_ITEMS, conversation.agent));
        assertNull(reload().checklist);
    }

    @Test
    void reminderListsTheOpenListWhenNoCallIsInContext() {
        storeTwoItems(Instant.now());

        var reminder = CheckListTool.reminder(conversation, List.of(ChatMessage.user("hi")));

        assertNotNull(reminder);
        assertTrue(reminder.contains(CheckListTool.REMINDER_HEADING), reminder);
        assertTrue(reminder.contains("- [completed] Run tests"), reminder);
        assertTrue(reminder.contains("- [in progress] Fixing the parser"), reminder);
    }

    @Test
    void reminderIsNullWithoutAListOrWithEveryItemCompleted() {
        assertNull(CheckListTool.reminder(conversation, List.of(ChatMessage.user("hi"))));

        conversation.checklist = "[{\"content\":\"Run tests\",\"status\":\"completed\",\"activeForm\":\"Running tests\"}]";
        conversation.checklistUpdatedAt = Instant.now();
        assertNull(CheckListTool.reminder(conversation, List.of(ChatMessage.user("hi"))));
    }

    @Test
    void anUnfinishedListIsForgottenOnceMoreThanThreeUserMessagesPassWithoutAnUpdate() {
        storeTwoItems(Instant.now().minusSeconds(60));
        IntStream.range(0, CheckListTool.ABANDONED_AFTER_USER_MESSAGES)
                .forEach(i -> ConversationService.appendUserMessage(conversation, "unrelated " + i));
        assertNotNull(CheckListTool.reminder(conversation, List.of(ChatMessage.user("hi"))),
                "three later user messages leave the list current");

        ConversationService.appendUserMessage(conversation, "one more");

        assertNull(CheckListTool.reminder(conversation, List.of(ChatMessage.user("hi"))));
        assertNull(reload().checklist, "an abandoned list is cleared, so the chat stops showing it too");
    }

    @Test
    void requestsTheOperatorSteeredIntoATurnAgeTheListAsTheirOtherMessagesDo() {
        storeTwoItems(Instant.now().minusSeconds(60));
        ConversationService.appendUserMessage(conversation, "unrelated");
        steer("Only the staging config.", ConversationQueue.SteerForm.REDIRECT);
        steer("Which runner does it use?", ConversationQueue.SteerForm.ASK);
        assertNotNull(CheckListTool.reminder(conversation, List.of(ChatMessage.user("hi"))),
                "three later user messages leave the list current");

        steer("Skip production.", ConversationQueue.SteerForm.REDIRECT);

        assertNull(CheckListTool.reminder(conversation, List.of(ChatMessage.user("hi"))));
        assertNull(reload().checklist);
    }

    private void steer(String text, ConversationQueue.SteerForm form) {
        ConversationService.appendSteeredMessage(conversation,
                new ConversationQueue.Steered(text, form, Instant.now(), null));
    }

    @Test
    void aSideConversationsIncludedAnswerDoesNotAgeTheListWhetherQueuedOrSteeredIntoATurn() {
        storeTwoItems(Instant.now().minusSeconds(60));
        IntStream.range(0, CheckListTool.ABANDONED_AFTER_USER_MESSAGES)
                .forEach(i -> ConversationService.appendUserMessage(conversation, "unrelated " + i));
        var line = "From side conversation \u201cFerries\u201d:\n\nThe ferries stop in October.";
        var included = new Message.Kind("side_answer",
                "{\"sideId\":77,\"title\":\"Ferries\",\"text\":\"The ferries stop in October.\"}");
        ConversationService.appendUserMessage(conversation, line, null, null, included);
        ConversationService.appendSteeredMessage(conversation,
                new ConversationQueue.Steered(line, ConversationQueue.SteerForm.REDIRECT, Instant.now(), null, included));
        ConversationService.appendSteeredMessage(conversation,
                new ConversationQueue.Steered(line, ConversationQueue.SteerForm.ASK, Instant.now(), null, included));
        var stored = conversation.checklist;

        assertEquals("\n" + CheckListTool.REMINDER_HEADING + "\n"
                        + "The checklist call that set this list is no longer in the conversation above. Its current state:\n"
                        + "- [completed] Run tests\n- [in progress] Fixing the parser\n",
                CheckListTool.reminder(conversation, List.of(ChatMessage.user("hi"))),
                "a side's words are not a message the operator sent");
        assertEquals(stored, reload().checklist);
    }

    @Test
    void returningSubagentResultsDoNotAgeTheList() {
        storeTwoItems(Instant.now().minusSeconds(60));
        IntStream.rangeClosed(0, CheckListTool.ABANDONED_AFTER_USER_MESSAGES).forEach(i -> {
            var announce = ConversationService.appendMessage(conversation, MessageRole.USER, "subagent " + i + " finished",
                    null, null, null);
            announce.messageKind = SubagentSpawnTool.MESSAGE_KIND_ANNOUNCE;
            announce.save();
            var inlineChild = ConversationService.appendMessage(conversation, MessageRole.USER, "child task " + i,
                    null, null, null);
            inlineChild.subagentRunId = 1000L + i;
            inlineChild.save();
        });

        assertNotNull(CheckListTool.reminder(conversation, List.of(ChatMessage.user("hi"))),
                "only messages a person sent count toward abandoning the list");
        assertNotNull(reload().checklist);
    }

    @Test
    void reminderIsNullWhileTheCallThatSetTheListIsStillInContext() {
        storeTwoItems(Instant.now());
        var call = new ToolCall("c1", "function", new FunctionCall("checklist", TWO_ITEMS));
        var messages = List.of(ChatMessage.user("hi"), new ChatMessage("assistant", null, List.of(call), null, null));

        assertNull(CheckListTool.reminder(conversation, messages));
    }

    @Test
    void aListClosedAfterTheReplyIsShownBesideTheCallItMovedOnFrom() {
        storeList("completed", "completed");

        assertEquals("\n" + CheckListTool.REMINDER_HEADING + "\n"
                        + "After your reply, the items it finished were marked completed, so this list has moved on"
                        + " from your last checklist call above. Its current state:\n"
                        + "- [completed] Run tests\n- [completed] Fix the parser\n",
                CheckListTool.reminder(conversation, withTwoItemsCall()));
    }

    @Test
    void aListPartlyClosedAfterTheReplyShowsTheStepStillOpen() {
        conversation.checklist = """
                [{"content":"Run tests","status":"completed","activeForm":"Running tests"},
                 {"content":"Fix the parser","status":"completed","activeForm":"Fixing the parser"},
                 {"content":"Ship it","status":"pending","activeForm":"Shipping it"}]""";
        conversation.checklistUpdatedAt = Instant.now();
        conversation.save();
        var call = new ToolCall("c1", "function", new FunctionCall("checklist", """
                {"items":[
                  {"content":"Run tests","status":"completed","activeForm":"Running tests"},
                  {"content":"Fix the parser","status":"in_progress","activeForm":"Fixing the parser"},
                  {"content":"Ship it","status":"pending","activeForm":"Shipping it"}
                ]}"""));

        assertEquals("\n" + CheckListTool.REMINDER_HEADING + "\n"
                        + "After your reply, the items it finished were marked completed, so this list has moved on"
                        + " from your last checklist call above. Its current state:\n"
                        + "- [completed] Run tests\n- [completed] Fix the parser\n- [pending] Ship it\n",
                CheckListTool.reminder(conversation, List.of(ChatMessage.user("hi"),
                        new ChatMessage("assistant", null, List.of(call), null, null))));
    }

    @Test
    void aStoredListDifferingFromTheCallInContextAnyOtherWayGetsNoReminder() {
        storeList("in_progress", "completed");
        assertNull(CheckListTool.reminder(conversation, withTwoItemsCall()), "an item reopened");

        conversation.checklist = """
                [{"content":"Run tests","status":"completed","activeForm":"Running tests"},
                 {"content":"Fix the lexer","status":"completed","activeForm":"Fixing the lexer"}]""";
        assertNull(CheckListTool.reminder(conversation, withTwoItemsCall()), "an item renamed");

        conversation.checklist = """
                [{"content":"Run tests","status":"completed","activeForm":"Running tests"},
                 {"content":"Fix the parser","status":"completed","activeForm":"Fixing the parser"},
                 {"content":"Ship it","status":"completed","activeForm":"Shipping it"}]""";
        assertNull(CheckListTool.reminder(conversation, withTwoItemsCall()), "an item added");
    }

    @Test
    void theReminderComparesTheStoredListWithTheLatestCallInContext() {
        storeList("completed", "completed");
        var older = new ToolCall("c0", "function", new FunctionCall("checklist", """
                {"items":[
                  {"content":"Run tests","status":"in_progress","activeForm":"Running tests"},
                  {"content":"Fix the parser","status":"pending","activeForm":"Fixing the parser"}
                ]}"""));
        var latest = new ToolCall("c1", "function", new FunctionCall("checklist", """
                {"items":[
                  {"content":"Run tests","status":"completed","activeForm":"Running tests"},
                  {"content":"Fix the parser","status":"completed","activeForm":"Fixing the parser"}
                ]}"""));
        var messages = List.of(ChatMessage.user("hi"),
                new ChatMessage("assistant", null, List.of(older), null, null),
                new ChatMessage("assistant", null, List.of(latest), null, null));

        assertNull(CheckListTool.reminder(conversation, messages), "the latest call already shows the list done");
    }

    @Test
    void theReminderRidesInsideTheTrailingClockMessage() {
        storeTwoItems(Instant.now());
        var messages = List.of(ChatMessage.system("sys"), ChatMessage.user("hi"));

        var out = CurrentTimeInjector.inject(messages, CheckListTool.reminder(conversation, messages));

        assertEquals(messages.size() + 1, out.size(), "the reminder adds no message of its own");
        var last = out.getLast().content();
        assertTrue(CurrentTimeInjector.isClockBlock(last), "the provider must still see the clock message");
        assertTrue(((String) last).contains(CheckListTool.REMINDER_HEADING), String.valueOf(last));
    }

    // ─── the stale-list note (JF-565) ────────────────────────────────────────

    private static final String OPEN = """
            {"items":[{"content":"Draft","status":"in_progress","activeForm":"Drafting"},
                      {"content":"Publish","status":"pending","activeForm":"Publishing"}]}""";
    private static final String DONE = """
            {"items":[{"content":"Draft","status":"completed","activeForm":"Drafting"}]}""";

    @Test
    void theStaleNoteGoesAfterEveryEighthRoundSinceAnOpenListAndNeverBetween() {
        IntStream.rangeClosed(0, 17).forEach(rounds -> {
            var expected = rounds == 8 || rounds == 16 ? CheckListTool.STALE_NOTE.formatted(rounds) : null;
            assertEquals(expected, CheckListTool.staleNote(turnAfter(OPEN, rounds)), "after " + rounds + " rounds");
        });
    }

    @Test
    void aListWhoseItemsAreAllCompletedGetsNoNote() {
        assertNull(CheckListTool.staleNote(turnAfter(DONE, 8)));
    }

    @Test
    void aTurnWithNoChecklistCallGetsNoNote() {
        var messages = new ArrayList<>(List.of(ChatMessage.user("publish it")));
        addRounds(messages, 8);

        assertNull(CheckListTool.staleNote(messages));
    }

    @Test
    void aListSetBeforeTheTurnsQuestionGetsNoNote() {
        var messages = new ArrayList<>(turnAfter(OPEN, 2));
        messages.add(ChatMessage.user("now something else"));
        addRounds(messages, 8);

        assertNull(CheckListTool.staleNote(messages), "the list belongs to the earlier question");
    }

    @Test
    void aRequestSteeredIntoTheTurnLeavesItsListCountingOnToTheNote() throws Exception {
        var steered = Class.forName("agents.SteerJoin").getDeclaredMethod("userMessage", String.class);
        steered.setAccessible(true);
        var messages = new ArrayList<>(turnAfter(OPEN, 1));
        messages.add((ChatMessage) steered.invoke(null, "Only the staging config."));
        addRounds(messages, 6);
        assertNull(CheckListTool.staleNote(messages), "after 7 rounds");

        addRounds(messages, 1);

        assertEquals(CheckListTool.STALE_NOTE.formatted(8), CheckListTool.staleNote(messages));
    }

    @Test
    void aLaterChecklistCallStartsTheCountAgain() {
        var messages = new ArrayList<>(turnAfter(OPEN, 5));
        messages.add(ChatMessage.assistant("", List.of(call("c2", "checklist", OPEN))));
        messages.add(ChatMessage.toolResult("c2", "checklist", "Checklist updated successfully (2 items)."));
        addRounds(messages, 8);

        assertEquals(CheckListTool.STALE_NOTE.formatted(8), CheckListTool.staleNote(messages));
    }

    @Test
    void aChecklistCallBesideAnotherToolStartsTheCountFromItsOwnRound() {
        var messages = new ArrayList<>(List.of(ChatMessage.user("publish it")));
        messages.add(ChatMessage.assistant("", List.of(call("x0", "exec", "{}"), call("c1", "checklist", OPEN))));
        messages.add(ChatMessage.toolResult("x0", "exec", "ok"));
        messages.add(ChatMessage.toolResult("c1", "checklist", "Checklist updated successfully (2 items)."));
        addRounds(messages, 8);

        assertEquals(CheckListTool.STALE_NOTE.formatted(8), CheckListTool.staleNote(messages));
    }

    @Test
    void theLastOfTwoChecklistCallsInOneMessageIsTheLatest() {
        var openedLast = new ArrayList<>(List.of(ChatMessage.user("publish it"),
                ChatMessage.assistant("", List.of(call("c1", "checklist", DONE), call("c2", "checklist", OPEN)))));
        addRounds(openedLast, 8);
        assertEquals(CheckListTool.STALE_NOTE.formatted(8), CheckListTool.staleNote(openedLast));

        var closedLast = new ArrayList<>(List.of(ChatMessage.user("publish it"),
                ChatMessage.assistant("", List.of(call("c1", "checklist", OPEN), call("c2", "checklist", DONE)))));
        addRounds(closedLast, 8);
        assertNull(CheckListTool.staleNote(closedLast));
    }

    @Test
    void aChecklistCallWithArgumentsTheToolWouldRefuseGetsNoNote() {
        for (var args : List.of("not json", "[]", "{\"items\":\"Draft\"}", "{\"items\":[\"Draft\"]}")) {
            assertNull(CheckListTool.staleNote(turnAfter(args, 8)), args);
        }
    }

    /** The question, a list set from {@code args}, then {@code rounds} tool rounds that leave it alone. */
    private static List<ChatMessage> turnAfter(String args, int rounds) {
        var messages = new ArrayList<>(List.of(ChatMessage.user("publish it")));
        messages.add(ChatMessage.assistant("", List.of(call("c1", "checklist", args))));
        messages.add(ChatMessage.toolResult("c1", "checklist", "Checklist updated successfully (2 items)."));
        addRounds(messages, rounds);
        return messages;
    }

    private static void addRounds(List<ChatMessage> messages, int rounds) {
        IntStream.rangeClosed(1, rounds).forEach(i -> {
            messages.add(ChatMessage.assistant("", List.of(call("x" + i, "exec", "{}"))));
            messages.add(ChatMessage.toolResult("x" + i, "exec", "ok"));
        });
    }

    private static ToolCall call(String id, String name, String args) {
        return new ToolCall(id, "function", new FunctionCall(name, args));
    }

    /** Run tests and Fix the parser, stored with these statuses. */
    private void storeList(String runTests, String fixTheParser) {
        conversation.checklist = """
                [{"content":"Run tests","status":"%s","activeForm":"Running tests"},
                 {"content":"Fix the parser","status":"%s","activeForm":"Fixing the parser"}]""".formatted(runTests, fixTheParser);
        conversation.checklistUpdatedAt = Instant.now();
        conversation.save();
    }

    /** The conversation so far, holding the call that set {@link #TWO_ITEMS}: Run tests done, Fix the parser open. */
    private static List<ChatMessage> withTwoItemsCall() {
        var call = new ToolCall("c1", "function", new FunctionCall("checklist", TWO_ITEMS));
        return List.of(ChatMessage.user("hi"), new ChatMessage("assistant", null, List.of(call), null, null));
    }

    private void storeTwoItems(Instant updatedAt) {
        conversation.checklist = """
                [{"content":"Run tests","status":"completed","activeForm":"Running tests"},
                 {"content":"Fix the parser","status":"in_progress","activeForm":"Fixing the parser"}]""";
        conversation.checklistUpdatedAt = updatedAt;
        conversation.save();
    }

    private Conversation reload() {
        JPA.em().flush();
        JPA.em().clear();
        return Conversation.findById(conversation.id);
    }
}
