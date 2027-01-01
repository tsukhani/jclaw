import channels.SlackStreamingSink;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.EventLogger;
import utils.AppClock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * JF-1825: a reply longer than one Slack message holds arrives whole. The production sink talks to a Slack Web API on
 * 127.0.0.1 that keeps each message it takes and refuses what Slack's method reference says it does: a stream's text
 * over 12,000 characters, an edit over 4,000, and an append to a stream that is closed. Each test reads the messages a
 * person would then see.
 */
class SlackLongReplyTest extends UnitTest {

    private static final int STREAM_LIMIT = 12_000;
    private static final int EDIT_LIMIT = 4_000;
    private static final String THREAD = "1700.000100";

    private static final class Message {
        final StringBuilder text = new StringBuilder();
        boolean streaming;
    }

    private final SlackWebApiStandIn slack = new SlackWebApiStandIn();
    private final String token = slack.install("jf1825-bot-token-" + System.nanoTime());
    /** ts → message, in the order posted; a deleted one is gone. */
    private final Map<String, Message> messages = Collections.synchronizedMap(new LinkedHashMap<>());
    private final AtomicInteger posts = new AtomicInteger(200);
    private volatile String appendRefusal;
    private volatile String startRefusal;
    private volatile String editRefusal;
    private volatile long nowMs = 1_700_000_000_000L;

    @BeforeEach
    void setup() {
        slack.answering("chat.startStream", form -> {
            if (startRefusal != null) return refused(startRefusal);
            return form.get("markdown_text").length() > STREAM_LIMIT ? refused("msg_too_long")
                    : posted(form.get("markdown_text"), true);
        });
        slack.answering("chat.appendStream", form -> {
            if (appendRefusal != null) return refused(appendRefusal);
            var message = messages.get(form.get("ts"));
            if (!message.streaming) return refused("message_not_in_streaming_state");
            if (message.text.length() + form.get("markdown_text").length() > STREAM_LIMIT) return refused("msg_too_long");
            message.text.append(form.get("markdown_text"));
            return ok(form.get("ts"));
        });
        slack.answering("chat.stopStream", form -> {
            var message = messages.get(form.get("ts"));
            if (!message.streaming) return refused("message_not_in_streaming_state");
            message.streaming = false;
            return ok(form.get("ts"));
        });
        slack.answering("chat.postMessage", form -> posted(form.get("text"), false));
        slack.answering("chat.update", form -> {
            if (editRefusal != null) return refused(editRefusal);
            if (form.get("text").length() > EDIT_LIMIT) return refused("msg_too_long");
            var message = messages.get(form.get("ts"));
            message.text.setLength(0);
            message.text.append(form.get("text"));
            return ok(form.get("ts"));
        });
        slack.answering("chat.delete", form -> {
            messages.remove(form.get("ts"));
            return ok(form.get("ts"));
        });
    }

    @AfterEach
    void teardown() throws Exception {
        slack.close();
    }

    private String posted(String text, boolean streaming) {
        var message = new Message();
        message.text.append(text);
        message.streaming = streaming;
        var ts = "1700.%06d".formatted(posts.incrementAndGet());
        messages.put(ts, message);
        return ok(ts);
    }

    private static String ok(String ts) {
        return "{\"ok\":true,\"ts\":\"" + ts + "\"}";
    }

    private static String refused(String error) {
        return "{\"ok\":false,\"error\":\"" + error + "\"}";
    }

    /** The messages that stand in Slack, in order, without the line breaks at their ends. */
    private List<String> shown() {
        return messages.values().stream().map(m -> m.text.toString().strip()).toList();
    }

    private SlackStreamingSink sink(String thread) {
        var sink = new SlackStreamingSink("C1825", thread, "U42", token, "T1", null);
        sink.begin();
        return sink;
    }

    /** Hands {@code text} to the sink 200 characters at a time, each half a second after the last. */
    private void stream(SlackStreamingSink sink, String text) {
        for (int i = 0; i < text.length(); i += 200) {
            var delta = text.substring(i, Math.min(i + 200, text.length()));
            nowMs += 500;
            atNow(() -> sink.update(delta));
        }
    }

    private void atNow(Runnable body) {
        AppClock.runWith(Clock.fixed(Instant.ofEpochMilli(nowMs), ZoneOffset.UTC), body);
    }

    private void reply(SlackStreamingSink sink, String text) {
        stream(sink, text);
        atNow(() -> sink.seal(text));
    }

