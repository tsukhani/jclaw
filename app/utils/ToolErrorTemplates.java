package utils;

import com.google.gson.JsonObject;
import org.jspecify.annotations.Nullable;

import java.util.Map;

/**
 * The tool-surface error templates (JCLAW-1132): one factory per class of tool failure,
 * plus the two renderings a tool result needs.
 *
 * <p>Separate from {@link ErrorTemplates} because that registry maps a fixed code to fixed
 * prose, and a tool failure is never fixed prose — it carries the command, the path, the URL
 * or the exit status that makes it actionable. So these are parameterized factories rather
 * than table rows, and a <em>code</em> is a class of failure sharing one remedy, not one
 * message: {@code fs_edit_rejected} covers every malformed entry in an {@code editFile}
 * batch, because "re-send the batch with the entry corrected" is the answer to all of them.
 *
 * <p>The audience is the model, not a person. A tool error the model cannot act on is one it
 * retries verbatim, so every template here names what to check; {@code howToRetry} is null
 * only where retrying is genuinely wrong.
 */
public final class ToolErrorTemplates {

    private ToolErrorTemplates() {}

    // === codes ===
    public static final String SHELL_EMPTY_COMMAND = "shell_empty_command";
    public static final String SHELL_NOT_ALLOWED = "shell_not_allowed";
    public static final String SHELL_WORKDIR_REFUSED = "shell_workdir_refused";
    public static final String SHELL_SPAWN_FAILED = "shell_spawn_failed";
    public static final String SHELL_INTERRUPTED = "shell_interrupted";
    public static final String SHELL_EXIT_NONZERO = "shell_exit_nonzero";
    public static final String SHELL_TIMED_OUT = "shell_timed_out";
    public static final String SHELL_STOPPED = "shell_stopped";
    public static final String SHELL_SANDBOX_UNAVAILABLE = "shell_sandbox_unavailable";
    public static final String SHELL_FENCE_HELD_UP = "shell_fence_held_up";
    public static final String SHELL_SANDBOX_DISTURBED = "shell_sandbox_disturbed";
    public static final String SHELL_MAC_APPS_CLOSED = "shell_mac_apps_closed";
    public static final String SHELL_SERVER_FILES_UNPROTECTED = "shell_server_files_unprotected";
    public static final String SHELL_OWN_FOLDER_UNCOVERED = "shell_own_folder_uncovered";
    public static final String SHELL_WORKSPACE_LINKED = "shell_workspace_linked";
    public static final String SHELL_WORKSPACE_REPLACED = "shell_workspace_replaced";

    public static final String FS_PATH_MISSING = "fs_path_missing";
    public static final String FS_PATH_REFUSED = "fs_path_refused";
    public static final String FS_WORKSPACE_LINKED = "fs_workspace_linked";
    public static final String FS_READ_ONLY = "fs_read_only";
    public static final String FS_CREDENTIALS = "fs_credentials";
    public static final String FS_JCLAW_FOLDER = "fs_jclaw_folder";
    public static final String FS_PROGRAM_FILES = "fs_program_files";
    public static final String FS_SYSTEM_FOLDER = "fs_system_folder";
    public static final String FS_SERVER_PROGRAM = "fs_server_program";
    public static final String FS_FOLDER_READ_ONLY = "fs_folder_read_only";
    public static final String FS_FOLDER_LINK = "fs_folder_link";
    public static final String FS_NOT_FOUND = "fs_not_found";
    public static final String FS_NOT_A_DIRECTORY = "fs_not_a_directory";
    public static final String FS_TOO_LARGE = "fs_too_large";
    public static final String FS_IO_FAILURE = "fs_io_failure";
    public static final String FS_UNKNOWN_ACTION = "fs_unknown_action";
    public static final String FS_APPEND_UNSUPPORTED = "fs_append_unsupported";
    public static final String FS_EDIT_REJECTED = "fs_edit_rejected";
    public static final String FS_LINE_OP_REJECTED = "fs_line_op_rejected";
    public static final String FS_PATCH_REJECTED = "fs_patch_rejected";
    public static final String FS_MASK_IN_WRITE = "fs_mask_in_write";

