import models.ChannelType;
import models.MessageRole;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.GsonHolder;

import java.time.Instant;

class BasicTest extends UnitTest {

    // ==================== MessageRole ====================

    @Test
    void messageRoleToStringReturnsWireValue() {
        assertEquals("user", MessageRole.USER.toString());
        assertEquals("assistant", MessageRole.ASSISTANT.toString());
        assertEquals("tool", MessageRole.TOOL.toString());
        assertEquals("system", MessageRole.SYSTEM.toString());
    }

    @Test
    void messageRoleValueFieldMatchesToString() {
        for (var role : MessageRole.values()) {
            assertEquals(role.value, role.toString());
        }
    }

    // ==================== ChannelType ====================

    @Test
    void channelTypeToStringReturnsWireValue() {
        for (var type : ChannelType.values()) {
            assertEquals(type.value, type.toString());
        }
    }

    // ==================== GsonHolder ====================

    @Test
    void gsonHolderKeepsNullsLeavesHtmlUnescapedAndWritesInstantsAsIsoText() {
        var at = Instant.parse("2026-12-13T10:15:30Z");

        assertEquals("{\"a\":null,\"b\":\"x=y'<>\",\"at\":\"2026-12-13T10:15:30Z\"}",
                GsonHolder.GSON.toJson(new Wire(null, "x=y'<>", at)));
        assertEquals(at, GsonHolder.GSON.fromJson("\"2026-12-13T10:15:30Z\"", Instant.class));
    }

    private record Wire(String a, String b, Instant at) {}

    // ==================== AgentService.workspacePath defense-in-depth (JCLAW-115) ====================

    @Test
    void workspacePathRejectsDotDotTraversal() {
        // Defense-in-depth: even if a name slips past the controller's slug
        // regex, workspacePath must refuse to return an escape-path. The
        // resolveContained helper normalizes and then asserts startsWith(root).
        assertThrows(SecurityException.class,
                () -> services.AgentService.workspacePath("../etc"));
        assertThrows(SecurityException.class,
                () -> services.AgentService.workspacePath("../../etc"));
    }

    @Test
    void workspacePathRejectsAbsolutePath() {
        // Path.resolve with an absolute other returns other verbatim — the
        // root is ignored. Defense layer catches this and refuses.
        assertThrows(SecurityException.class,
                () -> services.AgentService.workspacePath("/etc/passwd"));
    }

    @Test
    void workspacePathAcceptsValidSlugName() {
        // Happy path: a regular agent name resolves successfully. Exact path
        // depends on the test workspace-root config, so we just assert the
        // call doesn't throw and the result is non-null.
        var path = services.AgentService.workspacePath("normal-agent");
        assertNotNull(path);
        assertTrue(path.toString().endsWith("normal-agent"),
                "path should end with the agent name: " + path);
    }
}
