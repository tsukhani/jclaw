import channels.QuotedReply;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

/** JCLAW-1296: the quoted block a channel reply carries into the user turn. */
class QuotedReplyTest extends UnitTest {

    @Test
    void theBlockNamesItsSourceAndQuotesEveryLine() {
        assertEquals("[Replying to a reminder this bot sent]\n> line one\n>\n> line three",
                QuotedReply.block("a reminder this bot sent", "  line one\n\nline three\n", false));
    }

    @Test
    void aPartialQuoteSaysItIsOnlyPart() {
        assertEquals("[Quoting part of a message from Bob]\n> ship it",
                QuotedReply.block("a message from Bob", "ship it", true));
    }

    @Test
    void aBodyAtTheCapIsKeptWhole() {
        var body = "a".repeat(16_000);
        assertEquals("[Replying to x]\n> " + body, QuotedReply.block("x", body, false));
    }

    @Test
    void aLongerBodyKeepsItsBeginningAndSaysItWasTruncated() {
        var block = QuotedReply.block("x", "a".repeat(16_000) + "TAIL", false);

        assertTrue(block.startsWith("[Replying to x]\n> " + "a".repeat(16_000) + "\n"), block.substring(0, 40));
        assertFalse(block.contains("TAIL"));
        assertTrue(block.endsWith("\n> [truncated: the original is 16004 characters]"), block.substring(block.length() - 80));
    }

    @Test
    void aQuoteOfOneLetterLinesPastTheCapStaysWithinMaxQuoteCharsAfterItsHeader() {
        // A one-letter line doubles as "\n> a": the most a line can grow.
        var block = QuotedReply.block("x", "a\n".repeat(10_000), false);

        var quote = block.substring("[Replying to x]".length());
        assertEquals("\n> a".repeat(8_000) + "\n>\n> [truncated: the original is 19999 characters]", quote);
        assertTrue(quote.length() <= QuotedReply.MAX_QUOTE_CHARS, String.valueOf(quote.length()));
    }

    @Test
    void theCutNeverSplitsASurrogatePair() {
        var block = QuotedReply.block("x", "a".repeat(15_999) + "😀" + "b", false);

        var kept = block.substring("[Replying to x]\n> ".length(), block.indexOf("\n> [truncated"));
        assertEquals("a".repeat(15_999), kept);
    }

    @Test
    void foldPutsTheBlockAheadOfTheText() {
        assertEquals("[Replying to x]\n> q\n\nmy reply", QuotedReply.fold("my reply", "[Replying to x]\n> q"));
    }

    @Test
    void foldWithoutABlockLeavesTheTextAlone() {
        assertEquals("my reply", QuotedReply.fold("my reply", null));
    }

    @Test
    void aSlashCommandReplyIsNotFolded() {
        assertEquals("/model", QuotedReply.fold("/model", "[Replying to x]\n> q"));
    }

    @Test
    void aStartReplyIsNotFolded() {
        assertEquals("/start", QuotedReply.fold("/start", "[Replying to x]\n> q"));
    }

    @Test
    void aFoldedBlockOfOutsideTextMakesTheTurnQuoteOutsideText() {
        assertEquals(new QuotedReply.Turn("[Replying to x]\n> q\n\nmy reply", true),
                QuotedReply.fold("my reply", "[Replying to x]\n> q", true));
    }

    @Test
    void aFoldedBlockOfTheChatsOwnTextQuotesNoOutsideText() {
        assertEquals(new QuotedReply.Turn("[Replying to x]\n> q\n\nmy reply", false),
                QuotedReply.fold("my reply", "[Replying to x]\n> q", false));
    }

    @Test
    void outsideTextThatWasNotFoldedInIsNotQuoted() {
        assertEquals(new QuotedReply.Turn("my reply", false), QuotedReply.fold("my reply", null, true));
        assertEquals(new QuotedReply.Turn("/model", false), QuotedReply.fold("/model", "[Replying to x]\n> q", true));
    }

    @Test
    void aReplyWithNoWordsOfItsOwnIsJustTheBlock() {
        assertEquals("[Replying to x]\n> q", QuotedReply.fold("", "[Replying to x]\n> q"));
    }

    @Test
    void theWordsAfterAFoldedBlockAreTheSendersOwn() {
        var text = QuotedReply.fold("my reply\n\n> my own quote", QuotedReply.block("x", "q\n\nr", false));

        assertEquals("my reply\n\n> my own quote", QuotedReply.wordsAfterBlock(text));
    }

    @Test
    void aFoldedBlockWithNoWordsAfterItLeavesNoWords() {
        assertEquals("", QuotedReply.wordsAfterBlock(QuotedReply.fold("", QuotedReply.block("x", "q", false))));
    }

    @Test
    void thePartialQuotesBlockIsSplitOffAlike() {
        var text = QuotedReply.fold("ship it now", QuotedReply.block("a message from Bob", "ship it", true));

        assertEquals("ship it now", QuotedReply.wordsAfterBlock(text));
    }