    private static final String PATCH_RETRY = "Re-read the files the patch touches, then re-send the corrected patch — or "
            + "make the same change with editFile, which needs no patch grammar.";

    public static final String WEB_HOST_UNRESOLVED = "web_host_unresolved";
    public static final String WEB_HOST_UNREACHABLE = "web_host_unreachable";
    public static final String WEB_TIMED_OUT = "web_timed_out";
    public static final String WEB_TLS_FAILED = "web_tls_failed";
    public static final String WEB_BLOCKED = "web_blocked";
    public static final String WEB_FETCH_FAILED = "web_fetch_failed";
    public static final String WEB_EGRESS_BANNED = "web_egress_banned";
    public static final String WEB_OUTPUT_FAILED = "web_output_failed";
    public static final String WEB_BAD_URL = "web_bad_url";
    public static final String WEB_BAD_ARGUMENT = "web_bad_argument";

    public static final String MCP_BAD_ARGUMENTS = "mcp_bad_arguments";
    public static final String MCP_NOT_ALLOWED = "mcp_not_allowed";
    public static final String MCP_CONNECTION_FAILED = "mcp_connection_failed";
    public static final String MCP_PROTOCOL_FAILED = "mcp_protocol_failed";
    public static final String MCP_TOOL_REPORTED_ERROR = "mcp_tool_reported_error";

    // === rendering ===

    /**
     * The text the model reads.
     *
     * <p>The head is {@code "Error: "} rather than {@link ErrorRendering}'s
     * {@code "What broke: "} because {@code ToolResultVerifier.looksLikeError} classifies a
     * tool failure by that prefix — rendering the shared way would leave every converted
     * failure scoring a clean pass (JCLAW-836).
     */
    public static String render(ErrorTemplate template) {
        var out = new StringBuilder("Error: ").append(template.whatBroke())
                .append("\n\nWhat to check: ").append(template.whatToCheck());
        if (template.hasRetry()) {
            out.append("\n\nHow to retry: ").append(template.howToRetry());
        }
        return out.toString();
    }

    /**
     * The same failure as a JSON object, for {@code ToolResult.structuredJson} — which
     * already persists to {@code message.tool_result_structured}, so carrying it there
     * needs no schema change and a transcript recorded before this simply has null.
     */
    public static String structuredJson(ErrorTemplate template) {
        var envelope = new JsonObject();
        envelope.add("error", asJsonObject(template));
        return envelope.toString();
    }

    /** The error object on its own, for a tool whose result text is already a JSON envelope. */
    public static JsonObject asJsonObject(ErrorTemplate template) {
        var error = new JsonObject();
        error.addProperty("code", template.code());
        error.addProperty("whatBroke", template.whatBroke());
        error.addProperty("whatToCheck", template.whatToCheck());
        if (template.hasRetry()) error.addProperty("howToRetry", template.howToRetry());
        return error;
    }

    // === shell ===

    public static ErrorTemplate shellEmptyCommand() {
        return new ErrorTemplate(SHELL_EMPTY_COMMAND,
                "command is required and must not be empty.",
                "The 'command' argument was absent, null or whitespace only.",
                "Re-send the call with the shell command line in 'command'.");
    }

    public static ErrorTemplate shellNotAllowed(String firstToken, String allowed) {
        return new ErrorTemplate(SHELL_NOT_ALLOWED,
                "Command '%s' is not in the allowed commands list. Allowed: %s".formatted(firstToken, allowed),
                "The allowlist matches the first token of the command line, by full path or basename. "
                        + "Only the operator can widen it.",
                "Use one of the allowed commands, or ask the operator to add '%s'.".formatted(firstToken));
    }

    public static ErrorTemplate shellMacAppsClosed(String command, String reason, String fix) {
        return new ErrorTemplate(SHELL_MAC_APPS_CLOSED,
                "`%s` was kept from opening or controlling another Mac app.".formatted(command), reason, fix);
    }

    public static ErrorTemplate shellWorkdirRefused(String detail) {
        return new ErrorTemplate(SHELL_WORKDIR_REFUSED, detail,
                "'workdir' is resolved inside the agent workspace; an absolute path or a symlink "
                        + "leading outside it is refused.",
                "Re-send with a workdir relative to the workspace, or omit it to run at the workspace root.");
    }

