import agents.ToolRegistry;
import agents.ToolResultVerifier;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import utils.ErrorTemplate;
import utils.ToolErrorTemplates;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Set;

/**
 * JCLAW-1132: the tool-error seam, and the two couplings a converted tool inherits from it —
 * the {@code "Error…"} prose convention {@code ToolResultVerifier} scores on, and the
 * {@code structuredJson} slot the template rides in.
 */
class ToolErrorTemplatesTest extends UnitTest {

    // ── rendering ─────────────────────────────────────────────────────────────

    @Test
    void theRenderedTextKeepsTheErrorPrefixTheVerifierScoresOn() {
        var result = ToolRegistry.ToolResult.error(ToolErrorTemplates.fsNotFound("notes.md"));

        var verdict = ToolResultVerifier.check("filesystem", result);

        assertEquals(ToolResultVerifier.Verdict.ERROR_REPORTED, verdict.verdict(),
                "rendering without the Error: head would score every converted failure a clean pass");
        assertTrue(result.text().startsWith("Error: File not found: notes.md"),
                "the head line must still carry today's message: " + result.text());
    }

    @Test
    void aTemplateWithNoRetryRendersTwoSectionsRatherThanAnEmptyThird() {
        var withRetry = ToolErrorTemplates.render(ToolErrorTemplates.fsNotFound("notes.md"));
        var withoutRetry = ToolErrorTemplates.render(ToolErrorTemplates.fsReadOnly("research"));

        assertTrue(withRetry.contains("How to retry: "));
        assertFalse(withoutRetry.contains("How to retry"),
                "a refusal with no retry path must not emit an empty section: " + withoutRetry);
        assertTrue(withoutRetry.contains("What to check: "));
    }

    @Test
    void theStructuredPayloadParsesAndCarriesTheCode() {
        var json = ToolErrorTemplates.structuredJson(ToolErrorTemplates.webTimedOut("https://x.test/a", 30));

        var error = JsonParser.parseString(json).getAsJsonObject().getAsJsonObject("error");
        assertEquals(ToolErrorTemplates.WEB_TIMED_OUT, error.get("code").getAsString());
        assertTrue(error.has("whatToCheck"));
        assertTrue(error.has("howToRetry"));
    }

    @Test
    void aTemplateWithoutARetryOmitsTheFieldRatherThanWritingNull() {
        var json = ToolErrorTemplates.structuredJson(ToolErrorTemplates.webBlocked("loopback address"));

        var error = JsonParser.parseString(json).getAsJsonObject().getAsJsonObject("error");
        assertFalse(error.has("howToRetry"),
                "a null retry must be absent, not a JSON null a reader has to special-case");
    }

    /**
     * The story's "no tool returns an empty or null error" clause, checked at the source
     * rather than by driving every tool: a factory that shipped with a blank section would
     * hand the model a heading with nothing under it.
     */
    @Test
    void everyFactoryProducesAFullyPopulatedTemplate() throws Exception {
        var checked = new ArrayList<String>();
        for (var m : ToolErrorTemplates.class.getDeclaredMethods()) {
            if (!Modifier.isPublic(m.getModifiers()) || !Modifier.isStatic(m.getModifiers())) continue;
            if (m.getReturnType() != ErrorTemplate.class) continue;

            var t = (ErrorTemplate) m.invoke(null, (Object[]) sampleArgs(m));
            assertFalse(t.code().isBlank(), m.getName() + " produced a blank code");
            assertFalse(t.whatBroke().isBlank(), m.getName() + " produced a blank whatBroke");
            assertFalse(t.whatToCheck().isBlank(), m.getName() + " produced a blank whatToCheck");
            assertFalse(ToolErrorTemplates.render(t).isBlank(), m.getName() + " rendered blank");
            checked.add(m.getName());
        }
        assertTrue(checked.size() >= 20,
                "the sweep found only " + checked.size() + " factories — it has stopped matching");
    }

    private static Object[] sampleArgs(Method m) {
        return Arrays.stream(m.getParameterTypes())
                .<Object>map(type -> type == int.class ? 1 : type == boolean.class ? Boolean.TRUE : "sample").toArray();
    }

    // ── shell (AC: command, exit status, what to check) ───────────────────────

