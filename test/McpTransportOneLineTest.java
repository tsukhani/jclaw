import mcp.transport.McpTransport;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

/**
 * What {@link McpTransport#oneLine} makes of a server's text (JF-1080): a credential comes out masked, every character
 * that breaks a line, or that could rewrite an earlier line in a terminal, comes out escaped, and any other text comes
 * back as it went in.
 */
class McpTransportOneLineTest extends UnitTest {

    private static final String ESC = Character.toString(0x1b);
    private static final String NEL = Character.toString(0x85);
    private static final String LINE_SEPARATOR = Character.toString(0x2028);
    private static final String PARAGRAPH_SEPARATOR = Character.toString(0x2029);
    private static final String VERTICAL_TAB = Character.toString(0x0b);
    private static final String RIGHT_TO_LEFT_OVERRIDE = Character.toString(0x202e);
    private static final String DEL = Character.toString(0x7f);
    private static final String CONTROL_SEQUENCE_INTRODUCER = Character.toString(0x9b);
    private static final String NUL = Character.toString(0);
    private static final String UNIT_SEPARATOR = Character.toString(0x1f);
    private static final String APPLICATION_PROGRAM_COMMAND = Character.toString(0x9f);
    private static final String NO_BREAK_SPACE = Character.toString(0xa0);
    private static final String KEY = "sk-" + "abcdefghijklmnopqrstuvwx";

    @Test
    void carriageReturnAndLineFeedComeOutAsBackslashRAndN() {
        assertEquals("a\\r\\nb", McpTransport.oneLine("a\r\nb"));
    }

    @Test
    void anEscapeSequenceComesOutWithItsEscEscaped() {
        assertEquals("\\u001b[2K", McpTransport.oneLine(ESC + "[2K"));
    }

    @Test
    void nelTheUnicodeSeparatorsFormFeedAndVerticalTabComeOutAsUnicodeEscapes() {
        assertEquals("nel:\\u0085 ls:\\u2028 ps:\\u2029 ff:\\u000c vt:\\u000b",
                McpTransport.oneLine("nel:" + NEL + " ls:" + LINE_SEPARATOR + " ps:" + PARAGRAPH_SEPARATOR
                        + " ff:\f vt:" + VERTICAL_TAB));
    }

    @Test
    void delTheC1CsiBackspaceAndNulAreEscapedWhileTheSpacesBesideTheControlRangesStay() {
        assertEquals("\\u007f\\u009b\\u0008\\u0000\\u001f \\u009f" + NO_BREAK_SPACE,
                McpTransport.oneLine(DEL + CONTROL_SEQUENCE_INTRODUCER + "\b" + NUL + UNIT_SEPARATOR + " "
                        + APPLICATION_PROGRAM_COMMAND + NO_BREAK_SPACE));
    }

    @Test
    void aKeyRightAfterAnEscIsMasked() {
        assertEquals("\\u001b[redacted]", McpTransport.oneLine(ESC + KEY));
    }

    @Test
    void aKeyRightAfterALineFeedIsMasked() {
        assertEquals("\\n[redacted]", McpTransport.oneLine("\n" + KEY));
    }

    @Test
    void aTabPlainTextAnAccentAndAnEmojiComeBackAsTheSameString() {
        var text = "a\tb plain ASCII é 😀";
        assertSame(text, McpTransport.oneLine(text));
    }

    @Test
    void aBidiOverrideAndABackslashComeBackAsTheSameString() {
        var text = "name" + RIGHT_TO_LEFT_OVERRIDE + "gnp.exe \\n";
        assertSame(text, McpTransport.oneLine(text));
    }

    @Test
    void nullStaysNull() {
        assertNull(McpTransport.oneLine(null));
    }
}