    public static ErrorTemplate shellSpawnFailed(String command, String detail) {
        return new ErrorTemplate(SHELL_SPAWN_FAILED,
                "The shell could not be started for `%s`: %s".formatted(command, detail),
                "This is a failure to launch the process at all, not a failure of the command — "
                        + "an unreadable working directory or an exhausted process table look like this.",
                "Retry once. If it fails the same way, the host cannot run commands right now; stop and report it.");
    }

    public static ErrorTemplate shellSandboxUnavailable(String command, String reason) {
        return new ErrorTemplate(SHELL_SANDBOX_UNAVAILABLE,
                ("`%s` did not run: every agent runs shell commands inside the OS sandbox, the Main Agent's "
                        + "fenced from JClaw's own files, and this host cannot start one (%s).").formatted(command, reason),
                "JClaw refuses the command rather than run it unconfined.",
                "Do not retry. Tell the operator that this host's sandbox is not working.");
    }

    public static ErrorTemplate shellFenceHeldUp(String command, String reason) {
        return new ErrorTemplate(SHELL_FENCE_HELD_UP, "`%s` did not run: %s.".formatted(command, reason),
                "A program running as JClaw's user is not answering, for example one stuck on a network folder, and"
                        + " the Main Agent's fence starts no command that could read that program's display key.",
                "Retry in a little while: commands run again once that process answers. If they keep failing the"
                        + " same way, tell the operator which process is stuck.");
    }

    public static ErrorTemplate shellServerFilesUnprotected(String command, String reason) {
        return new ErrorTemplate(SHELL_SERVER_FILES_UNPROTECTED, "`%s` did not run: %s.".formatted(command, reason),
                "JClaw refuses the command rather than run it where it could change what that server starts.",
                "Do not retry. Tell the operator what to change, as above: commands run again once it is done.");
    }

    public static ErrorTemplate shellOwnFolderUncovered(String command, String reason) {
        return new ErrorTemplate(SHELL_OWN_FOLDER_UNCOVERED, "`%s` did not run: %s.".formatted(command, reason),
                "JClaw refuses the command rather than run it where it could open a folder JClaw keeps from it.",
                "Do not retry. Tell the operator what to change, as above: commands run again once it is done.");
    }

    public static ErrorTemplate shellWorkspaceLinked(String command, String reason) {
        return new ErrorTemplate(SHELL_WORKSPACE_LINKED, "`%s` did not run: %s.".formatted(command, reason),
                "JClaw refuses every command of this agent while its workspace leads to a folder JClaw keeps from it or to"
                        + " another agent's workspace, or to one that holds either.",
                "Do not retry. Tell the operator what to change, as above: commands run again once it is done.");
    }

    public static ErrorTemplate shellWorkspaceReplaced(String command, String reason) {
        return new ErrorTemplate(SHELL_WORKSPACE_REPLACED, "`%s` did not run: %s.".formatted(command, reason),
                "Nothing is wrong with the command. Another program is changing the folder this agent works in, and JClaw"
                        + " opens no folder it has not checked.",
                "Send the same command again. If it keeps failing the same way, tell the operator.");
    }

    public static ErrorTemplate shellSandboxDisturbed(String command) {
        return new ErrorTemplate(SHELL_SANDBOX_DISTURBED,
                ("`%s` did not run: while its sandbox started, another program moved or replaced a file or folder the"
                        + " sandbox protects, or a file system was mounted.").formatted(command),
                "Nothing is wrong with the command. A command that is still running, such as one started in the"
                        + " background, may be changing files there.",
                "Send the same command again. If it keeps failing the same way, tell the operator.");
    }

    public static ErrorTemplate shellInterrupted(String command) {
        return new ErrorTemplate(SHELL_INTERRUPTED,
                "Execution of `%s` was interrupted before it finished.".formatted(command),
                "The turn was canceled or the server is shutting down; the command's own state is unknown.",
                "Check whether the command had already taken effect before running it again.");
    }