    /** Numbered paragraphs, at least {@code length} characters in all. */
    private static String paragraphs(int length) {
        var text = new StringBuilder();
        for (int i = 1; text.length() < length; i++) {
            if (i > 1) text.append("\n\n");
            text.append("Paragraph %d. ".formatted(i)).append("The quick brown fox jumps over the lazy dog. ".repeat(7).strip());
        }
        return text.toString();
    }

    private static List<String> warnings(Runnable body) {
        return EventLogger.captureForTest(body).stream().filter(e -> "WARN".equals(e.level()))
                .map(EventLogger.Captured::message).toList();
    }

    @Test
    void aReplyOf30000CharactersInAThreadArrivesWholeBrokenBetweenParagraphs() {
        var reply = paragraphs(30_000);

        reply(sink(THREAD), reply);

        assertEquals(reply, String.join("\n\n", shown()));
        assertEquals(3, messages.size());
        assertEquals(List.of(), messages.values().stream().filter(m -> m.streaming).toList(), "every stream is closed");
    }

    @Test
    void aReplyOf30000CharactersThatComesInOnePieceArrivesWhole() {
        var reply = paragraphs(30_000);
        var sink = sink(THREAD);

        sink.update(reply);
        sink.seal(reply);

        assertEquals(reply, String.join("\n\n", shown()));
    }

    @Test
    void aReplyThatFitsInOneMessageTakesOne() {
        var reply = paragraphs(9_000);

        reply(sink(THREAD), reply);

        assertEquals(List.of(reply), shown());
    }

    @Test
    void aReplyOf10000CharactersInAChannelArrivesWholeBrokenBetweenParagraphs() {
        var reply = paragraphs(10_000);

        reply(sink(null), reply);

        assertEquals(reply, String.join("\n\n", shown()));
        assertEquals(List.of(), shown().stream().filter(text -> text.length() > EDIT_LIMIT).toList());
    }

    @Test
    void aCodeBlockLongerThanAMessageIsACodeBlockInEachOfThem() {
        var code = IntStream.rangeClosed(1, 800).mapToObj("int line%d = compute();"::formatted)
                .collect(Collectors.joining("\n"));

        reply(sink(THREAD), "```java\n" + code + "\n```");

        assertEquals(2, messages.size());
        var lines = new ArrayList<String>();
        for (var text : shown()) {
            assertTrue(text.startsWith("```java\n"), text.substring(0, 40));
            assertTrue(text.endsWith("\n```"), text.substring(text.length() - 40));
            lines.addAll(text.substring("```java\n".length(), text.length() - "\n```".length()).lines()
                    .filter(line -> !line.isEmpty()).toList());
        }
        assertEquals(code, String.join("\n", lines));
    }

    @Test
    void whatIsWrittenAfterSlackClosedTheStreamGoesOnInANewMessage() {
        var sink = sink(THREAD);
        stream(sink, "I will look into it.");
        messages.values().forEach(m -> m.streaming = false); // as Slack does 10 minutes after the start
        nowMs += 11 * 60_000;

        stream(sink, "\n\nHere is what I found.");
        atNow(() -> sink.seal("I will look into it.\n\nHere is what I found."));

        assertEquals(List.of("I will look into it.", "Here is what I found."), shown());
    }

    @Test
    void aReplyTheReaderStoppedInSlackGetsNothingMore() {
        var sink = sink(THREAD);
        stream(sink, "Once upon a time");
        appendRefusal = "stopped_by_user";

        stream(sink, " there was a fox");
        appendRefusal = null;
        stream(sink, " and a dog.");
        atNow(() -> sink.seal("Once upon a time there was a fox and a dog."));

        assertEquals(List.of("Once upon a time"), shown());
        assertFalse(slack.methods().contains("chat.postMessage"), slack.methods().toString());
    }

    @Test
    void aNewerMessageTakesBackEveryMessageOfTheReply() {
        var sink = sink(THREAD);
        stream(sink, paragraphs(25_000));
        assertEquals(3, messages.size());

        sink.retract();

        assertEquals(List.of(), shown());
    }

    @Test
    void theEndOfAReplySlackRefusesToAppendIsPostedAfterIt() {
        var sink = sink(THREAD);
        stream(sink, "The first half");
        appendRefusal = "ratelimited";

        stream(sink, " and the **second**.");
        atNow(() -> sink.seal("The first half and the **second**."));

        assertEquals(List.of("The first half", "and the *second*."), shown());
    }