    @Test
    void aSourceHoldingABracketIsSplitOffWhole() {
        var text = QuotedReply.fold("on it", QuotedReply.block("a message from Bob [mod]", "ship it", true));

        assertEquals("on it", QuotedReply.wordsAfterBlock(text));
    }

    @Test
    void textThatStartsWithNoBlockHasNoWordsAfterOne() {
        assertNull(QuotedReply.wordsAfterBlock("my reply"));
        assertNull(QuotedReply.wordsAfterBlock(""));
        assertNull(QuotedReply.wordsAfterBlock("> a quote of my own\n\nmy reply"));
        assertNull(QuotedReply.wordsAfterBlock("[Replying to x] on one line"));
        assertNull(QuotedReply.wordsAfterBlock("[Replying to x]\n\nmy reply"), "a header quoting no line");
        assertNull(QuotedReply.wordsAfterBlock("[Forwarded from x]\n> q\n\nmy reply"));
    }

    @Test
    void aWebReplyNamesItsSourceByTheKindTheChatSent() {
        // JCLAW-1299
        assertEquals("[Replying to a reminder]\n> call the dentist", QuotedReply.webBlock("reminder", "call the dentist"));
        assertEquals("[Replying to an earlier reply from you]\n> a", QuotedReply.webBlock("assistant", "a"));
        assertEquals("[Replying to an earlier message of mine]\n> u", QuotedReply.webBlock("user", "u"));
        assertEquals("[Replying to a message delivered to this chat]\n> d", QuotedReply.webBlock("delivered", "d"));
        assertEquals("[Replying to a side conversation's answer I included]\n> s",
                QuotedReply.webBlock("side_answer", "s"));
    }

    @Test
    void aWebReplyOfAnUnknownKindHasNoBlock() {
        assertNull(QuotedReply.webBlock("system", "x"));
        assertNull(QuotedReply.webBlock(null, "x"));
    }

    @Test
    void aWebReplyToAReminderOrADeliveryCarriesOutsideTextAndOneToTheChatsOwnTurnsDoesNot() {
        // JF-717: an agent wrote the reminder, and a delivery can carry whatever its sender read.
        assertEquals(new QuotedReply.Turn("[Replying to a reminder]\n> r\n\nok", true),
                QuotedReply.webTurn("ok", "reminder", "r", true));
        assertEquals(new QuotedReply.Turn("[Replying to a message delivered to this chat]\n> d\n\nok", true),
                QuotedReply.webTurn("ok", "delivered", "d", true));
        assertEquals(new QuotedReply.Turn("[Replying to an earlier reply from you]\n> a\n\nok", false),
                QuotedReply.webTurn("ok", "assistant", "a", true));
        assertEquals(new QuotedReply.Turn("[Replying to an earlier message of mine]\n> u\n\nok", false),
                QuotedReply.webTurn("ok", "user", "u", true));
    }

    @Test
    void aWebReplyToTheChatsOwnTurnsTakenInAnotherConversationCarriesOutsideText() {
        // JF-784: the other conversation's turns may carry whatever it read.
        assertEquals(new QuotedReply.Turn("[Replying to an earlier reply from you]\n> a\n\nok", true),
                QuotedReply.webTurn("ok", "assistant", "a", false));
        assertEquals(new QuotedReply.Turn("[Replying to an earlier message of mine]\n> u\n\nok", true),
                QuotedReply.webTurn("ok", "user", "u", false));
        assertEquals(new QuotedReply.Turn("[Replying to a reminder]\n> r\n\nok", true),
                QuotedReply.webTurn("ok", "reminder", "r", false));
        assertEquals(new QuotedReply.Turn("/help", false), QuotedReply.webTurn("/help", "assistant", "a", false));
    }

    @Test
    void aWebReplyToAnIncludedSideAnswerNamesItTheSidesAndCarriesOutsideText() {
        // JF-692: the side's words, never the operator's, and they may carry what the side read.
        assertEquals(new QuotedReply.Turn("[Replying to a side conversation's answer I included]\n> s\n\nok", true),
                QuotedReply.webTurn("ok", "side_answer", "s", true));
    }

    @Test
    void aWebCommandSentAsAReplyToAReminderRunsWithoutTheQuoteSoCarriesNoOutsideText() {
        assertEquals(new QuotedReply.Turn("/help", false), QuotedReply.webTurn("/help", "reminder", "r", true));
    }

    @Test
    void aWebReplyOfAnUnknownKindHasNoTurn() {
        assertNull(QuotedReply.webTurn("ok", "system", "x", true));
        assertNull(QuotedReply.webTurn("ok", null, "x", true));
    }

    @Test
    void aWebReplyIsCappedLikeEveryOther() {
        assertTrue(QuotedReply.webBlock("reminder", "a".repeat(20_000)).endsWith("[truncated: the original is 20000 characters]"));
    }
}
