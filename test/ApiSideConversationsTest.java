import agents.AgentRunner;
import agents.SideConversations;
import agents.ToolContext;
import agents.ToolImages;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.SessionCompaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http.Cookie;
import play.mvc.Http.Response;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.AttachmentService;
import services.ConfigService;
import services.ConversationQueue;
import services.ConversationService;
import services.EventLogger;
import services.NotificationBus;
import services.SessionCompactor;
import services.TimezoneResolver;
import services.Tx;
import slash.Commands;
import utils.AppClock;
import utils.LlmErrorTemplates;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * JF-233 over HTTP: {@code /side} with a prompt, sent as a chat turn, starts a new conversation of the same agent that
 * answers it from a copy of the parent's saved messages, beside a reply running in the parent, and writes nothing
 * there; {@code GET /api/conversations/{id}/sides} lists the parent's sides in their states; a side names its parent,
 * and the Conversations list filters by it.
 */
class ApiSideConversationsTest extends FunctionalTest {

    private static final String ASKED = "What did step two change?";
    private static final String ANSWERED = "It moved the data to the archive table.";
    private static final String PROMPT = "Which table did step two move the data to?";
    private static final String SIDE_REPLY = "The archive table.";
    private static final String TOOL_RESULT = "3 tables";
    private static final String ROUND_REPLY = "Step two moved the rows.";
    /** One call per row, as a turn saves each call it runs. */
    private static final String TOOL_CALL =
            "{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"noop\",\"arguments\":\"{}\"}}";
    private static final String TOOL_CALL_COMPLETION = "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
            + "\"content\":null,\"tool_calls\":[" + TOOL_CALL + "]},\"finish_reason\":\"tool_calls\"}]}";
    private static final String CHECKED = "Check the archive table.";
    /** Steered into a turn as an Ask by {@link #compactedParent}, so its row holds it inside the Ask's framing. */
    private static final String MAY = "Only the rows from May?";
    private static final String KEPT = "Now move June's rows too.";
    private static final String NEXT = "And step three?";
    /**
     * Long enough that the rows {@link #compactedParent} summarizes reach
     * {@link SessionCompactor#DEFAULT_FORCED_MIN_SUMMARY_TOKENS}, the fewest tokens {@code /compact} makes a summary from.
     */
    private static final String LONG_REPLY = "Moved them. " + "r".repeat(1_000);
    private static final String INCLUDED_LINE = "From side conversation \u201cFerries\u201d:\n\nThe ferries stop in October.";
    private static final Message.Kind INCLUDED = new Message.Kind(SideConversations.MESSAGE_KIND_INCLUDED,
            "{\"sideId\":77,\"title\":\"Ferries\",\"text\":\"The ferries stop in October.\"}");
    private final List<Long> sides = new ArrayList<>();
    private final List<String> toolImageAgents = new ArrayList<>();

