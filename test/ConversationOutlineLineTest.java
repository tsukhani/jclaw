import channels.QuotedReply;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConversationOutline;

/** How the chat's outline shortens a prompt to its line (JF-232, M1 D34). */
class ConversationOutlineLineTest extends UnitTest {

    @Test
    void aPlainPromptIsItsFirstLine() {
        assertEquals("Why does the webhook 404?", ConversationOutline.line("Why does the webhook 404?\nSince 1:58 am."));
    }

    @Test
    void blankLinesAheadOfTheFirstWordsArePassedOver() {
        assertEquals("ok", ConversationOutline.line("\n\n   \nok"));
    }

    @Test
    void markdownIsTakenOffTheLine() {
        assertEquals("Fix the nginx location for the webhook",
                ConversationOutline.line("## Fix the **nginx** `location` for the [webhook](https://example.com/hook)"));
        assertEquals("Rotate the token", ConversationOutline.line("- [ ] Rotate the *token*"));
        assertEquals("Merge the parking answer", ConversationOutline.line("> 3. Merge the ~~parking~~ answer"));
        assertEquals("See diagram", ConversationOutline.line("See ![diagram](a.png)"));
        assertEquals("Read https://example.com/a", ConversationOutline.line("Read <https://example.com/a>"));
    }

    @Test
    void backticksNothingClosesAreKeptAsTyped() {
        assertEquals("Open it with ``` and close it", ConversationOutline.line("Open it with ``` and close it"));
        assertEquals("Quote a ` as is", ConversationOutline.line("Quote a `` ` `` as is"));
    }

    /** Trying each shorter run from each backtick took 4 s for a prompt this long. */
    @Test
    void aLongRunOfBackticksIsReadOnce() {
        var typed = "`".repeat(200_000) + "x".repeat(200_000);
        assertEquals("x" + typed.substring(0, 199) + "…", ConversationOutline.line("x" + typed));
    }

    @Test
    void underscoresAndStarsInsideWordsAreKept() {
        assertEquals("Set app_timezone to 2*3 hours", ConversationOutline.line("Set app_timezone to 2*3 hours"));
    }

    @Test
    void whitespaceInsideTheLineIsCollapsed() {
        assertEquals("Compare these two configs", ConversationOutline.line("Compare \t these   two  configs"));
    }

    @Test
    void codeIsPassedOverForTheProseAfterIt() {
        assertEquals("Why does this reload drop the location?",
                ConversationOutline.line("```nginx\nlocation /hook {\n}\n```\nWhy does this reload drop the location?"));
    }

    @Test
    void aPromptOfCodeAloneShowsTheCodesFirstLine() {
        assertEquals("location /hook {", ConversationOutline.line("```\n\n  location   /hook {\n}\n```"));
    }

    @Test
    void aRuleAloneIsNoLine() {
        assertEquals("After the rule", ConversationOutline.line("---\nAfter the rule"));
    }

    @Test
    void nothingToShowIsAnEmptyLine() {
        assertEquals("", ConversationOutline.line(""));
        assertEquals("", ConversationOutline.line(" \n\t\n"));
        assertEquals("", ConversationOutline.line("```\n```"));
    }

    @Test
    void aLineAtTheCapIsKeptWholeAndOneOverIsCut() {
        assertEquals("a".repeat(200), ConversationOutline.line("a".repeat(200)));
        assertEquals("a".repeat(200) + "…", ConversationOutline.line("a".repeat(201)));
    }

    @Test
    void anEmojiTheLineCapWouldSplitIsLeftOutWhole() {
        assertEquals("a".repeat(199) + "…", ConversationOutline.line("a".repeat(199) + "😀"));
    }

    @Test
    void thePreviewKeepsTheLinesWithTheirMarkdownTakenOff() {
        assertEquals("Fix the nginx location\n\n- [ ] Rotate the token\n  location /hook {\n\nDone",
                ConversationOutline.preview(
                        "## Fix the **nginx** location\n\n\n- [ ] Rotate the *token*\n```nginx\n  location /hook {   \n```\n---\nDone"));
    }

    @Test
    void thePreviewDropsBlankLinesAtItsEnds() {
        assertEquals("Why does the Telegram webhook 404?\nIt started after the renewal.",
                ConversationOutline.preview("\n> Why does the **Telegram** webhook 404?\nIt started after the renewal.\n\n"));
        assertEquals("", ConversationOutline.preview(""));
        assertEquals("", ConversationOutline.preview("```\n```\n---"));
    }

    @Test
    void aPreviewAtTheCapIsKeptWholeAndOneOverIsCut() {
        assertEquals("a".repeat(4_000), ConversationOutline.preview("a".repeat(4_000)));
        assertEquals("a".repeat(4_000) + "…", ConversationOutline.preview("a".repeat(4_001)));
    }

    @Test
    void anEmojiThePreviewCapWouldSplitIsLeftOutWhole() {
        assertEquals("a".repeat(3_998) + "😀", ConversationOutline.preview("a".repeat(3_998) + "😀"));
        assertEquals("a".repeat(3_999) + "…", ConversationOutline.preview("a".repeat(3_999) + "😀b"));
    }

    @Test
    void aLongRuleIsPassedOverForTheLineAfterIt() {
        assertEquals("Deploy at noon", ConversationOutline.line("- ".repeat(100_000) + "\nDeploy at noon"));
    }

    @Test
    void aLongRunOfQuoteMarksIsTakenOffTheLineAndThePreview() {
        var quoted = ">".repeat(200_000) + " Ship it";

        assertEquals("Ship it", ConversationOutline.line(quoted));
        assertEquals("Ship it", ConversationOutline.preview(quoted + "\n" + "* ".repeat(100_000)));
    }

    @Test
    void aRepliesWordsLeaveItsQuoteOut() {
        var block = QuotedReply.webBlock("assistant", "The webhook answers 404.\nSince 1:58 am.");

        assertEquals("Then rotate the token", ConversationOutline.words(block + "\n\nThen rotate the token  "));
    }

    @Test
    void wordsWithoutAQuoteAreTheTextStripped() {
        assertEquals("[Not a quote] at all", ConversationOutline.words("  [Not a quote] at all\n"));
        assertEquals("", ConversationOutline.words(null));
    }
}