    public static ErrorTemplate shellExitNonZero(String command, int exitCode) {
        return new ErrorTemplate(SHELL_EXIT_NONZERO,
                "`%s` exited with status %d.".formatted(command, exitCode),
                exitCheckAdvice(exitCode),
                "Read the 'output' field for the command's own diagnosis, fix what it names, then re-run.");
    }

    public static ErrorTemplate shellTimedOut(String command, int timeoutSeconds) {
        return new ErrorTemplate(SHELL_TIMED_OUT,
                "`%s` was killed after %d seconds and did not finish.".formatted(command, timeoutSeconds),
                "'output' holds whatever it printed before the kill. A command that waits on input "
                        + "never finishes here — nothing is attached to its stdin.",
                "Re-run with a larger 'timeout', or narrow the command so it completes inside one. A server or a "
                        + "long build belongs in the background: re-run it with 'background': true and read its "
                        + "output file later.");
    }

    public static ErrorTemplate shellStopped(String command) {
        return new ErrorTemplate(SHELL_STOPPED,
                "`%s` was stopped because its turn was stopped.".formatted(command),
                "The operator stopped the turn; the command and every process it started were killed.",
                "Check whether the command had already taken effect before running it again.");
    }

    /** Exit statuses whose meaning is fixed by POSIX shells; everything else is the command's own. */
    private static String exitCheckAdvice(int exitCode) {
        return switch (exitCode) {
            case 1 -> "Status 1 is the general failure code; what failed is in the command's own output.";
            case 2 -> "Status 2 usually means the arguments were wrong, not that the work failed.";
            case 126 -> "Status 126 means the file was found but is not executable.";
            case 127 -> "Status 127 means the command was not found on PATH.";
            case 130 -> "Status 130 means the process was interrupted.";
            default -> exitCode > 128
                    ? "A status above 128 means a signal killed the process (signal %d)."
                            .formatted(exitCode - 128)
                    : "The status is defined by the command itself; its output says what it means.";
        };
    }

    // === filesystem ===

    public static ErrorTemplate fsPathMissing(String action) {
        return new ErrorTemplate(FS_PATH_MISSING,
                "action '%s' requires a 'path' field".formatted(action),
                "Every filesystem action except applyPatch takes a workspace-relative 'path'.",
                "Re-send the call with 'path' set.");
    }

    /** {@code detail} is a guard's own message, which for a {@code SecurityException} can be absent. */
    public static ErrorTemplate fsPathRefused(@Nullable String detail) {
        return new ErrorTemplate(FS_PATH_REFUSED,
                detail == null || detail.isBlank() ? "The path is outside the agent workspace." : detail,
                "Paths are resolved inside the agent workspace; '..', an absolute path, or a symlink "
                        + "leading outside it is refused.",
                "Re-send with a path relative to the workspace root.");
    }

    /** {@code reason} is why {@code WorkspaceFiles.workspacePath} refuses the agent's workspace, for any tool that uses it. */
    public static ErrorTemplate fsWorkspaceLinked(@Nullable String reason) {
        return new ErrorTemplate(FS_WORKSPACE_LINKED, reason + ".",
                "JClaw opens no file for an agent while its workspace leads to a folder JClaw keeps from it or to another"
                        + " agent's workspace, to one that holds either, or out of the workspaces folder.",
                "Do not retry. Tell the operator what to change, as above: the files open again once it is done.");
    }

    public static ErrorTemplate fsReadOnly(String agentName) {
        return new ErrorTemplate(FS_READ_ONLY,
                "The built-in skills (%s) are read-only for agent '%s'.".formatted(String.join(", ", BuiltInSkills.NAMES),
                        agentName),
                "Only the 'main' agent may change a built-in skill. Other agents use them and author skills "
                        + "of their own, but alter none of them. To get an updated copy, ask the user to drag it "
                        + "from the global skills registry onto this agent's card.",
                null);
    }

    /**
     * JF-361: a tool result shows a credential as {@code [masked: NAME]} or {@code [redacted]}, so a file read and
     * written back would save that text over the real value.
     */
    public static ErrorTemplate fsMaskInWrite(String what) {
        return new ErrorTemplate(FS_MASK_IN_WRITE,
                "This write would put '[masked: …]' or '[redacted]' into %s more times than it holds now.".formatted(what),
                "JClaw shows a credential as that text in what tools return, so writing it would replace the real value."
                        + " Nothing was written.",
                "Change only the lines you need with editFile, leaving the masked lines out of oldText and newText."
                        + " If the file needs a new credential, ask the operator to put it there.");
    }

