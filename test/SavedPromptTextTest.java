import memory.SavedPromptText;
import memory.SavedPromptText.Saved;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import java.util.List;
import java.util.Optional;

/** A user turn is recognized as a saved prompt's text by the prompt's fixed wording (JF-1220). */
class SavedPromptTextTest extends UnitTest {

    private static final Saved TRANSCRIBE = new Saved(252, "YouTube Video Transcription & Summary", """
            Transcribe the following YouTube video and provide a structured summary with key takeaways.

            Video URL: <YOUTUBE_VIDEO_URL>

            Requirements:
            1. TRANSCRIPTION: Produce a clean, readable transcript with [timestamp] markers every 2-3 minutes.
            2. SUMMARY (300-500 words): Summarize the main content in a structured format.
            3. KEY TAKEAWAYS: Provide 5-8 bullet points capturing the most important insights.""");

    private static final Saved ARTICLE = new Saved(7, "Article", """
            Write an article about [TOPIC] for {{AUDIENCE}} readers.
            Open with a hook that names the misconception, then give the data.""");

    @Test
    void aFilledInCopyOfAPromptIsThatPrompt() {
        var turn = TRANSCRIBE.content().replace("<YOUTUBE_VIDEO_URL>", "https://www.youtube.com/watch?v=F1poQIysjT0");

        assertEquals(Optional.of(TRANSCRIBE), SavedPromptText.sentFrom(turn, List.of(ARTICLE, TRANSCRIBE)));
    }

    @Test
    void aCopyWithOneDetailChangedIsStillThatPrompt() {
        var turn = TRANSCRIBE.content().replace("every 2-3 minutes", "every 5 minutes");

        assertEquals(Optional.of(TRANSCRIBE), SavedPromptText.sentFrom(turn, List.of(TRANSCRIBE)));
    }

    @Test
    void aCopyWithAWholeRequirementRewrittenIsNoLongerThatPrompt() {
        var turn = TRANSCRIBE.content()
                .replace("Provide 5-8 bullet points capturing the most important insights.", "Give me 3 bullets.");

        assertEquals(Optional.empty(), SavedPromptText.sentFrom(turn, List.of(TRANSCRIBE)));
    }

    @Test
    void eachBlankStyleIsFilledInWithoutBreakingTheMatch() {
        var turn = "Write an article about solar tariffs for policy readers.\n"
                + "Open with a hook that names the misconception, then give the data.";

        assertEquals(Optional.of(ARTICLE), SavedPromptText.sentFrom(turn, List.of(TRANSCRIBE, ARTICLE)));
    }

    @Test
    void caseAndSpacingAreIgnored() {
        var turn = """
                  TRANSCRIBE the following youtube video   and provide a structured summary with key takeaways.
                requirements:
                1. transcription: produce a clean, readable transcript with [02:15] markers every 2-3 minutes.
                2. summary (300-500 words):   summarize the main content in a structured format.
                3. key takeaways: provide 5-8 bullet points capturing the most important insights.\
                """;

        assertEquals(Optional.of(TRANSCRIBE), SavedPromptText.sentFrom(turn, List.of(TRANSCRIBE)));
    }

    @Test
    void typedTextIsNoPrompt() {
        assertEquals(Optional.empty(), SavedPromptText.sentFrom(
                "Transcribe this YouTube video: https://www.youtube.com/watch?v=F1poQIysjT0", List.of(TRANSCRIBE, ARTICLE)));
    }

    @Test
    void fourFifthsOfTheFixedWordingIsEnoughAndOneCharacterLessIsNot() {
        var eighty = "a".repeat(80);
        var exactlyFourFifths = new Saved(1, "p", eighty + "\n" + "b".repeat(20));
        var justUnder = new Saved(2, "p", eighty + "\n" + "b".repeat(21));

        assertEquals(Optional.of(exactlyFourFifths), SavedPromptText.sentFrom(eighty, List.of(exactlyFourFifths)));
        assertEquals(Optional.empty(), SavedPromptText.sentFrom(eighty, List.of(justUnder)));
    }

    @Test
    void aFragmentUnderTwentyCharactersNeverDecidesAMatch() {
        var twenty = new Saved(1, "p", "c".repeat(20));
        var nineteen = new Saved(2, "p", "c".repeat(19));
        var shortWithBlank = new Saved(3, "p", "Summarize: [URL]");

        assertEquals(Optional.of(twenty), SavedPromptText.sentFrom("c".repeat(20), List.of(twenty)));
        assertEquals(Optional.empty(), SavedPromptText.sentFrom("c".repeat(19), List.of(nineteen)));
        assertEquals(Optional.empty(), SavedPromptText.sentFrom("Summarize: https://example.com", List.of(shortWithBlank)));
    }

    @Test
    void noPromptsMatchNothing() {
        assertEquals(Optional.empty(), SavedPromptText.sentFrom(TRANSCRIBE.content(), List.of()));
    }
}