    @Test
    void aReplyWhoseNextMessageSlackRefusesToStreamIsPostedInstead() {
        var reply = paragraphs(20_000);
        var sink = sink(THREAD);
        stream(sink, reply.substring(0, 9_000));
        startRefusal = "ratelimited";

        stream(sink, reply.substring(9_000));
        atNow(() -> sink.seal(reply));

        assertEquals(reply, String.join("\n\n", shown()));
    }

    @Test
    void aRefusedAppendIsLoggedOnceWithSlacksCode() {
        var sink = sink(THREAD);
        stream(sink, "The first half");
        appendRefusal = "message_not_found";

        var logged = warnings(() -> stream(sink, "x".repeat(1_000)));

        assertEquals(List.of("appendStream not ok: message_not_found"), logged);
        assertEquals(6, slack.methods().stream().filter(m -> m.startsWith("chat.")).count(), "each delta tries again");
    }

    @Test
    void aReplyWhoseLastEditSlackRefusesIsPostedWholeInPlaceOfItsPreview() {
        var reply = paragraphs(6_000);
        var sink = sink(null);
        stream(sink, reply);
        editRefusal = "ratelimited";

        var logged = warnings(() -> atNow(() -> sink.seal(reply)));

        assertEquals(reply, String.join("\n\n", shown()));
        assertEquals(List.of("editMessage not ok: ratelimited"), logged);
    }

    @Test
    void aMessageSlackAsksToWaitForIsPostedAfterTheWait() {
        var reply = paragraphs(10_000);
        var sink = sink(null);
        stream(sink, reply);
        slack.rateLimitingNext("chat.postMessage", 1);

        atNow(() -> sink.seal(reply));

        assertEquals(reply, String.join("\n\n", shown()));
    }

    @Test
    void anErrorAfterAFullMessageIsToldInTheNext() {
        var sink = sink(THREAD);
        stream(sink, "x".repeat(11_400));

        atNow(() -> sink.errorFallback(new RuntimeException("boom")));

        assertEquals(2, messages.size());
        assertEquals("x".repeat(11_400), shown().getFirst());
        assertTrue(shown().getLast().startsWith("⚠️ **What broke**"), shown().getLast());
    }

    @Test
    void theNoticeOfAFailedTurnIsBoldInAChannel() {
        sink(null).errorFallback(new RuntimeException("boom"));

        assertTrue(shown().getFirst().startsWith("⚠️ *What broke*"), shown().getFirst());
    }

    @Test
    void theEndOfACodeBlockSlackRefusesToAppendIsACodeBlockInTheMessageAfterIt() {
        var sink = sink(THREAD);
        stream(sink, "```java\nint a;\n");
        appendRefusal = "ratelimited";

        stream(sink, "int b;\n```\nDone.");
        atNow(() -> sink.seal("```java\nint a;\nint b;\n```\nDone."));

        assertEquals(List.of("```java\nint a;", "```\nint b;\n```\n\nDone."), shown());
    }

    @Test
    void anErrorInsideACodeBlockIsToldBelowTheBlock() {
        var sink = sink(THREAD);
        stream(sink, "```java\nint a;");

        atNow(() -> sink.errorFallback(new RuntimeException("boom")));

        assertTrue(shown().getFirst().startsWith("```java\nint a;\n```\n\n⚠️ **What broke**"), shown().getFirst());
    }

    @Test
    void anErrorSlackRefusesToAppendIsPostedAfterTheReply() {
        var sink = sink(THREAD);
        stream(sink, "The first half");
        appendRefusal = "ratelimited";

        atNow(() -> sink.errorFallback(new RuntimeException("boom")));

        assertEquals(2, messages.size());
        assertTrue(shown().getLast().startsWith("⚠️ *What broke*"), shown().getLast());
    }

    @Test
    void aReplyPostedInPlaceOfItsPreviewShowsItsStartOnceThoughALaterPartIsRefused() {
        var reply = paragraphs(6_000);
        var sink = sink(null);
        stream(sink, reply);
        editRefusal = "ratelimited";
        slack.answering("chat.postMessage", form -> messages.size() > 1 || !form.get("text").startsWith("Paragraph 1. ")
                ? refused("channel_is_archived") : posted(form.get("text"), false));

        atNow(() -> sink.seal(reply));

        assertEquals(1, messages.size());
        assertTrue(reply.startsWith(shown().getFirst()) && shown().getFirst().length() > 3_000, shown().toString());
    }
}