    /** JF-394: a global path of the Main Agent's that lies in one of JClaw's own folders, as its shell's fence hides them. */
    public static ErrorTemplate fsJclawFolder(String path) {
        return new ErrorTemplate(FS_JCLAW_FOLDER,
                ("'%s' is in one of JClaw's own folders (data, certs, logs or backups). No agent tool changes any of them, and "
                        + "the main agent may read only the logs and the backups.").formatted(path),
                "data and certs hold JClaw's database and its keys. JClaw's own data is reached through the jclaw_api tool.",
                null);
    }

    /** JF-394: a write to JClaw's program files through a global path, which the Main Agent's shell may only read. */
    public static ErrorTemplate fsProgramFiles(String path) {
        return new ErrorTemplate(FS_PROGRAM_FILES,
                "'%s' is in JClaw's program files, which the main agent may read but not change.".formatted(path),
                "JClaw's code, its framework and the Gradle caches load on the next restart, so they stay read-only. "
                        + "The workspaces inside them can be changed.",
                null);
    }

    /** JF-1664: a write to a system folder while JClaw runs as root in a container, which the Main Agent's shell may only read. */
    public static ErrorTemplate fsSystemFolder(String path) {
        return new ErrorTemplate(FS_SYSTEM_FOLDER,
                "'%s' is in a system folder, which the main agent may read but not change in a container.".formatted(path),
                "JClaw runs in a container, whose programs, libraries and system settings stay read-only. "
                        + "The workspace, the home folder and /tmp can be changed.",
                null);
    }

    /**
     * JF-731: a write to what a stdio MCP server the operator has loosened runs at its start, which no agent may change
     * while it can do more than the agent's own commands.
     */
    public static ErrorTemplate fsServerProgram(String path) {
        return new ErrorTemplate(FS_SERVER_PROGRAM,
                ("'%s' is part of a program an MCP server starts, and the operator lets that server do more than your"
                        + " own commands can, so no agent tool changes it.").formatted(path),
                "Changed code would run with what the operator let that server do the next time it starts. The program"
                        + " stays read-only while the server runs without the fence, may read files in JClaw's own folders"
                        + " or may open apps.",
                "Ask the operator to change the program, or to turn those settings off for the server while you work on"
                        + " it.");
    }

    /** JF-1684: a write in a folder outside the workspace that the operator opened to the agent for reading. */
    public static ErrorTemplate fsFolderReadOnly(String path) {
        return new ErrorTemplate(FS_FOLDER_READ_ONLY,
                "'%s' is in a folder the operator lets you read but not change.".formatted(path),
                "The operator sets this for each folder on the agent's page.",
                "Do not retry. Write in your workspace, or ask the operator to set the folder to Read and change.");
    }

    /** JF-1685: a path in such a folder that could be a file from outside it. */
    public static ErrorTemplate fsFolderLink(String path) {
        return new ErrorTemplate(FS_FOLDER_LINK,
                "'%s' is in a folder the operator opened to you, but may lead out of it.".formatted(path),
                "This tool opens no link there that leads out of the folder or nowhere, and no file with a second name (a "
                        + "hard link), which can also be in a folder the operator did not open.",
                "Do not retry. Use another file, or ask the operator for a copy of this one.");
    }

    public static ErrorTemplate fsCredentials(String path) {
        return new ErrorTemplate(FS_CREDENTIALS,
                "'%s' holds a skill's credentials or what a skill saved for its next run, which no agent tool opens."
                        .formatted(path),
                "A skill's own scripts read these files: run the skill's script instead of reading or sending the "
                        + "file. The operator manages a skill's secrets and settings on the Skills page.",
                null);
    }

    public static ErrorTemplate fsNotFound(String name) {
        return new ErrorTemplate(FS_NOT_FOUND,
                "File not found: %s".formatted(name),
                "The path is resolved relative to the workspace root, not to any earlier call's directory.",
                "List the directory with the listFiles action to find the real name, then retry.");
    }