    @BeforeEach
    void setUp() {
        CompactionDefaults.reset();
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\": \"admin\", \"password\": \"changeme\"}"));
    }

    @AfterEach
    void tearDown() throws IOException {
        CompactionDefaults.reset();
        SideConversations.forget(sides);
        for (var name : toolImageAgents) {
            var folder = AgentService.workspacePath(name).resolve(ToolImages.FOLDER);
            if (!Files.isDirectory(folder)) continue;
            try (var files = Files.list(folder)) {
                for (var file : files.toList()) Files.delete(file);
            }
        }
    }

    @Test
    void aSideStartsAConversationOfTheSameAgentThatAnswersFromTheParentsSavedMessagesAndWritesNothingThere()
            throws Exception {
        var requests = new CopyOnWriteArrayList<JsonObject>();
        try (var model = HeldModel.replying(request -> {
            requests.add(request);
            return completion(SIDE_REPLY);
        })) {
            var chat = seed(model);
            var parentBefore = transcript(chat.conversationId());

            var answer = json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side " + PROMPT)));

            var sideId = sideOf(chat.conversationId());
            AwaitFixture.awaitIdle(sideId);
            var expected = new JsonObject();
            expected.addProperty("status", "command");
            expected.addProperty("conversationId", chat.conversationId());
            expected.addProperty("content", SideConversations.STARTED);
            expected.addProperty("saved", false);
            expected.add("side", startedJson(sideId, PROMPT, true));
            assertEquals(expected, answer);
            assertEquals(parentBefore, transcript(chat.conversationId()), "nothing was written into the parent");
            assertEquals(List.of("user " + ASKED, "assistant " + ANSWERED, "user " + PROMPT, "assistant " + SIDE_REPLY),
                    transcript(sideId));
            assertEquals(chat.agentId(), (long) Tx.run(() -> ConversationService.findById(sideId).agent.id));
            assertEquals(1, requests.size(), "one call, the side's turn");
            var sent = wire(requests.getFirst());
            assertEquals(List.of("user " + ASKED, "assistant " + ANSWERED, "user " + PROMPT),
                    sent.subList(1, 4), "the side's call carried the parent's saved messages, then its prompt");
            assertFalse(ConversationQueue.isBusy(chat.conversationId()), "no turn ran in the parent");

            var listed = jsonArray(GET("/api/conversations/" + chat.conversationId() + "/sides"));
            var side = new JsonArray();
            side.add(sideJson(sideId, PROMPT, "answered", lastReplyAt(sideId), null));
            assertEquals(side, listed);
            var view = json(GET("/api/conversations/" + sideId));
            assertEquals(parentJson(chat.conversationId(), ASKED, false), view.get("sideOf"));
            assertEquals(lastInheritedId(sideId), view.get("sideInheritedThrough").getAsLong());
            assertEquals(PROMPT, view.get("preview").getAsString());
        }
    }

    @Test
    void aSideStartedWhileTheParentsReplyRunsLeavesThatReplyRunningAndDoesNotSeeIt() throws Exception {
        var running = "Summarize the incident for the owners.";
        var sideRequests = new CopyOnWriteArrayList<JsonObject>();
        try (var model = new HeldModel((held, exchange, request) -> {
            if (wire(request).contains("user " + running)) {
                held.awaitRelease();
                LlmReplyFixture.send(exchange, completion("The summary."));
                return;
            }
            sideRequests.add(request);
            LlmReplyFixture.send(exchange, completion(SIDE_REPLY));
        })) {
            var chat = seed(model);
            assertEquals("started", json(POST("/api/chat/turn", "application/json", turnBody(chat, running)))
                    .get("status").getAsString());
            assertTrue(model.called.await(30, TimeUnit.SECONDS), "the parent's turn never called the model");

            json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side " + PROMPT)));
            var sideId = sideOf(chat.conversationId());
            AwaitFixture.awaitIdle(sideId);
            boolean parentStillRunning = ConversationQueue.isBusy(chat.conversationId());
            var listedMeanwhile = jsonArray(GET("/api/conversations/" + chat.conversationId() + "/sides"));
            model.release();
            AwaitFixture.awaitIdle(chat.conversationId());

            assertTrue(parentStillRunning, "the side answered while the parent's reply still ran");
            var side = new JsonArray();
            side.add(sideJson(sideId, PROMPT, "answered", lastReplyAt(sideId), null));
            assertEquals(side, listedMeanwhile);
            assertEquals(List.of("user " + ASKED, "assistant " + ANSWERED, "user " + running, "assistant The summary."),
                    transcript(chat.conversationId()));
            assertEquals(List.of("user " + ASKED, "assistant " + ANSWERED, "user " + PROMPT, "assistant " + SIDE_REPLY),
                    transcript(sideId), "the running turn's request and reply stayed the parent's");
            assertEquals(1, sideRequests.size());
            assertFalse(sideRequests.getFirst().toString().contains(running), "the side never saw the running request");
        }
    }

    @Test
    void aSideCarriesTheParentsLiveSummaryTheRowsAfterItAndCopiesOfTheirUploads() throws Exception {
        var requests = new CopyOnWriteArrayList<JsonObject>();
        try (var model = HeldModel.replying(request -> {
            requests.add(request);
            return completion(SIDE_REPLY);
        })) {
            var chat = seed(model);
            var summary = "They rotated the bot token and registered the webhook again.";
            var upload = seedSummaryAndUpload(chat, summary);
            Tx.run(() -> {
                var parentUpload = MessageAttachment.findByUuid(upload.uuid());
                parentUpload.videoInterpretation = "A terminal scrolls through the nginx configs.";
                parentUpload.videoInterpretationModel = "openrouter/jf1041/describer";
                parentUpload.save();
            });

            json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side " + PROMPT)));
            var sideId = sideOf(chat.conversationId());
            AwaitFixture.awaitIdle(sideId);

            assertEquals(List.of("user " + ASKED, "user Here are the configs.", "assistant They differ in one block.",
                    "user " + PROMPT, "assistant " + SIDE_REPLY), transcript(sideId),
                    "of the summarized rows only the user's words the quote reads are carried");
            assertEquals(List.of("user Here are the configs.", "assistant They differ in one block.", "user " + PROMPT,
                    "assistant " + SIDE_REPLY), loaded(sideId), "only the rows after the summary are loaded");
            var segments = Tx.run(() -> {
                List<SessionCompaction> rows = SessionCompaction.find("conversation.id = ?1 ORDER BY id", sideId).fetch();
                return rows.stream().map(s -> s.summary + " | " + s.coversFrom + " | " + s.coversTo + " | " + s.model)
                        .toList();
            });
            assertEquals(List.of(summary + " | " + upload.coversFrom() + " | " + upload.coversTo() + " | summary-model"),
                    segments);
            var zone = TimezoneResolver.appZone();
            var minute = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(zone);
            var askedAt = Tx.run(() -> {
                Message asked = Message.find("conversation.id = ?1 AND content = ?2", chat.conversationId(), ASKED)
                        .first();
                return asked.createdAt;
            });
            assertEquals(SessionCompactor.VERBATIM_USER_HEADER + "\n\n["
                            + minute.format(askedAt) + ", " + zone.getId() + "]\n> " + ASKED + "\n\n"
                            + SessionCompactor.PRIOR_SUMMARY_HEADER + "\n\n[Turns from " + minute.format(upload.coversFrom())
                            + " to " + minute.format(upload.coversTo()) + ", " + zone.getId() + "]\n\n" + summary,
                    summaryPart(system(requests.getFirst())), "the side's prompt quotes and reads the parent's summary");
            List<MessageAttachment> copied =
                    Tx.run(() -> MessageAttachment.find("message.conversation.id = ?1", sideId).fetch());
            assertEquals(1, copied.size());
            var copy = copied.getFirst();
            assertNotEquals(upload.uuid(), copy.uuid);
            var agentName = Tx.run(() -> ConversationService.findById(sideId).agent.name);
            assertEquals(agentName + "/attachments/" + sideId + "/" + copy.uuid + ".txt", copy.storagePath);
            assertEquals(List.of("notes.txt", "text/plain", "FILE", "false"),
                    List.of(copy.originalFilename, copy.mimeType, copy.kind, String.valueOf(copy.deleted)));
            assertEquals(List.of("A terminal scrolls through the nginx configs.", "openrouter/jf1041/describer"),
                    List.of(copy.videoInterpretation, copy.videoInterpretationModel),
                    "a dedicated model's description comes with the copy, still marked with its model");
            var sideFolder = AgentService.acquireWorkspacePath(agentName, "attachments/" + sideId);
            assertEquals("the nginx configs", Files.readString(sideFolder.resolve(copy.uuid + ".txt")));
            var parentFolder = AgentService.acquireWorkspacePath(agentName, "attachments/" + chat.conversationId());
            assertEquals("the nginx configs", Files.readString(parentFolder.resolve(upload.uuid() + ".txt")),
                    "the parent keeps its own file");
            assertEquals(Arrays.asList(null, null, null), inheritedUsage(sideId),
                    "the parent's replies were paid for there, not again here");
        }
    }

    @Test
    void aSidesCopiedRowsKeepTheTimesTheirRowsWereSentAtAndItsHistoryOpensWhereTheParentsDoes() throws Exception {
        try (var model = HeldModel.replying(_ -> completion(SIDE_REPLY))) {
            var chat = seed(model);
            seedSummaryAndUpload(chat, "They rotated the bot token and registered the webhook again.");

            json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side " + PROMPT)));
            var sideId = sideOf(chat.conversationId());
            AwaitFixture.awaitIdle(sideId);

            var parent = sentAt(chat.conversationId(), Long.MAX_VALUE);
            long through = Tx.run(() -> Conversation.<Conversation>findById(sideId).sideInheritedThrough);
            assertEquals(List.of(parent.getFirst(), parent.get(2), parent.get(3)), sentAt(sideId, through),
                    "the quoted user row and the rows after the summary, each at the time it was sent");
            assertEquals(floor(chat.conversationId()), floor(sideId));
        }
    }

    @Test
    void aSideOfACompactedParentSendsBeforeItsPromptWhatTheParentsNextTurnSendsBeforeItsOwn() throws Exception {
        var next = "And step three?";
        var requests = new CopyOnWriteArrayList<JsonObject>();
        try (var model = HeldModel.replying(request -> {
            requests.add(request);
            return completion(SIDE_REPLY);
        })) {
            var chat = seed(model);
            seedCompactedAtToolRound(chat);

            json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side " + PROMPT)));
            var sideId = sideOf(chat.conversationId());
            AwaitFixture.awaitIdle(sideId);
            assertEquals("started", json(POST("/api/chat/turn", "application/json", turnBody(chat, next)))
                    .get("status").getAsString());
            AwaitFixture.awaitIdle(chat.conversationId());

            assertEquals(2, requests.size(), "the side's call, then the parent's");
            var sideRequest = requests.getFirst();
            var parentRequest = requests.get(1);
            var parentSummary = summaryPart(system(parentRequest));
            var blocks = List.of(parentSummary.split("\n\n"));
            var quote = blocks.get(blocks.indexOf(SessionCompactor.VERBATIM_USER_HEADER) + 1);
            assertEquals("> " + ASKED, quote.substring(quote.indexOf('\n') + 1),
                    "the parent's next turn quotes the user's summarized words");
            assertEquals(parentSummary, summaryPart(system(sideRequest)),
                    "the side's prompt carries the parent's quote and summary as the parent's next turn does");
            var parentWire = wire(parentRequest);
            var sideWire = wire(sideRequest);
            var parentHistory = parentWire.indexOf("user " + next);
            assertEquals(List.of("user " + SessionCompactor.LEADING_USER_NOTE, "assistant ", "tool " + TOOL_RESULT,
                    "assistant " + ROUND_REPLY), parentWire.subList(1, parentHistory),
                    "a request never opens on a tool call: the turn says first where the earlier messages went");
            var parentMessages = parentRequest.getAsJsonArray("messages");
            assertEquals(JsonParser.parseString(TOOL_CALL), parentMessages.get(2).getAsJsonObject()
                    .getAsJsonArray("tool_calls").get(0), "the parent's next turn sends the round's call");
            assertEquals("call_1", parentMessages.get(3).getAsJsonObject().get("tool_call_id").getAsString(),
                    "and the result names it");
            assertEquals(messages(parentRequest, 1, parentHistory),
                    messages(sideRequest, 1, sideWire.indexOf("user " + PROMPT)),
                    "the side's history is the parent's next turn's, its tool call and result included");
        }
    }

    @Test
    void aSideCarriesOnlyTheRowsTheParentsNextTurnWouldLoad() throws Exception {
        try (var model = HeldModel.replying(_ -> completion(SIDE_REPLY))) {
            var chat = seed(model);
            ConfigService.set(ConversationService.KEY_GLOBAL_MAX, "2");
            json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side " + PROMPT)));
            var whole = sideOf(chat.conversationId());
            AwaitFixture.awaitIdle(whole);
            ConfigService.set(ConversationService.KEY_GLOBAL_MAX, "1");
            json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side " + PROMPT)));
            var cut = sideIds(chat.conversationId()).getLast();
            sides.add(cut);
            AwaitFixture.awaitIdle(cut);

            assertEquals(List.of("user " + ASKED, "assistant " + ANSWERED), inherited(whole));
            assertEquals(List.of("assistant " + ANSWERED), inherited(cut), "a limit of one leaves the oldest out");
        }
    }

    @Test
    void aSideOfAParentCompactedWithAQuoteBudgetQuotesTheUsersSummarizedWordsExactlyAsTheParentsNextTurnDoes()
            throws Exception {
        var turns = new CopyOnWriteArrayList<JsonObject>();
        try (var model = summarizing(turns)) {
            ConfigService.set(SessionCompactor.VERBATIM_USER_TOKENS_KEY, "1000");
            var chat = compactedParent(model);
            var parentLoads = loaded(chat.conversationId());

            var sideId = startSide(chat);
            nextTurn(chat);

            assertEquals(2, turns.size(), "the side's call, then the parent's");
            var parentSystem = system(turns.get(1));
            var steered = ConversationQueue.SteerForm.ASK.content(MAY);
            var quote = SessionCompactor.VERBATIM_USER_HEADER + "\n\n" + quoted(chat, ASKED, ASKED) + "\n\n"
                    + quoted(chat, CHECKED, CHECKED) + "\n\n" + quoted(chat, steered, MAY);
            assertEquals(quote + "\n\n" + summarySection(chat.conversationId()), summaryPart(parentSystem),
                    "the parent's next turn quotes each summarized request in the operator's own words, the steered Ask "
                            + "without its framing and the included answer not at all, then reads the summary");
            assertEquals(summaryPart(parentSystem), summaryPart(system(turns.getFirst())),
                    "the side's first turn quotes and reads exactly the same");
            assertEquals(List.of("user " + ASKED, "user " + CHECKED, "user " + steered), behindFloor(sideId),
                    "of the summarized rows the side carries only the requests the quote reads");
            var sideLoads = new ArrayList<>(parentLoads);
            sideLoads.addAll(List.of("user " + PROMPT, "assistant " + SIDE_REPLY));
            assertEquals(sideLoads, loaded(sideId), "and loads none of them, as the parent loads none");
        }
    }

    @Test
    void aSideCarriesOnlyTheSummarizedRequestsTheQuoteBudgetReachesAndCutsTheLastOneAsTheParentDoes() throws Exception {
        var turns = new CopyOnWriteArrayList<JsonObject>();
        try (var model = summarizing(turns)) {
            var chat = compactedParent(model);
            // Newest first at four characters a token: MAY, then CHECKED, the included answer between them passed over.
            int throughChecked = MAY.length() / 4 + CHECKED.length() / 4;
            ConfigService.set(SessionCompactor.VERBATIM_USER_TOKENS_KEY, String.valueOf(throughChecked));
            var exact = startSide(chat);
            nextTurn(chat);
            ConfigService.set(SessionCompactor.VERBATIM_USER_TOKENS_KEY, String.valueOf(throughChecked + 1));
            var past = startSide(chat);
            nextTurn(chat);
            nextTurn(new Seeded(chat.agentId(), past));

            assertEquals(5, turns.size(), "each side's call, each followed by the parent's, then the side's second");
            var steered = ConversationQueue.SteerForm.ASK.content(MAY);
            assertEquals(SessionCompactor.VERBATIM_USER_HEADER + "\n\n" + quoted(chat, CHECKED, CHECKED) + "\n\n"
                            + quoted(chat, steered, MAY), quote(system(turns.get(1))),
                    "a budget that ends on a request quotes it whole and none before it");
            assertEquals(quote(system(turns.get(1))), quote(system(turns.getFirst())));
            assertEquals(List.of("user " + CHECKED, "user " + steered), behindFloor(exact));
            assertEquals(SessionCompactor.VERBATIM_USER_HEADER + "\n\n"
                            + quoted(chat, ASKED, "Wh\n[… 21 of 25 characters left out …]\ne?") + "\n\n"
                            + quoted(chat, CHECKED, CHECKED) + "\n\n" + quoted(chat, steered, MAY),
                    quote(system(turns.get(3))), "one token more quotes the next request cut to four characters");
            assertEquals(quote(system(turns.get(3))), quote(system(turns.get(2))),
                    "the side cuts it as the parent does");
            assertEquals(List.of("user " + ASKED, "user " + CHECKED, "user " + steered), behindFloor(past),
                    "the side carries the cut request whole");
            assertEquals(summaryPart(system(turns.get(3))), summaryPart(system(turns.get(4))),
                    "the side's second turn still quotes and reads what the parent's does");
        }
    }

    @Test
    void aCompactionInASideQuotesTheRequestsItCopiedFromTheParentInTheOperatorsWordsAtTheTimesTheyWereSent()
            throws Exception {
        var turns = new CopyOnWriteArrayList<JsonObject>();
        var summaries = new CopyOnWriteArrayList<JsonObject>();
        try (var model = summarizing(turns, summaries, LONG_REPLY)) {
            var compacted = compactedSide(model, () -> { });

            assertEquals(2, summaries.size(), "the parent's summary call, then the side's");
            var sideCompaction = summaries.get(1);
            assertEquals(SessionCompactor.VERBATIM_USER_HEADER + "\n\n" + copiedRequests(compacted.parent()),
                    quote(system(sideCompaction)),
                    "the side's compaction sends its turn's prompt, which quotes the requests it copied from the parent "
                            + "in the operator's own words, at the times they were sent there");
            var sent = wire(sideCompaction);
            assertEquals(List.of("user " + KEPT, "assistant Moved.", compacted.parentAck(), "user " + PROMPT,
                            "assistant " + LONG_REPLY), sent.subList(1, sent.size() - 1),
                    "and summarizes the side's own rows up to its latest request, none of the copied ones");
            assertEquals(3, turns.size(), "the side's first turn, its second, then the one after its compaction");
            assertEquals(quoteAfterTheSidesCompaction(compacted), quote(system(turns.getLast())),
                    "the side's next turn still quotes the copied requests, then the ones of its own it summarized");
        }
    }

    @Test
    void aCompactionInASideThatFallsBackToTheTranscriptLeavesItsNextTurnQuotingTheCopiedRequestsAtTheTimesTheyWereSent()
            throws Exception {
        var turns = new CopyOnWriteArrayList<JsonObject>();
        var summaries = new CopyOnWriteArrayList<JsonObject>();
        var callATool = new AtomicBoolean();
        try (var model = summarizing(turns, summaries, LONG_REPLY, callATool)) {
            var compacted = new AtomicReference<CompactedSide>();
            var retries = EventLogger.captureMatchingForTest(
                    e -> e.message().startsWith("Compaction reply for conversation "),
                    _ -> compacted.set(compactedSide(model, () -> callATool.set(true))));

            assertEquals(List.of("INFO compaction Compaction reply for conversation "
                            + compacted.get().side().conversationId() + " called a tool; retrying without tools"),
                    retries.stream().map(e -> e.level() + " " + e.category() + " " + e.message()).toList(),
                    "the side's summary call on its turn's request got a tool call back, and retried on the transcript");
            assertEquals(3, summaries.size(),
                    "the parent's summary call, the side's on its turn's request, then the side's fallback");
            assertTrue(carriesTools(summaries.get(1)), "test precondition: the side's call carried its turn's tools");
            var fallback = summaries.get(2);
            var last = wire(fallback).getLast();
            assertEquals(List.of(false, true, 0L), List.of(carriesTools(fallback),
                            last.startsWith("user ") && last.endsWith(SessionCompactor.TRANSCRIPT_END),
                            toolCallBlocks(fallback)),
                    "the fallback is a transcript request: no tools, a last user message ending the transcript, and no "
                            + "tool-call block");
            assertEquals(3, turns.size(), "the side's first turn, its second, then the one after its compaction");
            assertEquals(quoteAfterTheSidesCompaction(compacted.get()), quote(system(turns.getLast())),
                    "the side's next turn quotes the requests it copied from the parent, at the times they were sent "
                            + "there, then the ones of its own it summarized");
        }
    }

    @Test
    void aSideOfAParentCompactedWithNoQuoteBudgetCarriesNoSummarizedRowAndQuotesNothing() throws Exception {
        var turns = new CopyOnWriteArrayList<JsonObject>();
        try (var model = summarizing(turns)) {
            ConfigService.set(SessionCompactor.VERBATIM_USER_TOKENS_KEY, "0");
            var chat = compactedParent(model);

            var sideId = startSide(chat);
            nextTurn(chat);

            assertEquals(2, turns.size(), "the side's call, then the parent's");
            assertEquals(summarySection(chat.conversationId()), summaryPart(system(turns.get(1))),
                    "the parent's next turn reads the summary unquoted");
            assertEquals(summaryPart(system(turns.get(1))), summaryPart(system(turns.getFirst())), "and so does the side");
            assertEquals(floor(chat.conversationId()), floor(sideId), "the side's floor is the parent's");
            assertEquals(List.of(), behindFloor(sideId), "and it carries none of the summarized rows");
        }
    }

    @Test
    void aSideOfAParentNeverCompactedSendsNoQuoteAndNoSummaryAsTheParentsNextTurnSendsNone() throws Exception {
        var turns = new CopyOnWriteArrayList<JsonObject>();
        try (var model = summarizing(turns)) {
            ConfigService.set(SessionCompactor.VERBATIM_USER_TOKENS_KEY, "1000");
            var chat = AppClock.callWith(SUB_MICROSECOND, () -> seed(model));

            var sideId = startSide(chat);
            nextTurn(chat);

            assertEquals(2, turns.size(), "the side's call, then the parent's");
            assertEquals(List.of("", ""), List.of(summaryPart(system(turns.getFirst())), summaryPart(system(turns.get(1)))),
                    "neither prompt carries a quote, a summary or the search note");
            assertNull(floor(sideId), "a side of a parent with no floor gets none");
            assertEquals(List.of("user " + ASKED, "assistant " + ANSWERED, "user " + PROMPT, "assistant " + SIDE_REPLY),
                    loaded(sideId));
        }
    }

    @Test
    void theSideListShowsASideRunningWhileItsTurnRunsThenFailedWithTheFailedTurnsReason() throws Exception {
        var detail = "upstream-request-" + UUID.randomUUID().toString().substring(0, 8);
        try (var model = new HeldModel((held, exchange, _) -> {
            held.awaitRelease();
            refuse(exchange, detail);
        })) {
            var chat = seed(model);
            var heard = new CopyOnWriteArrayList<Object>();
            var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
                if (NotificationBus.BUS_CONVERSATION_SIDES.equals(type)) heard.add(data.get("conversationId"));
            });
            List<Object> heardOnStart;
            JsonArray whileRunning;
            Instant startedAt;
            long sideId;
            try {
                json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side " + PROMPT)));
                sideId = sideOf(chat.conversationId());
                assertTrue(model.called.await(30, TimeUnit.SECONDS), "the side's turn never called the model");
                AwaitFixture.await().until(() -> !heard.isEmpty());
                heardOnStart = List.copyOf(heard);
                startedAt = ConversationQueue.runningSince(sideId);
                whileRunning = jsonArray(GET("/api/conversations/" + chat.conversationId() + "/sides"));
                model.release();
                AwaitFixture.awaitIdle(sideId);
                AwaitFixture.await().until(() -> heard.size() >= 2);
            } finally {
                unsubscribe.run();
            }
            var afterwards = jsonArray(GET("/api/conversations/" + chat.conversationId() + "/sides"));

            var running = new JsonArray();
            running.add(sideJson(sideId, PROMPT, "running", startedAt.toString(), null));
            assertEquals(running, whileRunning);
            var reason = LlmErrorTemplates.forFailure(new LlmErrorTemplates.Failure(
                    LlmErrorTemplates.Remedy.UNCLASSIFIED, model.provider, HeldModel.MODEL, null, null)).whatBroke();
            assertEquals(1, afterwards.size());
            var failed = afterwards.get(0).getAsJsonObject();
            assertEquals(List.of("failed", reason), List.of(failed.get("state").getAsString(),
                    failed.get("reason").getAsString()));
            assertFalse(afterwards.toString().contains(detail), afterwards.toString());
            assertEquals(List.of(chat.conversationId()), heardOnStart,
                    "another page open on the parent heard the side start, while its turn still ran");
            assertEquals(List.of(chat.conversationId(), chat.conversationId()), heard,
                    "the parent's page heard the side end");
        }
    }

    @Test
    void aSidesStateComesFromItsOwnRowsWhenNothingElseSaysIt() {
        var parent = Tx.run(() -> {
            var agent = AgentService.create("side-states-" + UUID.randomUUID().toString().substring(0, 8),
                    "no-such-provider", "no-model");
            return ConversationService.create(agent, "web", "admin");
        });
        var empty = seedSide(parent, "empty");
        var unanswered = seedSide(parent, "unanswered", "user Is it up?");
        var midTools = seedSide(parent, "mid-tools", "user Check it.", "tools Checking.");
        var stopped = seedSide(parent, "stopped", "user Check it.", "stop Stopped.");
        var answered = seedSide(parent, "answered", "user Is it up?", "assistant It is up.");

        var listed = jsonArray(GET("/api/conversations/" + parent.id + "/sides"));

        var expected = new JsonArray();
        expected.add(sideJson(answered.id(), "answered", "answered", answered.lastAt(), null));
        expected.add(sideJson(stopped.id(), "stopped", "failed", stopped.lastAt(), SideConversations.STOPPED));
        expected.add(sideJson(midTools.id(), "mid-tools", "failed", midTools.lastAt(), SideConversations.NO_REPLY));
        expected.add(sideJson(unanswered.id(), "unanswered", "failed", unanswered.lastAt(), SideConversations.NO_REPLY));
        expected.add(sideJson(empty.id(), "empty", "failed", empty.lastAt(), SideConversations.NO_REPLY));
        assertEquals(expected, listed);
        assertEquals("[]", getContent(GET("/api/conversations/" + answered.id() + "/sides")), "a side's own list");
        assertIsNotFound(GET("/api/conversations/999999/sides"));
    }

    @Test
    void deletingASideTakesItOffItsParentsListAndTellsTheParentsPage() {
        var parent = Tx.run(() -> {
            var agent = AgentService.create("side-delete-" + UUID.randomUUID().toString().substring(0, 8),
                    "no-such-provider", "no-model");
            return ConversationService.create(agent, "web", "admin");
        });
        var kept = seedSide(parent, "kept", "user Is it up?", "assistant It is up.");
        var deleted = seedSide(parent, "deleted", "user Is it down?", "assistant It is not.");
        var heard = new CopyOnWriteArrayList<Object>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_CONVERSATION_SIDES.equals(type)) heard.add(data.get("conversationId"));
        });
        try {
            assertIsOk(DELETE("/api/conversations/" + deleted.id()));
        } finally {
            unsubscribe.run();
        }

        var expected = new JsonArray();
        expected.add(sideJson(kept.id(), "kept", "answered", kept.lastAt(), null));
        assertEquals(expected, jsonArray(GET("/api/conversations/" + parent.id + "/sides")));
        assertEquals(List.of(parent.id), heard);
    }

    @Test
    void deletingTheParentLeavesItsSidesWhichNameItAsDeleted() {
        var parent = Tx.run(() -> {
            var agent = AgentService.create("side-orphan-" + UUID.randomUUID().toString().substring(0, 8),
                    "no-such-provider", "no-model");
            var conversation = ConversationService.create(agent, "web", "admin");
            ConversationService.appendUserMessage(conversation, ASKED);
            return conversation;
        });
        var side = seedSide(parent, "kept", "user Is it up?", "assistant It is up.");
        Tx.run(() -> {
            Conversation row = Conversation.findById(side.id());
            row.sideOfTitle = ASKED;
            row.save();
        });

        assertIsOk(DELETE("/api/conversations/" + parent.id));

        var view = json(GET("/api/conversations/" + side.id()));
        assertEquals(parentJson(parent.id, ASKED, true), view.get("sideOf"));
        assertEquals(List.of("user Is it up?", "assistant It is up."), transcript(side.id()));
    }

    @Test
    void theConversationsListFiltersSidesAndNamesEachOnesParent() {
        var parent = Tx.run(() -> {
            var agent = AgentService.create("side-list-" + UUID.randomUUID().toString().substring(0, 8),
                    "no-such-provider", "no-model");
            var conversation = ConversationService.create(agent, "web", "admin");
            ConversationService.appendUserMessage(conversation, ASKED);
            return conversation;
        });
        var side = seedSide(parent, "the side", "user Is it up?");

        var onlySides = jsonArray(GET("/api/conversations?side=true"));
        var noSides = jsonArray(GET("/api/conversations?side=false"));
        var both = jsonArray(GET("/api/conversations"));

        assertEquals(List.of(side.id()), ids(onlySides));
        assertEquals(parentJson(parent.id, ASKED, false), onlySides.get(0).getAsJsonObject().get("sideOf"));
        assertEquals(List.of(parent.id), ids(noSides));
        assertFalse(noSides.get(0).getAsJsonObject().has("sideOf"), "a conversation that is no side names no parent");
        assertEquals(List.of(side.id(), parent.id), ids(both));
    }

    @Test
    void aSideIsNeverTheConversationAMessageNamingNoneLandsIn() {
        var parent = Tx.run(() -> {
            var agent = AgentService.create("side-peer-" + UUID.randomUUID().toString().substring(0, 8),
                    "no-such-provider", "no-model");
            return ConversationService.create(agent, "web", "admin");
        });
        seedSide(parent, "newer", "user Is it up?");

        var found = Tx.run(() -> ConversationService.findOrCreate(ConversationService.findById(parent.id).agent,
                "web", "admin").id);

        assertEquals(parent.id, found);
    }

    @Test
    void aSideWithoutAPromptOrAConversationOfChatsOwnStartsNothingAndSaysWhy() {
        var seeded = Tx.run(() -> {
            var agent = AgentService.create("side-refused-" + UUID.randomUUID().toString().substring(0, 8),
                    "no-such-provider", "no-model");
            agent.enabled = true;
            agent.save();
            var web = ConversationService.create(agent, "web", "admin");
            var telegram = ConversationService.create(agent, "telegram", "4242");
            return new long[] {agent.id, web.id, telegram.id};
        });
        var web = new Seeded(seeded[0], seeded[1]);
        var telegram = new Seeded(seeded[0], seeded[2]);

        var bare = json(POST("/api/chat/turn", "application/json", turnBody(web, "/side")));
        var blank = json(POST("/api/chat/turn", "application/json", turnBody(web, "/side    ")));
        var channels = json(POST("/api/chat/turn", "application/json", turnBody(telegram, "/side " + PROMPT)));
        var newChat = json(POST("/api/chat/turn", "application/json",
                "{\"agentId\": %d, \"message\": \"/side %s\"}".formatted(web.agentId(), PROMPT)));

        assertEquals(commandAnswer(web.conversationId(), SideConversations.USAGE), bare);
        assertEquals(commandAnswer(web.conversationId(), SideConversations.USAGE), blank);
        assertEquals(commandAnswer(telegram.conversationId(), SideConversations.NOT_CHATS_OWN), channels);
        assertEquals(commandAnswer(null, SideConversations.NO_CONVERSATION), newChat);
        assertEquals(List.of(), sideIds(web.conversationId()));
        assertEquals(List.of(), sideIds(telegram.conversationId()));
        assertEquals(2L, (long) Tx.run(() -> Conversation.count("agent.id = ?1", web.agentId())),
                "no conversation was created");
    }

    @Test
    void aSideOnAChannelSaysSidesAreWebChatsAndAGuestIsRefusedFirst() {
        var telegram = Tx.run(() -> {
            var agent = AgentService.create("side-channel-" + UUID.randomUUID().toString().substring(0, 8),
                    "no-such-provider", "no-model");
            return ConversationService.create(agent, "telegram", "4242");
        });
        for (var channel : List.of("telegram", "slack", "whatsapp", "voice")) {
            var owner = Tx.run(() -> Commands.execute(Commands.Command.SIDE, ConversationService.findById(telegram.id)
                    .agent, channel, "4242", ConversationService.findById(telegram.id), PROMPT, true));
            assertEquals(List.of(SideConversations.WEB_ONLY, "false"),
                    List.of(owner.responseText(), String.valueOf(owner.saved())), channel);
            assertNull(owner.side(), channel);
        }
        var guest = Tx.run(() -> Commands.execute(Commands.Command.SIDE, ConversationService.findById(telegram.id)
                .agent, "telegram", "4242", ConversationService.findById(telegram.id), PROMPT, false));

        assertEquals("Only the operator can use this command.", guest.responseText());
        assertEquals(List.of(), transcript(telegram.id));
        assertEquals(List.of(), sideIds(telegram.id));
    }


    @Test
    void aSideStartedWhileALongReplyRunsStillCarriesTheRowsBeforeItUpToTheLimit() throws Exception {
        var running = "Walk through every webhook log line from last night.";
        try (var model = new HeldModel((held, exchange, request) -> {
            if (wire(request).contains("user " + running)) {
                held.awaitRelease();
                LlmReplyFixture.send(exchange, completion("The walk-through."));
                return;
            }
            LlmReplyFixture.send(exchange, completion(SIDE_REPLY));
        })) {
            var chat = seed(model);
            assertEquals("started", json(POST("/api/chat/turn", "application/json", turnBody(chat, running)))
                    .get("status").getAsString());
            assertTrue(model.called.await(30, TimeUnit.SECONDS), "the parent's turn never called the model");
            ConfigService.set(ConversationService.KEY_GLOBAL_MAX, "2");

            json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side " + PROMPT)));
            var sideId = sideOf(chat.conversationId());
            AwaitFixture.awaitIdle(sideId);
            model.release();
            AwaitFixture.awaitIdle(chat.conversationId());

            assertEquals(List.of("user " + ASKED, "assistant " + ANSWERED), inherited(sideId),
                    "the running turn's request took none of the limit's two places");
        }
    }

    @Test
    void aSideCarriesItsParentsModelThinkingAndToolPicks() throws Exception {
        try (var model = HeldModel.replying(_ -> completion(SIDE_REPLY))) {
            var chat = seed(model);
            Tx.run(() -> {
                Conversation parent = Conversation.findById(chat.conversationId());
                parent.modelProviderOverride = model.provider;
                parent.modelIdOverride = HeldModel.OTHER_MODEL;
                parent.thinkingModeOverride = Conversation.THINKING_OFF;
                parent.enabledToolNames = "[\"datetime\"]";
                parent.save();
            });

            json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side " + PROMPT)));
            var sideId = sideOf(chat.conversationId());
            AwaitFixture.awaitIdle(sideId);

            var picks = Tx.run(() -> {
                Conversation side = Conversation.findById(sideId);
                return List.of(side.modelProviderOverride, side.modelIdOverride, side.thinkingModeOverride,
                        side.enabledToolNames);
            });
            assertEquals(List.of(model.provider, HeldModel.OTHER_MODEL, Conversation.THINKING_OFF, "[\"datetime\"]"),
                    picks);
        }
    }

    @Test
    void aSideOfAParentThatReadOutsideTextIsMarkedAsHavingReadItAndASideOfAnotherIsNot() throws Exception {
        try (var model = HeldModel.replying(_ -> completion(SIDE_REPLY))) {
            var marked = seed(model);
            var plain = seed(model);
            ConversationService.markReadOutsideContent(marked.conversationId());

            json(POST("/api/chat/turn", "application/json", turnBody(marked, "/side " + PROMPT)));
            json(POST("/api/chat/turn", "application/json", turnBody(plain, "/side " + PROMPT)));
            var ofMarked = sideOf(marked.conversationId());
            var ofPlain = sideOf(plain.conversationId());
            AwaitFixture.awaitIdle(ofMarked);
            AwaitFixture.awaitIdle(ofPlain);

            assertEquals(List.of(true, false), Tx.run(() -> List.of(
                    Conversation.<Conversation>findById(ofMarked).readOutsideContent,
                    Conversation.<Conversation>findById(ofPlain).readOutsideContent)));
        }
    }

    @Test
    void aSideCopiesAnUploadThatIsNoFileOfItsParentsOwnAsDeletedUnderAPathOfItsOwn() throws Exception {
        try (var model = HeldModel.replying(_ -> completion(SIDE_REPLY))) {
            var chat = seed(model);
            var agentName = Tx.run(() -> ConversationService.findById(chat.conversationId()).agent.name);
            var staging = AgentService.acquireWorkspacePath(agentName, "attachments/staging");
            Files.createDirectories(staging);
            var missing = UUID.randomUUID().toString();
            var deleted = UUID.randomUUID().toString();
            for (var uuid : List.of(missing, deleted)) Files.writeString(staging.resolve(uuid + ".txt"), uuid);
            Tx.run(() -> {
                Conversation parent = Conversation.findById(chat.conversationId());
                var row = ConversationService.appendUserMessage(parent, "Two notes.", List.of(
                        new AttachmentService.Input(missing, "missing.txt", "text/plain", 36, "file"),
                        new AttachmentService.Input(deleted, "deleted.txt", "text/plain", 36, "file")));
                ConversationService.appendAssistantMessage(parent, "Noted.", null);
                List<MessageAttachment> uploads = MessageAttachment.find("message = ?1", row).fetch();
                for (var attachment : uploads) {
                    if (attachment.uuid.equals(deleted)) AttachmentService.markDeleted(attachment);
                }
                return null;
            });
            var parentFolder = AgentService.acquireWorkspacePath(agentName, "attachments/" + chat.conversationId());
            Files.delete(parentFolder.resolve(missing + ".txt"));

            json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side " + PROMPT)));
            var sideId = sideOf(chat.conversationId());
            AwaitFixture.awaitIdle(sideId);

            var copies = Tx.run(() -> {
                List<MessageAttachment> rows = MessageAttachment.find("message.conversation.id = ?1 ORDER BY id", sideId)
                        .fetch();
                return rows.stream().map(a -> List.of(a.originalFilename, String.valueOf(a.deleted), a.storagePath,
                        agentName + "/attachments/" + sideId + "/" + a.uuid + ".txt")).toList();
            });
            assertEquals(2, copies.size());
            for (var copy : copies) {
                assertEquals(List.of("true", copy.get(3)), List.of(copy.get(1), copy.get(2)), copy.getFirst());
            }
            assertEquals(List.of("deleted.txt", "missing.txt"),
                    copies.stream().map(c -> c.getFirst()).sorted().toList());
            var sideFolder = AgentService.acquireWorkspacePath(agentName, "attachments/" + sideId);
            assertFalse(Files.exists(sideFolder), "no file was copied for an upload the parent has none of");
        }
    }

    @Test
    void aSideCopiesAnUploadSentBeforeItsAgentWasRenamed() throws Exception {
        try (var model = HeldModel.replying(_ -> completion(SIDE_REPLY))) {
            var chat = seed(model);
            var upload = seedSummaryAndUpload(chat, "They rotated the bot token.");
            var renamed = Tx.run(() -> {
                var agent = ConversationService.findById(chat.conversationId()).agent;
                return AgentService.update(agent, agent.name + "-renamed", agent.modelProvider, agent.modelId, true).name;
            });

            json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side " + PROMPT)));
            var sideId = sideOf(chat.conversationId());
            AwaitFixture.awaitIdle(sideId);

            MessageAttachment copy = Tx.run(() -> MessageAttachment.find("message.conversation.id = ?1", sideId).first());
            assertEquals(List.of("false", renamed + "/attachments/" + sideId + "/" + copy.uuid + ".txt"),
                    List.of(String.valueOf(copy.deleted), copy.storagePath));
            var attachments = AgentService.workspacePath(renamed).resolve("attachments");
            assertEquals("the nginx configs", Files.readString(attachments.resolve(sideId + "/" + copy.uuid + ".txt")));
            assertEquals("the nginx configs", Files.readString(attachments.resolve(chat.conversationId() + "/"
                    + upload.uuid() + ".txt")), "the parent keeps its own file");
        }
    }

    @Test
    void deletingTheParentLeavesTheSideItsOwnCopiesOfTheToolImagesItsRowsName() throws Exception {
        try (var model = HeldModel.replying(_ -> completion(SIDE_REPLY))) {
            var chat = seed(model);
            var agent = Tx.run(() -> ConversationService.findById(chat.conversationId()).agent);
            toolImageAgents.add(agent.name);
            long parentId = chat.conversationId();
            var shot = screenshot(agent.name, parentId);
            var bytes = png();
            var snap = ToolContext.withConversation(parentId,
                    () -> ToolImages.save(agent, "shots-snap", bytes, "image/png")).images().getFirst().file();
            var gone = ToolImages.FOLDER + "/screenshot-1700000000999-c" + parentId + ".png";
            var url = "/api/agents/%d/files/".formatted(agent.id);
            var shotResult = "![Screenshot](" + url + shot + ")\n" + ToolImages.fileLine(shot);
            var snapResult = ToolImages.fileLine(snap) + "\n" + ToolImages.fileLine(gone);
            var reply = "![Screenshot](" + url + shot + ")\nThe page shows the webhook form.";
            Tx.run(() -> {
                Conversation parent = Conversation.findById(parentId);
                ConversationService.appendUserMessage(parent, "Screenshot the webhook page.");
                ConversationService.appendAssistantMessage(parent, "Taking it.", "[{\"id\":\"call_1\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"browser\",\"arguments\":\"{}\"}},{\"id\":\"call_2\",\"type\":"
                        + "\"function\",\"function\":{\"name\":\"snap\",\"arguments\":\"{}\"}}]");
                ConversationService.appendToolResult(parent, "call_1", shotResult);
                ConversationService.appendToolResult(parent, "call_2", snapResult);
                ConversationService.appendAssistantMessage(parent, reply, null);
                return null;
            });

            json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side " + PROMPT)));
            var sideId = sideOf(chat.conversationId());
            AwaitFixture.awaitIdle(sideId);
            assertIsOk(DELETE("/api/conversations/" + parentId));

            assertEquals(parentJson(parentId, ASKED, true), json(GET("/api/conversations/" + sideId)).get("sideOf"),
                    "the side still names its deleted parent by the title it recorded at the fork");
            var shotCopy = shot.replace("-c" + parentId + ".", "-c" + sideId + ".");
            var snapCopy = snap.replace("-c" + parentId + ".", "-c" + sideId + ".");
            assertEquals(List.of(
                    "user Screenshot the webhook page.",
                    "assistant Taking it.",
                    "tool ![Screenshot](" + url + shotCopy + ")\n" + ToolImages.fileLine(shotCopy),
                    "tool " + ToolImages.fileLine(snapCopy) + "\n" + ToolImages.fileLine(gone),
                    "assistant ![Screenshot](" + url + shotCopy + ")\nThe page shows the webhook form."),
                    inherited(sideId).subList(2, 7), "the side's rows name its copies; a name with no file stays");
            assertEquals(Stream.of(shotCopy, snapCopy).sorted().toList(), toolImagesOf(agent.name),
                    "the parent's images went with it, and the side's copies stayed");
            var folder = AgentService.workspacePath(agent.name);
            assertArrayEquals(png(), Files.readAllBytes(folder.resolve(shotCopy)));
            assertArrayEquals(png(), Files.readAllBytes(folder.resolve(snapCopy)));

            assertIsOk(DELETE("/api/conversations/" + sideId));
            assertEquals(List.of(), toolImagesOf(agent.name), "the side's copies go with the side");
        }
    }

    @Test
    void aSideWhoseFirstTurnFailedShowsAnsweredOnceALaterPromptInItIsAnswered() throws Exception {
        var calls = new AtomicInteger();
        try (var model = new HeldModel((_, exchange, _) -> {
            if (calls.getAndIncrement() == 0) refuse(exchange, "first-call");
            else LlmReplyFixture.send(exchange, completion(SIDE_REPLY));
        })) {
            var chat = seed(model);
            json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side " + PROMPT)));
            var sideId = sideOf(chat.conversationId());
            AwaitFixture.awaitIdle(sideId);
            var sidesUrl = "/api/conversations/" + chat.conversationId() + "/sides";
            assertEquals("failed", jsonArray(GET(sidesUrl)).get(0).getAsJsonObject().get("state").getAsString(),
                    "the side's first turn failed");

            var again = json(POST("/api/chat/turn", "application/json",
                    turnBody(new Seeded(chat.agentId(), sideId), "Which table was that again?")));
            assertEquals("started", again.get("status").getAsString());
            AwaitFixture.awaitIdle(sideId);

            var side = new JsonArray();
            side.add(sideJson(sideId, PROMPT, "answered", lastReplyAt(sideId), null));
            assertEquals(side, jsonArray(GET(sidesUrl)), "a reply newer than the failure outlives it");
        }
    }

    @Test
    void aSideWhoseFirstTurnCannotStartSaysSoAndIsListedAsFailedUntilItsPromptIsSentAgain() throws Exception {
        var requests = new CopyOnWriteArrayList<JsonObject>();
        try (var model = HeldModel.replying(request -> {
            requests.add(request);
            return completion(SIDE_REPLY);
        })) {
            var chat = seed(model);
            var parentBefore = transcript(chat.conversationId());
            var sidesUrl = "/api/conversations/" + chat.conversationId() + "/sides";
            var sentAt = AppClock.now();
            JsonObject answer;
            var unobserve = failingTheRequestSavesOfSidesOf(chat.conversationId());
            try {
                answer = json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side " + PROMPT)));
            } finally {
                unobserve.run();
            }
            var answeredAt = AppClock.now();
            var sideId = sideOf(chat.conversationId());
            var listed = jsonArray(GET(sidesUrl));

            var expected = commandAnswer(chat.conversationId(), SideConversations.NOT_STARTED);
            expected.add("side", startedJson(sideId, PROMPT, false));
            assertEquals(expected, answer);
            var at = listed.get(0).getAsJsonObject().get("at").getAsString();
            var side = new JsonArray();
            side.add(sideJson(sideId, PROMPT, "failed", at, SideConversations.COULD_NOT_START));
            assertEquals(side, listed);
            assertFalse(Instant.parse(at).isBefore(sentAt) || Instant.parse(at).isAfter(answeredAt),
                    "failed at " + at + ", between " + sentAt + " and " + answeredAt);
            assertEquals(parentBefore, transcript(sideId), "the side holds the copied rows, without its prompt");
            assertEquals(parentBefore, transcript(chat.conversationId()), "nothing was written into the parent");
            assertEquals(List.of(), requests, "no turn called the model");

            var again = json(POST("/api/chat/turn", "application/json",
                    turnBody(new Seeded(chat.agentId(), sideId), PROMPT)));
            assertEquals("started", again.get("status").getAsString());
            AwaitFixture.awaitIdle(sideId);
            var answered = new JsonArray();
            answered.add(sideJson(sideId, PROMPT, "answered", lastReplyAt(sideId), null));
            assertEquals(answered, jsonArray(GET(sidesUrl)));
        }
    }

    @Test
    void aSideCopiesOnlyTheParentsLiveSummaryNotOneAResetSetAsideOrOneMergedIntoAnother() throws Exception {
        try (var model = HeldModel.replying(_ -> completion(SIDE_REPLY))) {
            var chat = seed(model);
            Tx.run(() -> {
                Conversation conversation = Conversation.findById(chat.conversationId());
                List<Message> rows = Message.find("conversation = ?1 ORDER BY id", conversation).fetch();
                var now = AppClock.now();
                segment(conversation, "Before the reset.", now.minus(Duration.ofHours(4)),
                        now.minus(Duration.ofHours(3)), now.minus(Duration.ofHours(3)));
                var live = segment(conversation, "They asked about step two.", rows.getFirst().createdAt,
                        rows.getLast().createdAt, null);
                var merged = segment(conversation, "Merged into the live one.", now.minus(Duration.ofHours(2)),
                        now.minus(Duration.ofMinutes(90)), null);
                merged.mergedIntoId = live.id;
                merged.save();
                conversation.contextSince = now.minus(Duration.ofHours(2));
                conversation.save();
                return null;
            });
            var parentSegments = segmentsOf(chat.conversationId());

            json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side " + PROMPT)));
            var sideId = sideOf(chat.conversationId());
            AwaitFixture.awaitIdle(sideId);

            assertEquals(List.of(parentSegments.get(1)), segmentsOf(sideId),
                    "the side carries the summary the parent's next turn sends, and no context the operator cleared");
        }
    }

    @Test
    void aSideOfAConversationDeletedBeforeItForksStartsNothingAndSaysSo() {
        var parent = Tx.run(() -> {
            var agent = AgentService.create("side-gone-" + UUID.randomUUID().toString().substring(0, 8),
                    "no-such-provider", "no-model");
            var conversation = ConversationService.create(agent, "web", "admin");
            ConversationService.appendUserMessage(conversation, ASKED);
            return conversation;
        });
        var agent = Tx.run(() -> ConversationService.findById(parent.id).agent);
        assertIsOk(DELETE("/api/conversations/" + parent.id));

        var answer = Commands.execute(Commands.Command.SIDE, agent, "web", "admin", parent, PROMPT, true);

        assertEquals(List.of(SideConversations.GONE, "false"),
                List.of(answer.responseText(), String.valueOf(answer.saved())));
        assertNull(answer.side());
        assertEquals(List.of(), sideIds(parent.id));
        assertEquals(0L, (long) Tx.run(() -> Conversation.count("agent.id = ?1", agent.id)), "no side was created");
    }

    @Test
    void deleteAllUnderSideTrueDeletesTheSidesAndKeepsTheirParent() {
        var parent = seedParent("side-delete-all");
        var side = seedSide(parent, "the side", "user Is it up?", "assistant It is up.");

        var response = deleteWithJsonBody("/api/conversations", "{\"filter\": {\"side\": true}}");

        assertIsOk(response);
        assertEquals("{\"deleted\":1}", getContent(response));
        assertEquals(List.of(parent.id), remaining(parent.id, side.id()));
    }

    @Test
    void deleteAllUnderSideFalseDeletesTheParentAndKeepsItsSides() {
        var parent = seedParent("side-delete-rest");
        var side = seedSide(parent, "the side", "user Is it up?", "assistant It is up.");

        var response = deleteWithJsonBody("/api/conversations", "{\"filter\": {\"side\": false}}");

        assertIsOk(response);
        assertEquals("{\"deleted\":1}", getContent(response));
        assertEquals(List.of(side.id()), remaining(parent.id, side.id()));
    }

    // --- helpers ---

    private record Seeded(long agentId, long conversationId) {}

    private record Upload(String uuid, Instant coversFrom, Instant coversTo) {}

    private record SeededSide(long id, String lastAt) {}

    /**
     * The system clock with a part below the microsecond, as Linux's has and macOS's lacks. H2 keeps microseconds, so
     * seeding under it shows on any OS whether a test expects the time the API reads back. Under 500 ns H2 rounds the
     * stored time down, below the one held in memory, so a {@code <} or {@code >=} against an in-memory time, the
     * floor's and the quote's comparisons, fails here as on Linux; a {@code <=} or {@code >} needs 500 ns or more.
     */
    private static final Clock SUB_MICROSECOND = Clock.offset(Clock.systemUTC(), Duration.ofNanos(284));

    /** An agent on {@code model} and its web conversation holding one exchange. */
    private Seeded seed(HeldModel model) {
        return Tx.run(() -> {
            var agent = AgentService.create("side-route-agent-" + UUID.randomUUID().toString().substring(0, 8),
                    model.provider, HeldModel.MODEL);
            agent.enabled = true;
            agent.save();
            var conversation = ConversationService.create(agent, "web", "admin");
            ConversationService.appendUserMessage(conversation, ASKED);
            ConversationService.appendAssistantMessage(conversation, ANSWERED, null,
                    "{\"prompt\":120,\"completion\":9,\"total\":129}", null);
            return new Seeded(agent.id, conversation.id);
        });
    }

    /**
     * Summarizes the parent's rows so far as a compaction would, and adds after them an upload and a reply: the summary
     * becomes the parent's live segment and its floor the upload's row.
     */
    private Upload seedSummaryAndUpload(Seeded chat, String summary) throws IOException {
        var uuid = UUID.randomUUID().toString();
        var agentName = Tx.run(() -> ConversationService.findById(chat.conversationId()).agent.name);
        var staging = AgentService.acquireWorkspacePath(agentName, "attachments/staging");
        Files.createDirectories(staging);
        Files.writeString(staging.resolve(uuid + ".txt"), "the nginx configs");
        return Tx.run(() -> {
            Conversation conversation = Conversation.findById(chat.conversationId());
            List<Message> rows = Message.find("conversation = ?1 ORDER BY id", conversation).fetch();
            var segment = new SessionCompaction();
            segment.conversation = conversation;
            segment.turnCount = 1;
            segment.summaryTokens = summary.length() / 4;
            segment.model = "summary-model";
            segment.summary = summary;
            segment.coversFrom = rows.getFirst().createdAt;
            segment.coversTo = rows.getLast().createdAt;
            segment.save();
            var kept = ConversationService.appendUserMessage(conversation, "Here are the configs.",
                    List.of(new AttachmentService.Input(uuid, "notes.txt", "text/plain", 17, "file")));
            ConversationService.appendAssistantMessage(conversation, "They differ in one block.", null,
                    "{\"prompt\":300,\"completion\":7,\"total\":307}", null);
            conversation.compactionSince = kept.createdAt;
            conversation.save();
            return new Upload(uuid, segment.coversFrom, segment.coversTo);
        });
    }

    /**
     * Summarizes the parent's exchange so far as a compaction would, then adds a tool round and its reply, and puts the
     * floor on the round's call: the cut a compaction at a tool round leaves (JF-236).
     */
    private static void seedCompactedAtToolRound(Seeded chat) {
        Tx.run(() -> {
            Conversation conversation = Conversation.findById(chat.conversationId());
            List<Message> rows = Message.find("conversation = ?1 ORDER BY id", conversation).fetch();
            var segment = new SessionCompaction();
            segment.conversation = conversation;
            segment.turnCount = 1;
            segment.summaryTokens = 10;
            segment.model = "summary-model";
            segment.summary = "They asked about step two, which moved the data to the archive table.";
            segment.coversFrom = rows.getFirst().createdAt;
            segment.coversTo = rows.getLast().createdAt;
            segment.save();
            var call = ConversationService.appendAssistantMessage(conversation, null, TOOL_CALL);
            ConversationService.appendToolResult(conversation, "call_1", TOOL_RESULT);
            ConversationService.appendAssistantMessage(conversation, ROUND_REPLY, null);
            conversation.compactionSince = call.createdAt;
            conversation.save();
        });
    }

    /** A model answering a summary call with a summary and any other with {@link #SIDE_REPLY}, recorded in {@code turns}. */
    private static HeldModel summarizing(List<JsonObject> turns) throws IOException {
        return summarizing(turns, new CopyOnWriteArrayList<>(), SIDE_REPLY);
    }

    /** {@link #summarizing(List)} recording the summary calls in {@code summaries} and answering the others {@code reply}. */
    private static HeldModel summarizing(List<JsonObject> turns, List<JsonObject> summaries, String reply)
            throws IOException {
        return summarizing(turns, summaries, reply, new AtomicBoolean());
    }

    /**
     * {@link #summarizing(List, List, String)} answering the first summary call that carries tools once
     * {@code callATool} is set with a tool call, as a summary model sent the turn's own request may, and clearing it.
     */
    private static HeldModel summarizing(List<JsonObject> turns, List<JsonObject> summaries, String reply,
                                         AtomicBoolean callATool) throws IOException {
        return HeldModel.replying(request -> {
            if (request.toString().contains(SummaryFixture.SUMMARY_REQUEST_MARK)) {
                summaries.add(request);
                if (carriesTools(request) && callATool.compareAndSet(true, false)) return TOOL_CALL_COMPLETION;
                return completion(SummaryFixture.asSummary("Move the rest of the year."));
            }
            turns.add(request);
            return completion(reply);
        });
    }

    private static boolean carriesTools(JsonObject request) {
        return request.get("tools") instanceof JsonArray tools && !tools.isEmpty();
    }

    /**
     * {@link #seed}'s chat, then {@link #CHECKED}, {@link #MAY} steered into a turn as an Ask and a side's answer the
     * operator included, each answered at length, then {@link #KEPT} answered, all with a part below the microsecond;
     * then {@code /compact}, which, keeping no tail, summarizes every row before the latest request.
     */
    private Seeded compactedParent(HeldModel model) {
        return compactedParent(model, SUB_MICROSECOND);
    }

    /** {@link #compactedParent(HeldModel)} with its rows saved at {@code clock}'s time. */
    private Seeded compactedParent(HeldModel model, Clock clock) {
        var chat = AppClock.callWith(clock, () -> {
            var seeded = seed(model);
            Tx.run(() -> {
                Conversation conversation = Conversation.findById(seeded.conversationId());
                ConversationService.appendUserMessage(conversation, CHECKED);
                ConversationService.appendAssistantMessage(conversation, LONG_REPLY, null);
                ConversationService.appendSteeredMessage(conversation,
                        new ConversationQueue.Steered(MAY, ConversationQueue.SteerForm.ASK, AppClock.now(), null));
                ConversationService.appendAssistantMessage(conversation, LONG_REPLY, null);
                ConversationService.appendUserMessage(conversation, INCLUDED_LINE, null, null, INCLUDED);
                ConversationService.appendAssistantMessage(conversation, LONG_REPLY, null);
                ConversationService.appendUserMessage(conversation, KEPT);
                ConversationService.appendAssistantMessage(conversation, "Moved.", null);
                return null;
            });
            return seeded;
        });
        ConfigService.set(SessionCompactor.FORCED_KEEP_PERCENT_KEY, "0");
        var ack = json(POST("/api/chat/turn", "application/json", turnBody(chat, "/compact"))).get("content")
                .getAsString();
        assertTrue(ack.startsWith("> Conversation Compacted"), "test precondition: " + ack);
        assertEquals(List.of("user " + KEPT, "assistant Moved.", "assistant " + ack), loaded(chat.conversationId()),
                "test precondition: the summary ends before the latest request");
        return chat;
    }

    /** A parent {@link #compactedSide} compacted, its side, and the parent's last loaded row, its {@code /compact} ack. */
    private record CompactedSide(Seeded parent, Seeded side, String parentAck) {}

    /**
     * {@link #compactedParent} under a quote budget with its rows saved an hour back, so that a copied request dated at
     * the side's own time would show another minute in the quote; then a side of it, given a second turn, compacted with
     * {@code /compact} once {@code beforeCompact} has run, and given one more. {@code model} replies
     * {@link #LONG_REPLY}, so that the side's own rows reach {@code /compact}'s summary minimum as the parent's do.
     */
    private CompactedSide compactedSide(HeldModel model, Runnable beforeCompact) {
        ConfigService.set(SessionCompactor.VERBATIM_USER_TOKENS_KEY, "1000");
        var chat = compactedParent(model, Clock.offset(SUB_MICROSECOND, Duration.ofHours(-1)));
        var parentAck = loaded(chat.conversationId()).getLast();
        var side = new Seeded(chat.agentId(), startSide(chat));
        nextTurn(side);
        beforeCompact.run();
        var ack = json(POST("/api/chat/turn", "application/json", turnBody(side, "/compact"))).get("content")
                .getAsString();
        assertTrue(ack.startsWith("> Conversation Compacted"), "test precondition: " + ack);
        nextTurn(side);
        return new CompactedSide(chat, side, parentAck);
    }

    /** The requests a side of {@code chat} copies as a quote shows them: the operator's words, at the parent's times. */
    private static String copiedRequests(Seeded chat) {
        var steered = ConversationQueue.SteerForm.ASK.content(MAY);
        return quoted(chat, ASKED, ASKED) + "\n\n" + quoted(chat, CHECKED, CHECKED) + "\n\n" + quoted(chat, steered, MAY);
    }

    /** What the side's turn after its compaction quotes: the copied requests, then the ones of its own it summarized. */
    private static String quoteAfterTheSidesCompaction(CompactedSide compacted) {
        return SessionCompactor.VERBATIM_USER_HEADER + "\n\n" + copiedRequests(compacted.parent()) + "\n\n"
                + quoted(compacted.parent(), KEPT, KEPT) + "\n\n" + quoted(compacted.side(), PROMPT, PROMPT);
    }

    /** How many of {@code request}'s messages are a tool call or a tool's result. */
    private static long toolCallBlocks(JsonObject request) {
        return request.getAsJsonArray("messages").asList().stream().map(JsonElement::getAsJsonObject)
                .filter(m -> m.get("tool_calls") instanceof JsonArray calls && !calls.isEmpty()
                        || "tool".equals(m.get("role").getAsString()))
                .count();
    }

    /**
     * Fails each turn of a side of {@code parentId} as it comes to save its request, as a database that cannot be written
     * does, until the handle returned is run.
     */
    private static Runnable failingTheRequestSavesOfSidesOf(long parentId) {
        return AgentRunner.observeRequestSavesForTest(id -> {
            var sideOf = Tx.run(() -> ConversationService.findById(id).sideOfId);
            if (sideOf != null && sideOf == parentId) {
                throw new IllegalStateException("the request could not be saved (test)");
            }
        });
    }

    /** Starts a side of {@code chat} on {@link #PROMPT} and waits for its first turn to end; the side's id. */
    private long startSide(Seeded chat) {
        var before = sideIds(chat.conversationId());
        json(POST("/api/chat/turn", "application/json", turnBody(chat, "/side " + PROMPT)));
        var started = new ArrayList<>(sideIds(chat.conversationId()));
        started.removeAll(before);
        assertEquals(1, started.size(), "one side started");
        sides.addAll(started);
        AwaitFixture.awaitIdle(started.getFirst());
        return started.getFirst();
    }

    /** Sends {@link #NEXT} to {@code chat}'s conversation and waits for its turn to end. */
    private void nextTurn(Seeded chat) {
        assertEquals("started", json(POST("/api/chat/turn", "application/json", turnBody(chat, NEXT)))
                .get("status").getAsString());
        AwaitFixture.awaitIdle(chat.conversationId());
    }

    /**
     * A request of {@code chat}'s conversation as a quote shows it: the minute its row holding {@code content} was saved
     * at, read back, then each line of {@code words} behind "> ", an empty one as ">" alone.
     */
    private static String quoted(Seeded chat, String content, String words) {
        var savedAt = Tx.run(() -> {
            Message row = Message.find("conversation.id = ?1 AND content = ?2", chat.conversationId(), content).first();
            return row.createdAt;
        });
        var zone = TimezoneResolver.appZone();
        return "[" + DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(zone).format(savedAt) + ", "
                + zone.getId() + "]\n"
                + words.lines().map(line -> line.isEmpty() ? ">" : "> " + line).collect(Collectors.joining("\n"));
    }

    /** The quote of the user's summarized words a system prompt carries, up to the summary; empty when none. */
    private static String quote(String system) {
        int from = system.indexOf(SessionCompactor.VERBATIM_USER_HEADER);
        if (from < 0) return "";
        return system.substring(from, system.indexOf("\n\n" + SessionCompactor.PRIOR_SUMMARY_HEADER, from));
    }

    /** What a turn's prompt reads of {@code conversationId}'s one live summary: the header, then it under its label. */
    private static String summarySection(long conversationId) {
        return Tx.run(() -> {
            var live = SessionCompaction.findLive(ConversationService.findById(conversationId));
            assertEquals(1, live.size(), "one live summary");
            var segment = live.getFirst();
            return SessionCompactor.PRIOR_SUMMARY_HEADER + "\n\n" + SessionCompactor.segmentLabel(segment) + "\n\n"
                    + segment.summary.strip();
        });
    }

    /** {@code conversationId}'s rows before its floor, which none of its turns loads, as "role text"; none without one. */
    private static List<String> behindFloor(long conversationId) {
        return Tx.run(() -> {
            Conversation conversation = Conversation.findById(conversationId);
            if (conversation.compactionSince == null) return List.<String>of();
            List<Message> rows = Message.find("conversation = ?1 AND createdAt < ?2 ORDER BY createdAt, id", conversation,
                    conversation.compactionSince).fetch();
            return rows.stream().map(m -> m.role + " " + m.content).toList();
        });
    }

    /** A summary segment of {@code conversation}, compacted at {@code compactedAt}, or now when null. */
    private static SessionCompaction segment(Conversation conversation, String summary, Instant from, Instant to,
                                             Instant compactedAt) {
        var segment = new SessionCompaction();
        segment.compactedAt = compactedAt;
        segment.conversation = conversation;
        segment.turnCount = 1;
        segment.summaryTokens = 10;
        segment.model = "summary-model";
        segment.summary = summary;
        segment.coversFrom = from;
        segment.coversTo = to;
        segment.save();
        return segment;
    }

    /** {@code conversationId}'s summary segments by id, as "summary | model | coversFrom - coversTo". */
    private static List<String> segmentsOf(long conversationId) {
        return Tx.run(() -> {
            List<SessionCompaction> rows = SessionCompaction.find("conversation.id = ?1 ORDER BY id", conversationId)
                    .fetch();
            return rows.stream().map(s -> s.summary + " | " + s.model + " | " + s.coversFrom + " - " + s.coversTo)
                    .toList();
        });
    }

    /** The part of a system prompt a compaction adds: from its first note or header to the end. */
    private static String summaryPart(String system) {
        var at = Stream.of(SessionCompactor.SEARCHABLE_NOTE, SessionCompactor.VERBATIM_USER_HEADER,
                        SessionCompactor.PRIOR_SUMMARY_HEADER)
                .mapToInt(system::indexOf).filter(i -> i >= 0).min().orElse(system.length());
        return system.substring(at);
    }

    private static String system(JsonObject request) {
        return request.getAsJsonArray("messages").get(0).getAsJsonObject().get("content").getAsString();
    }

    /**
     * A side of {@code parent} titled {@code title}, holding {@code rows} as "role text": {@code tools} is a reply that
     * called a tool, {@code stop} a stop marker.
     */
    private SeededSide seedSide(Conversation parent, String title, String... rows) {
        var seeded = AppClock.callWith(SUB_MICROSECOND, () -> Tx.run(() -> {
            Conversation owner = Conversation.findById(parent.id);
            var conversation = ConversationService.create(owner.agent, "web", "admin");
            conversation.sideOfId = parent.id;
            conversation.preview = title;
            conversation.save();
            Long lastMessageId = null;
            for (var row : rows) {
                var cut = row.indexOf(' ');
                var role = row.substring(0, cut);
                var text = row.substring(cut + 1);
                var message = switch (role) {
                    case "user" -> ConversationService.appendUserMessage(conversation, text);
                    case "assistant" -> ConversationService.appendAssistantMessage(conversation, text, null);
                    case "tools" -> ConversationService.appendAssistantMessage(conversation, text,
                            "[{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"noop\",\"arguments\":\"{}\"}}]");
                    case "stop" -> {
                        var marker = ConversationService.appendAssistantMessage(conversation, text, null);
                        marker.messageKind = ConversationService.MESSAGE_KIND_STOP_MARKER;
                        marker.save();
                        yield marker;
                    }
                    default -> throw new IllegalArgumentException(role);
                };
                lastMessageId = message.id;
            }
            return new SeededRows(conversation.id, lastMessageId);
        }));
        sides.add(seeded.conversationId());
        // The saved time, read in a transaction of its own: the entity's own field keeps the clock's nanoseconds.
        var lastAt = Tx.run(() -> {
            if (seeded.lastMessageId() == null) {
                Conversation conversation = Conversation.findById(seeded.conversationId());
                return conversation.createdAt;
            }
            Message message = Message.findById(seeded.lastMessageId());
            return message.createdAt;
        });
        return new SeededSide(seeded.conversationId(), lastAt.toString());
    }

    private record SeededRows(long conversationId, Long lastMessageId) {}

    private Conversation seedParent(String prefix) {
        return Tx.run(() -> {
            var agent = AgentService.create(prefix + "-" + UUID.randomUUID().toString().substring(0, 8),
                    "no-such-provider", "no-model");
            var conversation = ConversationService.create(agent, "web", "admin");
            ConversationService.appendUserMessage(conversation, ASKED);
            return conversation;
        });
    }

    /** Which of {@code ids} still exist, in the order given. */
    private static List<Long> remaining(long... ids) {
        return Tx.run(() -> Arrays.stream(ids).boxed().filter(id -> Conversation.findById(id) != null)
                .toList());
    }

    /** A browser screenshot saved in a turn of {@code conversationId}, as the screenshot tools save one. */
    private static String screenshot(String agentName, long conversationId) throws IOException {
        var clock = Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L), ZoneOffset.UTC);
        var file = AppClock.callWith(clock, () -> ToolContext.withConversation(conversationId,
                ToolImages::screenshotFile));
        ToolImages.write(agentName, file, png());
        return file;
    }

    private static byte[] png() throws IOException {
        return ToolImagesTest.png(4, 3);
    }

    /** What the agent's tool-images folder holds, as paths in its workspace, sorted. */
    private static List<String> toolImagesOf(String agentName) throws IOException {
        var folder = AgentService.workspacePath(agentName).resolve(ToolImages.FOLDER);
        if (!Files.isDirectory(folder)) return List.of();
        try (var files = Files.list(folder)) {
            return files.map(f -> ToolImages.FOLDER + "/" + f.getFileName()).sorted().toList();
        }
    }

    /** Play's {@code DELETE} helper drops the body; {@code ApiConversationsControllerTest} has the full rationale. */
    private static Response deleteWithJsonBody(String url, String json) {
        var req = newRequest();
        req.method = "DELETE";
        req.contentType = "application/json";
        req.url = url;
        req.path = url;
        req.querystring = "";
        req.body = new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8));
        try {
            var f = FunctionalTest.class.getDeclaredField("savedCookies");
            f.setAccessible(true);
            @SuppressWarnings("unchecked")
            var cookies = (Map<String, Cookie>) f.get(null);
            if (cookies != null) req.cookies = cookies;
        } catch (ReflectiveOperationException _) {
            // An unauthenticated DELETE answers 401, which the assertions then report.
        }
        return makeRequest(req);
    }

    private long sideOf(long parentId) {
        var ids = sideIds(parentId);
        assertEquals(1, ids.size(), "one side started");
        sides.addAll(ids);
        return ids.getFirst();
    }

    private static List<Long> sideIds(long parentId) {
        return Tx.run(() -> {
            List<Conversation> rows = Conversation.find("sideOfId = ?1 ORDER BY id", parentId).fetch();
            return rows.stream().map(c -> c.id).toList();
        });
    }

    private static long lastInheritedId(long sideId) {
        return Tx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 ORDER BY id", sideId).fetch();
            return rows.get(1).id;
        });
    }

    private static String lastReplyAt(long sideId) {
        return Tx.run(() -> {
            Message last = Message.find("conversation.id = ?1 ORDER BY createdAt DESC, id DESC", sideId).first();
            return last.createdAt.toString();
        });
    }

    private static List<String> inherited(long sideId) {
        return Tx.run(() -> {
            Conversation side = Conversation.findById(sideId);
            List<Message> rows = Message.find("conversation = ?1 AND id <= ?2 ORDER BY id", side,
                    side.sideInheritedThrough).fetch();
            return rows.stream().map(m -> m.role + " " + m.content).toList();
        });
    }

    /** The rows a turn of {@code conversationId} loads, as "role text". */
    private static List<String> loaded(long conversationId) {
        return Tx.run(() -> ConversationService.loadRecentMessages(ConversationService.findById(conversationId)).stream()
                .map(m -> m.role + " " + (m.content == null ? "" : m.content)).toList());
    }

    /** {@code conversationId}'s rows up to {@code throughId}, as "role text @ the time it was sent". */
    private static List<String> sentAt(long conversationId, long throughId) {
        return Tx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 AND id <= ?2 ORDER BY id", conversationId, throughId)
                    .fetch();
            return rows.stream().map(m -> m.role + " " + m.content + " @ " + m.createdAt).toList();
        });
    }

    private static Instant floor(long conversationId) {
        return Tx.run(() -> Conversation.<Conversation>findById(conversationId).compactionSince);
    }

    private static List<String> inheritedUsage(long sideId) {
        return Tx.run(() -> {
            Conversation side = Conversation.findById(sideId);
            List<Message> rows = Message.find("conversation = ?1 AND id <= ?2 ORDER BY id", side,
                    side.sideInheritedThrough).fetch();
            var out = new ArrayList<String>();
            rows.forEach(m -> out.add(m.usageJson));
            return out;
        });
    }

    private static JsonObject startedJson(long id, String title, boolean running) {
        var started = new JsonObject();
        started.addProperty("id", id);
        started.addProperty("title", title);
        started.addProperty("running", running);
        return started;
    }

    private static JsonObject sideJson(long id, String title, String state, String at, String reason) {
        var side = new JsonObject();
        side.addProperty("id", id);
        side.addProperty("title", title);
        side.addProperty("state", state);
        side.addProperty("at", at);
        side.addProperty("reason", reason);
        return side;
    }

    private static JsonObject parentJson(long id, String title, boolean deleted) {
        var parent = new JsonObject();
        parent.addProperty("id", id);
        parent.addProperty("title", title);
        parent.addProperty("deleted", deleted);
        return parent;
    }

    private static JsonObject commandAnswer(Long conversationId, String content) {
        var answer = new JsonObject();
        answer.addProperty("status", "command");
        answer.addProperty("conversationId", conversationId);
        answer.addProperty("content", content);
        answer.addProperty("saved", false);
        return answer;
    }

    private static List<Long> ids(JsonArray rows) {
        var out = new ArrayList<Long>();
        rows.forEach(r -> out.add(r.getAsJsonObject().get("id").getAsLong()));
        return out;
    }

    private static void refuse(HttpExchange exchange, String detail) throws IOException {
        var body = ("{\"error\":{\"message\":\"model overloaded, request " + detail
                + "\",\"type\":\"invalid_request\"}}").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(400, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static String turnBody(Seeded chat, String message) {
        return "{\"agentId\": %d, \"conversationId\": %d, \"message\": %s}"
                .formatted(chat.agentId(), chat.conversationId(), new Gson().toJson(message));
    }

    private JsonObject json(Response response) {
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonObject();
    }

    private JsonArray jsonArray(Response response) {
        assertIsOk(response);
        return JsonParser.parseString(getContent(response)).getAsJsonArray();
    }

    private static String completion(String content) {
        var message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", content);
        var choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("message", message);
        choice.addProperty("finish_reason", "stop");
        var choices = new JsonArray();
        choices.add(choice);
        var completion = new JsonObject();
        completion.add("choices", choices);
        return completion.toString();
    }

    /** Each message the request carried, as its role and text. */
    private static List<String> wire(JsonObject request) {
        var out = new ArrayList<String>();
        for (var element : request.getAsJsonArray("messages")) {
            var message = element.getAsJsonObject();
            var content = message.get("content");
            out.add(message.get("role").getAsString() + " "
                    + (content == null || content instanceof JsonNull ? "" : content.isJsonPrimitive()
                    ? content.getAsString() : content.toString()));
        }
        return out;
    }

    private static List<JsonElement> messages(JsonObject request, int from, int to) {
        return request.getAsJsonArray("messages").asList().subList(from, to);
    }

    private static List<String> transcript(long conversationId) {
        return Tx.run(() -> {
            List<Message> rows = Message.find("conversation.id = ?1 ORDER BY id", conversationId).fetch();
            return rows.stream().map(m -> m.role + " " + (m.content == null ? "" : m.content)).toList();
        });
    }
}