    @Test
    void aShellFailureNamesTheCommandTheStatusAndWhatToCheck() {
        var text = ToolErrorTemplates.render(ToolErrorTemplates.shellExitNonZero("frobnicate --all", 127));

        assertTrue(text.contains("frobnicate --all"), text);
        assertTrue(text.contains("127"), text);
        assertTrue(text.contains("not found on PATH"),
                "status 127 has a fixed meaning worth stating: " + text);
    }

    @Test
    void aTimeoutIsADifferentFailureFromANonZeroExit() {
        var timedOut = ToolErrorTemplates.shellTimedOut("sleep 600", 30);
        var exited = ToolErrorTemplates.shellExitNonZero("sleep 600", 1);

        assertNotEquals(timedOut.code(), exited.code());
        assertTrue(ToolErrorTemplates.render(timedOut).contains("larger 'timeout'"),
                "the remedy for a timeout is the timeout, not the command");
        assertTrue(ToolErrorTemplates.render(timedOut).contains("'background': true"),
                "a server or a long build is told to run in the background (JCLAW-1575)");
    }

    /**
     * JF-826: a command the fence refuses while a process does not answer its scan is told to retry, not that this
     * host's sandbox is broken, which tells the model never to retry.
     */
    @Test
    void aFenceHeldUpByAStuckProcessSaysToRetryRatherThanThatTheSandboxIsBroken() {
        var reason = "the fence's read of process 41 (Xvfb) has not finished in 5 s, and it starts nothing until it"
                + " knows which display cookies the running processes name";
        var heldUp = ToolErrorTemplates.shellFenceHeldUp("ls", reason);

        assertEquals(new ErrorTemplate("shell_fence_held_up", "`ls` did not run: " + reason + ".",
                "A program running as JClaw's user is not answering, for example one stuck on a network folder, and"
                        + " the Main Agent's fence starts no command that could read that program's display key.",
                "Retry in a little while: commands run again once that process answers. If they keep failing the"
                        + " same way, tell the operator which process is stuck."), heldUp);
        assertNotEquals(ToolErrorTemplates.shellSandboxUnavailable("ls", reason).code(), heldUp.code());
    }

    /** JF-829: a folder of a loosened server's stops the command, so the operator is told to change it, not the sandbox. */
    @Test
    void aFolderTheSandboxCannotProtectIsNamedRatherThanTheSandboxCalledBroken() {
        var reason = "the sandbox cannot protect what is in /srv/dark for an MCP server that runs with fewer limits: JClaw"
                + " may not list that folder. Make it readable to JClaw's user (chmod u+r)";
        assertEquals(new ErrorTemplate("shell_server_files_unprotected", "`ls` did not run: " + reason + ".",
                "JClaw refuses the command rather than run it where it could change what that server starts.",
                "Do not retry. Tell the operator what to change, as above: commands run again once it is done."),
                ToolErrorTemplates.shellServerFilesUnprotected("ls", reason));
    }

    /** JF-1610: the sandbox works, and only the operator can open the folder to JClaw again. */
    @Test
    void aFolderOfJClawsOwnTheSandboxCannotCoverIsNamedRatherThanTheSandboxCalledBroken() {
        var reason = "the sandbox cannot cover /srv/kept/backups, a folder of JClaw's own: java.nio.file.AccessDeniedException:"
                + " /srv/kept/backups. Make /srv/kept a folder that JClaw's user can open and write (chmod u+rwx)";
        assertEquals(new ErrorTemplate("shell_own_folder_uncovered", "`ls` did not run: " + reason + ".",
                "JClaw refuses the command rather than run it where it could open a folder JClaw keeps from it.",
                "Do not retry. Tell the operator what to change, as above: commands run again once it is done."),
                ToolErrorTemplates.shellOwnFolderUncovered("ls", reason));
    }

    /** JF-829: a command its sandbox did not start is told to try again, not that its file is not executable. */
    @Test
    void aCommandWhoseSandboxWasDisturbedSaysToSendItAgain() {
        assertEquals(new ErrorTemplate("shell_sandbox_disturbed",
                "`ls` did not run: while its sandbox started, another program moved or replaced a file or folder the sandbox"
                        + " protects, or a file system was mounted.",
                "Nothing is wrong with the command. A command that is still running, such as one started in the background,"
                        + " may be changing files there.",
                "Send the same command again. If it keeps failing the same way, tell the operator."),
                ToolErrorTemplates.shellSandboxDisturbed("ls"));
    }

    // ── filesystem ────────────────────────────────────────────────────────────