    public static ErrorTemplate fsNotADirectory(String name) {
        return new ErrorTemplate(FS_NOT_A_DIRECTORY,
                "Not a directory: %s".formatted(name),
                "listFiles takes a directory; this path is a regular file or does not exist.",
                "Use the readFile action for a file, or listFiles on its parent directory.");
    }

    public static ErrorTemplate fsTooLarge(String whatBroke) {
        return new ErrorTemplate(FS_TOO_LARGE, whatBroke,
                "The cap bounds one tool result, not the file — the file itself is intact.",
                "Use the 'documents' tool's readDocument action for rich formats, or replace the file "
                        + "wholesale with writeFile instead of editing it in place.");
    }

    public static ErrorTemplate fsIoFailure(String whatBroke) {
        return new ErrorTemplate(FS_IO_FAILURE, whatBroke,
                "The path resolved but the operating system refused the operation — a directory where "
                        + "a file was expected, a permission bit, or a full disk.",
                "Check the path names a regular file, then retry once.");
    }

    public static ErrorTemplate fsUnknownAction(String action, String validActions) {
        return new ErrorTemplate(FS_UNKNOWN_ACTION,
                "Unknown action '%s'. Valid actions: %s".formatted(action, validActions),
                "The action list is closed; a name outside it is never accepted, however plausible.",
                "Re-send with one of the listed actions.");
    }

    public static ErrorTemplate fsAppendUnsupported() {
        return new ErrorTemplate(FS_APPEND_UNSUPPORTED,
                "appendFile is not supported for SKILL.md files.",
                "A skill definition's version is bumped deterministically on write, and an append "
                        + "is ambiguous against that.",
                "Use writeFile for a full replacement (version bumps are handled automatically), or "
                        + "editFile to patch specific sections.");
    }

    /**
     * Anything that makes an {@code editFile} batch unusable — a malformed entry, an empty
     * or ambiguous {@code oldText}, a bad regex. One code because the remedy is one thing:
     * correct the entry and re-send. Nothing was written; the file is untouched.
     */
    public static ErrorTemplate fsEditRejected(String whatBroke) {
        return new ErrorTemplate(FS_EDIT_REJECTED, whatBroke,
                "Edits apply atomically, so nothing was written and the file is unchanged. Each "
                        + "oldText must match exactly once against the file as the earlier edits left it.",
                "Re-read the file, then re-send the whole batch with the entry corrected and enough "
                        + "surrounding context to make each oldText unique.");
    }

    /** The {@code editLines} equivalent of {@link #fsEditRejected}. */
    public static ErrorTemplate fsLineOpRejected(String whatBroke) {
        return new ErrorTemplate(FS_LINE_OP_REJECTED, whatBroke,
                "Operations validate before any is applied, so nothing was written. Line numbers are "
                        + "1-indexed, endLine is inclusive, and every operation addresses the file's "
                        + "ORIGINAL coordinates rather than the state the previous ones would leave.",
                "Re-read the file to get current line numbers, then re-send the whole batch corrected.");
    }

    /** The {@code applyPatch} equivalent of {@link #fsEditRejected}. */
    public static ErrorTemplate fsPatchRejected(String whatBroke) {
        return new ErrorTemplate(FS_PATCH_REJECTED, whatBroke,
                "The whole patch is validated before any file is touched, so nothing was written. The "
                        + "body must sit between *** Begin Patch and *** End Patch, and context lines "
                        + "must match the file exactly.", PATCH_RETRY);
    }

    /**
     * {@link #fsPatchRejected} for a patch that failed while it was applied.
     *
     * @param notUndone what could not be put back, a sentence for each file with a space before it, or empty where all was
     */
    public static ErrorTemplate fsPatchUndone(String whatBroke, String notUndone) {
        var allUndone = notUndone.isEmpty();
        return new ErrorTemplate(FS_PATCH_REJECTED, allUndone ? whatBroke : whatBroke + "." + notUndone,
                "The patch passed its checks and stopped at this operation. Every file it had changed by then is "
                        + "back as it was" + (allUndone ? "." : ", except those named above."),
                PATCH_RETRY);
    }

