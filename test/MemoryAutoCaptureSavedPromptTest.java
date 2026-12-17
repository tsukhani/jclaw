import memory.MemoryAutoCapture;
import models.Prompt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.Tx;

import java.util.UUID;

/**
 * Autocapture finds the saved prompt a turn's text came from (JF-1220), reading the prompt library itself, so a turn sent
 * from a prompt by Run or by paste stores no memory. Each test seeds its own prompt under a unique token, since earlier
 * classes' prompts and the seeded library stay in the database.
 */
class MemoryAutoCaptureSavedPromptTest extends UnitTest {

    private final String token = UUID.randomUUID().toString();
    private final String title = "Transcription " + token;
    private final String content = "Transcribe the following video " + token
            + " and provide a structured summary with key takeaways.\n\nVideo URL: <VIDEO_URL>\n\n"
            + "List five takeaways a reader can act on without watching it.";
    private Long promptId;

    @BeforeEach
    void seedPrompt() {
        promptId = Tx.run(() -> {
            var p = new Prompt();
            p.title = title;
            p.content = content;
            p.category = Prompt.Category.CUSTOM;
            p.save();
            return p.id;
        });
    }

    @AfterEach
    void removePrompt() {
        Tx.run(() -> {
            Prompt p = Prompt.findById(promptId);
            if (p != null) p.delete();
        });
    }

    @Test
    void aTurnThatIsAFilledInSavedPromptNamesThatPrompt() {
        var turn = content.replace("<VIDEO_URL>", "https://www.youtube.com/watch?v=F1poQIysjT0");

        var found = Tx.run(() -> MemoryAutoCapture.savedPromptBehind(turn));

        assertNotNull(found);
        assertEquals(promptId.longValue(), found.id());
        assertEquals(title, found.title());
    }

    @Test
    void aTypedTurnNamesNoPrompt() {
        assertNull(Tx.run(() -> MemoryAutoCapture.savedPromptBehind("Transcribe this video for me: " + token)));
    }

    @Test
    void aTurnStopsMatchingOnceItsPromptIsDeleted() {
        var turn = content.replace("<VIDEO_URL>", "https://example.com/v");
        removePrompt();

        assertNull(Tx.run(() -> MemoryAutoCapture.savedPromptBehind(turn)));
    }
}