    /** Only a patch refused by its checks can say that nothing was written. */
    @Test
    void aPatchThatFailedWhileItWasAppliedSaysWhatIsNotAsItWas() {
        var undone = ToolErrorTemplates.fsPatchUndone("applying Add File 'a.txt' failed: no room", "");
        var notAllUndone = ToolErrorTemplates.fsPatchUndone("applying Add File 'a.txt' failed: no room",
                " 'b.txt' could not be removed: why.");

        assertEquals("The patch passed its checks and stopped at this operation. Every file it had changed by then is back as it was.",
                undone.whatToCheck());
        assertEquals("applying Add File 'a.txt' failed: no room. 'b.txt' could not be removed: why.", notAllUndone.whatBroke());
        assertEquals("The patch passed its checks and stopped at this operation. Every file it had changed by then is back as it was, "
                + "except those named above.", notAllUndone.whatToCheck());
        assertEquals(ToolErrorTemplates.fsPatchRejected("x").howToRetry(), notAllUndone.howToRetry());
    }

    // ── web (AC: unreachable vs timed out) ────────────────────────────────────

    @Test
    void hostUnreachableAndTimedOutAreDistinctWithDistinctRemedies() {
        var unresolved = ToolErrorTemplates.webHostUnresolved("https://nope.test/a", "nodename nor servname");
        var unreachable = ToolErrorTemplates.webHostUnreachable("https://x.test:81/a", "Connection refused");
        var timedOut = ToolErrorTemplates.webTimedOut("https://x.test/a", 30);

        assertEquals(3, Set.of(unresolved.code(), unreachable.code(), timedOut.code()).size(),
                "three failures whose remedies differ must not share a code");
        assertTrue(ToolErrorTemplates.render(unresolved).contains("Do not retry the same URL"));
        assertTrue(ToolErrorTemplates.render(timedOut).contains("Retry once"));
        assertTrue(ToolErrorTemplates.render(unreachable).contains("scheme and port"));
    }

    // ── backward compatibility ───────────────────────────────────────────────

    /**
     * A transcript recorded before this story has null in {@code tool_result_structured}.
     * Nothing about reading it back may depend on the new payload being there.
     */
    @Test
    void aFetchFailureDescribesTheFallbacksWithoutTheCodebasesOwnVocabulary() {
        for (boolean tried : new boolean[] {true, false}) {
            var t = ToolErrorTemplates.webFetchFailed("https://example.com/", "HTTP 403", tried);
            assertFalse(t.whatToCheck().contains("ladder"), t.whatToCheck());
            assertTrue(t.whatToCheck().contains("fallback"), t.whatToCheck());
            assertEquals(tried, t.whatToCheck().contains("failed as well"), t.whatToCheck());
        }
    }

    @Test
    void anEgressBanNamesWhatIsBannedAndNeverSendsTheModelBackToTheSameSite() {
        var country = ToolErrorTemplates.webEgressBanned("https://example.com/", "HTTP 403", true);
        var address = ToolErrorTemplates.webEgressBanned("https://example.com/", "HTTP 403", false);
        assertEquals(ToolErrorTemplates.WEB_EGRESS_BANNED, country.code());
        assertTrue(country.whatToCheck().contains("country"), country.whatToCheck());
        assertTrue(address.whatToCheck().contains("network or address"), address.whatToCheck());
        assertTrue(country.howToRetry().contains("will be refused too"), country.howToRetry());
    }

    @Test
    void aResultWithNoStructuredPayloadStillRendersAndVerifiesAsBefore() {
        var legacySuccess = ToolRegistry.ToolResult.text("File written successfully: notes.md");
        var legacyFailure = ToolRegistry.ToolResult.text("Error: File not found: notes.md");

        assertNull(legacySuccess.structuredJson());
        assertNull(legacyFailure.structuredJson());
        assertEquals(ToolResultVerifier.Verdict.OK,
                ToolResultVerifier.check("filesystem", legacySuccess).verdict());
        assertEquals(ToolResultVerifier.Verdict.ERROR_REPORTED,
                ToolResultVerifier.check("filesystem", legacyFailure).verdict());
    }

    @Test
    void aConvertedFailureIsStillDispatchedRatherThanARefusal() {
        var result = ToolRegistry.ToolResult.error(ToolErrorTemplates.shellEmptyCommand());

        assertTrue(result.dispatched(),
                "the tool ran and reported a problem — JCLAW-883's distinction must not move");
        assertTrue(result.attachments().isEmpty());
        assertNull(result.videoJob());
    }
}