    // === web ===

    public static ErrorTemplate webBadUrl(String detail) {
        return new ErrorTemplate(WEB_BAD_URL,
                "could not parse url: %s".formatted(detail),
                "The 'url' argument is not a URL — a bare hostname or a search phrase looks like this.",
                "Re-send with an absolute URL including its scheme, e.g. https://example.com/page.");
    }

    public static ErrorTemplate webBadArgument(String detail) {
        return new ErrorTemplate(WEB_BAD_ARGUMENT,
                "invalid argument: %s".formatted(detail),
                "An output argument could not be used as given, so nothing was fetched.",
                "Correct the named argument and re-send; the URL itself was not the problem.");
    }

    /**
     * DNS said no such host. Split from {@link #webHostUnreachable} and {@link #webTimedOut}
     * because the three remedies differ: a name to correct, a service to wait on, a request
     * to make smaller.
     */
    public static ErrorTemplate webHostUnresolved(String url, String detail) {
        return new ErrorTemplate(WEB_HOST_UNRESOLVED,
                "The host in %s could not be resolved: %s".formatted(url, detail),
                "DNS has no record for that name — a typo, a host that no longer exists, or an "
                        + "internal name this machine cannot see.",
                "Check the spelling of the host. Do not retry the same URL; it will fail identically.");
    }

    public static ErrorTemplate webHostUnreachable(String url, String detail) {
        return new ErrorTemplate(WEB_HOST_UNREACHABLE,
                "The host serving %s resolved but refused or dropped the connection: %s".formatted(url, detail),
                "The name is right and the network reached it — nothing is listening on that port, or a "
                        + "firewall closed the connection. Unlike a timeout, the answer came back immediately.",
                "Check the scheme and port. Retrying helps only if the service is restarting; a longer "
                        + "timeout cannot.");
    }

    public static ErrorTemplate webTimedOut(String url, int seconds) {
        return new ErrorTemplate(WEB_TIMED_OUT,
                "Request timed out after %d seconds fetching %s".formatted(seconds, url),
                "The host accepted the connection and then did not answer in time — it is slow or "
                        + "overloaded, not absent. A host that was absent would have failed at once.",
                "Retry once; if it times out again, fetch a smaller or more specific page on that host.");
    }

    public static ErrorTemplate webTlsFailed(String url, String detail) {
        return new ErrorTemplate(WEB_TLS_FAILED,
                ("SSL/TLS certificate verification failed for %s: %s. The site may have an expired, "
                        + "self-signed, or invalid certificate.").formatted(url, detail),
                "Verification is not negotiable here, so this URL cannot be fetched over https as it stands.",
                "Try the site's canonical hostname, which often has a valid certificate for the same content.");
    }

    public static ErrorTemplate webBlocked(String detail) {
        return new ErrorTemplate(WEB_BLOCKED,
                "URL rejected by SSRF guard: %s".formatted(detail),
                "A deliberate refusal, not a network failure: the scheme or the address is one this "
                        + "call may not fetch, such as a private or loopback address.",
                null);
    }

    /** {@code fallbacksTried} is false when no fallback was attempted: none could help, none is installed, or the budget is spent. */
    public static ErrorTemplate webFetchFailed(String url, String detail, boolean fallbacksTried) {
        return new ErrorTemplate(WEB_FETCH_FAILED,
                "Fetching %s failed: %s".formatted(url, detail),
                fallbacksTried
                        ? "The site answered with an error, commonly a 4xx or 5xx, and every fallback way of "
                                + "fetching the page failed as well."
                        : "The site answered with an error, commonly a 4xx or 5xx. No fallback way of fetching "
                                + "the page was tried.",
                "Try a different URL on the same site, or a search to find another source for the content.");
    }

