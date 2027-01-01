import channels.SlackReplyParts;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import java.util.List;

/** JF-1825: where a reply too long for one Slack message breaks. */
class SlackReplyPartsTest extends UnitTest {

    @Test
    void aTextAtTheLimitIsOneMessageAndOneCharacterMoreIsTwo() {
        assertEquals(List.of("x".repeat(100)), SlackReplyParts.split("x".repeat(100), 100));
        // 16 characters stay free where a message is cut, for the line that closes a code block.
        assertEquals(List.of("x".repeat(84), "x".repeat(17)), SlackReplyParts.split("x".repeat(101), 100));
    }

    @Test
    void aBlankTextTakesNoMessage() {
        assertEquals(List.of(), SlackReplyParts.split("", 100));
        assertEquals(List.of(), SlackReplyParts.split(" \n", 100));
    }

    @Test
    void aMessageMostlyFullEndsAtTheNextBlankLine() {
        var first = "a".repeat(80);

        assertEquals(List.of(first, "b".repeat(50)), SlackReplyParts.split(first + "\n\n" + "b".repeat(50), 100));
    }

    @Test
    void withNoBlankLineItEndsAtALineElseAtAWord() {
        assertEquals(List.of("a".repeat(70), "b".repeat(50)),
                SlackReplyParts.split("a".repeat(70) + "\n" + "b".repeat(50), 100));
        assertEquals(List.of("a".repeat(70), "b".repeat(50)),
                SlackReplyParts.split("a".repeat(70) + " " + "b".repeat(50), 100));
    }

    @Test
    void anEmojiIsNeverCutInTwo() {
        assertEquals(List.of("x".repeat(83), "😀" + "x".repeat(30)),
                SlackReplyParts.split("x".repeat(83) + "😀" + "x".repeat(30), 100));
    }

    @Test
    void aBlankLineInsideACodeBlockIsNoPlaceToBreakWhileTheBlockFits() {
        var text = "a".repeat(60) + "\n\n```\n" + "b".repeat(14) + "\n\nc\n```\n\n" + "d".repeat(40);

        assertEquals(List.of("a".repeat(60) + "\n\n```\n" + "b".repeat(14) + "\n\nc\n```", "d".repeat(40)),
                SlackReplyParts.split(text, 100));
    }

    @Test
    void aCodeBlockCutInTwoIsClosedAndOpenedAgainWithItsLanguage() {
        assertEquals(List.of("```sql\n" + "a".repeat(60) + "\n```", "```sql\n" + "b".repeat(60) + "\n```"),
                SlackReplyParts.split("```sql\n" + "a".repeat(60) + "\n" + "b".repeat(60) + "\n```", 100));
    }

    @Test
    void aCodeBlockThatEndsAtTheBreakIsNotOpenedAgain() {
        assertEquals(List.of("```\n" + "a".repeat(78) + "\n```", "b".repeat(40)),
                SlackReplyParts.split("```\n" + "a".repeat(78) + "\n```\n" + "b".repeat(40), 100));
    }

    @Test
    void oneHugeLineOfCodeStillEnds() {
        var parts = SlackReplyParts.split("```\n" + "a".repeat(300) + "\n```", 100);

        assertEquals("a".repeat(300), String.join("", parts).replace("```", "").replace("\n", ""));
        assertEquals(List.of(), parts.stream().filter(p -> p.length() > 100).toList());
    }

    @Test
    void aHugeLineThatOpensACodeBlockStillEnds() {
        var parts = SlackReplyParts.split("```" + "a".repeat(300), 100);

        assertEquals("a".repeat(300), String.join("", parts).replace("```", "").replace("\n", ""));
    }

    @Test
    void textForAMessageThatIsFullStartsTheNext() {
        assertEquals(0, SlackReplyParts.fits("a".repeat(80) + "\n\n", "next", 75, 100), "after a blank line past enough");
        assertEquals(0, SlackReplyParts.fits("a".repeat(95), "b".repeat(20), 75, 100), "no room");
        assertEquals(4, SlackReplyParts.fits("a".repeat(70), "next", 75, 100), "still room");
    }

    @Test
    void inlineCodeInTripleBackticksAndTheOtherFenceOpenAndCloseNothing() {
        assertNull(SlackReplyParts.openFence("```x``` is inline\n"));
        assertEquals("~~~", SlackReplyParts.openFence("~~~\n```\n"));
        assertEquals("````md", SlackReplyParts.openFence("````md\n```\n"));
        assertNull(SlackReplyParts.openFence("````md\n```\n`````\n"));
    }

    @Test
    void aCodeBlockAListItemOpensWithIsOneToo() {
        assertEquals("```bash", SlackReplyParts.openFence("1. ```bash\n   ls\n"));
        assertEquals("```", SlackReplyParts.openFence("- a\n- ```\n  ls\n"));
        assertNull(SlackReplyParts.openFence("1. ```bash\n   ls\n   ```\n"));
        assertEquals("```", SlackReplyParts.openFence("```\n- ```\n"), "a list item inside a block closes nothing");
    }
}