    /**
     * The site's CDN bans this server's egress — its country ({@code geo}) or its network or address —
     * so every way of fetching it from here is refused alike. Split from {@link #webFetchFailed}
     * because another URL on the same site is exactly the wrong remedy.
     */
    public static ErrorTemplate webEgressBanned(String url, String detail, boolean geo) {
        var banned = geo ? "country" : "network or address";
        return new ErrorTemplate(WEB_EGRESS_BANNED,
                "Fetching %s was refused: %s".formatted(url, detail),
                "The site bans this server's %s, so every way of fetching it from here is refused alike; "
                        .formatted(banned) + "no fallback was tried.",
                "Another URL on the same site will be refused too. Find another source for the content, or "
                        + "tell the user the site blocks this server's " + banned
                        + ": the operator can route scraping through a proxy elsewhere.");
    }

    public static ErrorTemplate webOutputFailed(String url, String detail) {
        return new ErrorTemplate(WEB_OUTPUT_FAILED,
                "%s was fetched, but its content could not be returned: %s".formatted(url, detail),
                "JClaw failed while turning the page into the requested output or saving it. The site answered, so "
                        + "the URL is not the problem.",
                "Ask for another 'format', without 'extract' or 'metadata'. The same call will fail again.");
    }

    // --- MCP (JCLAW-1132 follow-up) ---
    // Connection, protocol and tool-level failures stay apart, as the invoker already splits them
    // with `throws IOException, McpException`: IOException is transport, McpException a
    // JSON-RPC error, a contract violation or a timeout. Every one names the server — an operator
    // running several cannot act on "an MCP tool failed".

    public static ErrorTemplate mcpConnectionFailed(String server, String tool, String detail) {
        return new ErrorTemplate(MCP_CONNECTION_FAILED,
                "Could not reach MCP server '%s' to run `%s`: %s".formatted(server, tool, detail),
                ("The failure was at the transport, so the server never answered — it may be "
                        + "stopped, still starting, or listening somewhere other than its configured "
                        + "address. The MCP Servers page shows %s's connection state.")
                        .formatted(server),
                ("Tell the user '%s' is unreachable: only the operator can reconnect it, from the "
                        + "MCP Servers page. Run the tool again once it is connected.").formatted(server));
    }

    public static ErrorTemplate mcpProtocolFailed(String server, String tool, String detail) {
        return new ErrorTemplate(MCP_PROTOCOL_FAILED,
                "MCP server '%s' answered `%s` with a protocol error: %s".formatted(server, tool, detail),
                ("The server is reachable and replied, so this is not a connection problem — it "
                        + "returned a JSON-RPC error, broke the protocol contract, or took longer "
                        + "than the request timeout. A version mismatch between the server and its "
                        + "declared tool schema produces this too."),
                "Retry once in case it was a timeout; if it repeats, the server's own log is the "
                        + "thing to read.");
    }

    public static ErrorTemplate mcpToolReportedError(String server, String tool, String detail) {
        return new ErrorTemplate(MCP_TOOL_REPORTED_ERROR,
                "`%s` on MCP server '%s' ran and reported a failure: %s".formatted(tool, server, detail),
                "The call reached the tool and the tool rejected it, so the server and the "
                        + "connection are both fine — the argument values are what to look at.",
                "Correct the arguments and call it again.");
    }

    public static ErrorTemplate mcpNotAllowed(String server, String tool, String agent) {
        return new ErrorTemplate(MCP_NOT_ALLOWED,
                "`%s` on MCP server '%s' is not on the allowlist for agent '%s'."
                        .formatted(tool, server, agent),
                "A per-agent grant, not a connection problem: the server can be connected and its "
                        + "tools still ungranted.",
                "Ask the operator to grant this agent the server's tools in the agent editor. The "
                        + "grant is theirs to make, so do not call it again until they have.");
    }

    public static ErrorTemplate mcpBadArguments(String server, String tool, String detail) {
        return new ErrorTemplate(MCP_BAD_ARGUMENTS,
                "The arguments for `%s` on MCP server '%s' were not valid JSON: %s"
                        .formatted(tool, server, detail),
                "Nothing reached the server — the call was rejected here, before the wire.",
                "Re-send the call with a JSON object for the arguments.");
    }

    /**
     * Nothing static to register: the rows above are factories, so {@link ErrorTemplates#forCode}
     * falls back for these codes by design. It keeps this file in the registry's
     * one-file-per-surface merge (JCLAW-60).
     */
    static Map<String, ErrorTemplate> templates() {
        return Map.of();
    }
}
