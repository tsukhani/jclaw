package tools;

import agents.PersonaFileEdits;
import agents.ToolAction;
import agents.ToolRegistry;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import models.Agent;
import org.jspecify.annotations.Nullable;
import services.CredentialMask;
import services.HeldFiles;
import services.PersonaFileApprovals;
import services.WorkspaceFiles;
import tools.FsSupport.FsOutcome;
import utils.ErrorTemplate;
import utils.ToolErrorTemplates;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

public class FileSystemTools implements ToolRegistry.Tool {

    // === Action names ===
    private static final String ACTION_READ_FILE = "readFile";
    static final String ACTION_WRITE_FILE = "writeFile";
    static final String ACTION_APPEND_FILE = "appendFile";
    static final String ACTION_EDIT_FILE = "editFile";
    static final String ACTION_EDIT_LINES = "editLines";
    private static final String ACTION_APPLY_PATCH = "applyPatch";
    private static final String ACTION_LIST_FILES = "listFiles";

    /**
     * Every valid action, single-sourced so the schema enum and the unknown-action
     * error cannot drift. The enum is advisory — JCLAW-905 recorded a model sending
     * action names outside it and burning nine calls guessing — so the error has to
     * name the alternatives rather than only reject the input.
     */
    private static final List<String> ACTIONS = List.of(
            ACTION_READ_FILE, ACTION_WRITE_FILE, ACTION_APPEND_FILE,
            ACTION_LIST_FILES, ACTION_EDIT_FILE, ACTION_EDIT_LINES, ACTION_APPLY_PATCH);

    // === Argument keys (JSON field names on tool calls) ===
    private static final String ARG_ACTION = "action";
    private static final String SKILL_MD = "SKILL.md";
    static final String ARG_CONTENT = "content";
    private static final String ARG_EDITS = "edits";
    private static final String ARG_OPERATIONS = "operations";
    static final String ARG_OLD_TEXT = "oldText";
    static final String ARG_NEW_TEXT = "newText";
    static final String ARG_REGEX = "regex";
    static final String ARG_START_LINE = "startLine";
    static final String ARG_END_LINE = "endLine";
    private static final String ARG_PATCH = "patch";

    // === Line-op names ===
    static final String OP_REPLACE = "replace";
    static final String OP_DELETE = "delete";
    static final String OP_INSERT = "insert";

    @Override
    public String name() { return "filesystem"; }

    @Override
    public String serializationGroup() { return ToolRegistry.WORKSPACE_GROUP; }

    @Override
    public String category() { return "Files"; }

    @Override
    public String icon() { return "folder"; }

    @Override
    public String shortDescription() {
        return "Read, write, edit, list, and patch plain text files in the agent's workspace.";
    }

    @Override
    public boolean readsOnly(String argsJson) {
        var action = ToolRegistry.actionOf(argsJson);
        return ACTION_READ_FILE.equals(action) || ACTION_LIST_FILES.equals(action);
    }

    @Override
    public List<ToolAction> actions() {
        return List.of(
                new ToolAction(ACTION_READ_FILE,   "Read file content up to 1 MB"),
                new ToolAction(ACTION_WRITE_FILE,  "Create or overwrite a file with full content"),
                new ToolAction(ACTION_APPEND_FILE, "Append content to the end of a file, creating it if missing"),
                new ToolAction(ACTION_EDIT_FILE,   "Apply a batch of oldText → newText replacements atomically"),
                new ToolAction(ACTION_EDIT_LINES,  "Replace, insert, or delete specific 1-indexed line ranges atomically"),
                new ToolAction(ACTION_APPLY_PATCH, "Apply a multi-file unified diff patch"),
                new ToolAction(ACTION_LIST_FILES,  "List the contents of a directory")
        );
    }

    @Override
    public String description() {
        return """
                Read, write, edit, list, and patch plain text files in the agent's workspace. \
                Actions: \
                'readFile' reads a file (1 MB cap; use the 'documents' tool for PDF/DOCX/XLSX/PPTX). \
                'writeFile' creates or overwrites a file with its full content — use only for brand-new files or wholesale replacement. \
                'appendFile' appends content to the end of an existing file, or creates it if missing. Use this to build up large files across multiple tool calls when a single writeFile would exceed your output token budget (e.g. long markdown drafts, logs, incremental emission). The LLM picks the chunk size. \
                'editFile' is the DEFAULT for modifying an existing file: it applies a batch of {oldText, newText} replacements. Each oldText must appear exactly once in the file; include enough surrounding context to disambiguate. Edits apply atomically — if any entry fails, nothing is written. \
                'editLines' edits by 1-indexed inclusive line numbers when you already know which lines to change (e.g., after readFile). The file's native line endings (LF vs CRLF) and UTF-8 encoding are preserved. All operations validate before any are written. \
                'applyPatch' applies a multi-file patch in OpenClaw/unified-diff format (*** Update File: / *** Add File: / *** Delete File: / *** Move to:). All files are validated before any are written. \
                'listFiles' lists a directory. \
                Paths are relative to the workspace. The main agent, when its operator allows global paths, may also give an absolute or ~/ path outside it, except into JClaw's own data and certs folders. It may read JClaw's logs and program files, not change them. For rich document formats use the 'documents' tool — and for large rich documents, draft the markdown here via writeFile + appendFile, then call documents.renderDocument with the source path.""";
    }

    @Override
    public String summary() {
        return "Read, write, edit, list, and patch plain text files via the 'action' parameter: readFile, writeFile, appendFile, editFile, editLines, applyPatch, listFiles.";
    }

    @Override
    public Map<String, Object> parameters() {
        // `path` is required for every action except applyPatch (which encodes paths in the patch body),
        // and `edits`/`content`/`patch` are action-specific. JSON Schema's polymorphism is awkward across
        // providers, so we keep `required` minimal and validate action-specific fields inside execute().
        return Map.of(
                SchemaKeys.TYPE, SchemaKeys.OBJECT,
                SchemaKeys.PROPERTIES, Map.ofEntries(
                        Map.entry(ARG_ACTION, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                                SchemaKeys.ENUM, ACTIONS,
                                SchemaKeys.DESCRIPTION, "The file operation to perform")),
                        Map.entry("path", Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                                SchemaKeys.DESCRIPTION, "File or directory path relative to workspace, or absolute for the main agent when global paths are allowed (required for all actions except applyPatch)")),
                        Map.entry(ARG_CONTENT, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                                SchemaKeys.DESCRIPTION, "Content to write (for writeFile and appendFile actions)")),
                        Map.entry(ARG_EDITS, Map.of(SchemaKeys.TYPE, SchemaKeys.ARRAY,
                                SchemaKeys.DESCRIPTION, "List of {oldText, newText, regex?} replacements for editFile action",
                                SchemaKeys.ITEMS, Map.of(
                                        SchemaKeys.TYPE, SchemaKeys.OBJECT,
                                        SchemaKeys.PROPERTIES, Map.of(
                                                ARG_OLD_TEXT, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING),
                                                ARG_NEW_TEXT, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING),
                                                ARG_REGEX, Map.of(SchemaKeys.TYPE, SchemaKeys.BOOLEAN,
                                                        SchemaKeys.DESCRIPTION, "If true, treat oldText as a Java regex with $N backreferences in newText. Default false.")
                                        ),
                                        SchemaKeys.REQUIRED, List.of(ARG_OLD_TEXT, ARG_NEW_TEXT)
                                ))),
                        Map.entry(ARG_OPERATIONS, Map.of(SchemaKeys.TYPE, SchemaKeys.ARRAY,
                                SchemaKeys.DESCRIPTION, "Ordered list of line-range operations for editLines action. 1-indexed, inclusive endLine.",
                                SchemaKeys.ITEMS, Map.of(
                                        SchemaKeys.TYPE, SchemaKeys.OBJECT,
                                        SchemaKeys.PROPERTIES, Map.of(
                                                "op", Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                                                        SchemaKeys.ENUM, List.of(OP_REPLACE, OP_INSERT, OP_DELETE)),
                                                ARG_START_LINE, Map.of(SchemaKeys.TYPE, SchemaKeys.INTEGER, "minimum", 1,
                                                        SchemaKeys.DESCRIPTION, "1-indexed line number. For insert, content is placed before this line; use lineCount+1 to append."),
                                                ARG_END_LINE, Map.of(SchemaKeys.TYPE, SchemaKeys.INTEGER, "minimum", 1,
                                                        SchemaKeys.DESCRIPTION, "Inclusive end line. Required for replace/delete; ignored for insert."),
                                                ARG_CONTENT, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                                                        SchemaKeys.DESCRIPTION, "New text for replace/insert. Trailing newline is added automatically if missing. Ignored for delete.")
                                        ),
                                        SchemaKeys.REQUIRED, List.of("op", ARG_START_LINE)
                                ))),
                        Map.entry(ARG_PATCH, Map.of(SchemaKeys.TYPE, SchemaKeys.STRING,
                                SchemaKeys.DESCRIPTION, "Patch body for applyPatch action, wrapped in *** Begin Patch / *** End Patch"))
                ),
                SchemaKeys.REQUIRED, List.of(ARG_ACTION)
        );
    }

    @Override
    public String execute(String argsJson, Agent agent) {
        return executeRich(argsJson, agent).text();
    }

    /**
     * JCLAW-1132: a failure carries its {@code ErrorTemplate} in {@code structuredJson} as
     * well as in the text the model reads.
     */
    @Override
    public ToolRegistry.ToolResult executeRich(String argsJson, Agent agent) {
        var outcome = run(argsJson, agent);
        return outcome.failed()
                ? ToolRegistry.ToolResult.error(outcome.resolvedError())
                : ToolRegistry.ToolResult.text(outcome.text());
    }

    private static FsOutcome run(String argsJson, Agent agent) {
        var args = JsonParser.parseString(argsJson).getAsJsonObject();
        var action = args.get(ARG_ACTION).getAsString();

        // applyPatch encodes its paths inside the patch body, so it does not take a top-level `path` field.
        if (ACTION_APPLY_PATCH.equals(action)) {
            var patch = args.has(ARG_PATCH) ? args.get(ARG_PATCH).getAsString() : "";
            if (CredentialMask.mayHoldMask(patch) && patchAddsMasks(patch)) {
                return FsOutcome.fail(ToolErrorTemplates.fsMaskInWrite("the patched files"));
            }
            return FsPatchApplier.applyPatch(agent, patch);
        }

        var resolved = FsPaths.resolveTargetPath(args, agent, action);
        if (resolved.error() != null) return FsOutcome.fail(resolved.resolvedError());
        var credentialsError = FsPaths.checkSkillCredentials(action, resolved.resolvedWorkspace(),
                resolved.resolvedTarget(), args.get("path").getAsString());
        if (credentialsError != null) return FsOutcome.fail(credentialsError);

        var target = resolved.resolvedTarget();
        if (FsPaths.isMutatingAction(action)) {
            var refusal = changeRefusal(action, args, argsJson, agent, resolved.resolvedWorkspace(), target);
            if (refusal != null) return FsOutcome.fail(refusal);
        }
        var persona = FsPaths.isMutatingAction(action)
                ? PersonaFileEdits.personaFile(resolved.resolvedWorkspace(), target) : null;
        if (persona == null) return dispatchAction(action, args, agent, target);
        // JF-136: one lock over the read before, the write and the read after, so what is approved is exactly what this
        // call wrote, and an edit building on a change still waiting for the operator never approves that change.
        return FsLocks.withLock(target, () -> {
            var before = PersonaFileEdits.textOnDisk(agent, persona);
            var outcome = dispatchAction(action, args, agent, target);
            if (outcome.failed()) return outcome;
            var note = PersonaFileEdits.afterWrite(agent, persona, ACTION_WRITE_FILE.equals(action), before,
                    expectedText(action, args, before));
            return FsOutcome.ok(outcome.text() + "\n\n" + note);
        });
    }

    /**
     * Why {@code action} may not change {@code target}, or null when it may. The {@code documents} tool's append asks this
     * too, so a rule added here holds for both (JF-64).
     */
    static @Nullable ErrorTemplate changeRefusal(String action, JsonObject args, String argsJson, Agent agent,
                                                 Path workspace, Path target) {
        var builtIn = FsPaths.checkBuiltInSkillReadOnly(agent, workspace, target);
        if (builtIn != null) return builtIn;
        // JF-361: only a write whose arguments carry a mask reads the file it would replace.
        return CredentialMask.mayHoldMask(argsJson) && addsMasks(action, args, target)
                ? ToolErrorTemplates.fsMaskInWrite("'" + args.get("path").getAsString() + "'") : null;
    }

    /**
     * Whether the write leaves the file more masks than it holds: a masked read written back whole would save the mask
     * over the real value, while a page that already holds a mask can be rewritten as it is.
     */
    private static boolean addsMasks(String action, JsonObject args, Path target) {
        String before;
        try {
            var file = HeldFiles.attributes(target);
            before = file != null && file.isRegularFile() ? HeldFiles.readString(target) : "";
        } catch (IOException | UncheckedIOException _) {
            return false;
        }
        var after = expectedText(action, args, before);
        return after != null && CredentialMask.masksIn(after) > CredentialMask.masksIn(before);
    }

    /** Whether a unified diff's added lines carry more masks than its removed ones. */
    private static boolean patchAddsMasks(String patch) {
        int added = 0;
        int removed = 0;
        for (var line : patch.split("\n", -1)) {
            if (line.startsWith("+++ ") || line.startsWith("--- ")) continue;
            if (line.startsWith("+")) added += CredentialMask.masksIn(line);
            else if (line.startsWith("-")) removed += CredentialMask.masksIn(line);
        }
        return added > removed;
    }

    /** The text a write action makes of a file holding {@code before}, or null when it cannot be told. */
    private static @Nullable String expectedText(String action, JsonObject args, String before) {
        return switch (action) {
            case ACTION_WRITE_FILE -> stringArg(args, ARG_CONTENT);
            case ACTION_APPEND_FILE -> before + stringArg(args, ARG_CONTENT);
            case ACTION_EDIT_FILE -> args.has(ARG_EDITS) && args.get(ARG_EDITS).isJsonArray()
                    ? FsTextEditor.edited(before, args.getAsJsonArray(ARG_EDITS)) : null;
            case ACTION_EDIT_LINES -> args.has(ARG_OPERATIONS) && args.get(ARG_OPERATIONS).isJsonArray()
                    ? FsLineEditor.edited(before, args.getAsJsonArray(ARG_OPERATIONS)) : null;
            default -> null;
        };
    }

    /**
     * JF-136: only reading a file brings text into the conversation, and reading a persona file at its approved
     * version brings nothing the operator has not approved. Writes, edits, patches and listings return summaries.
     */
    @Override
    public boolean readsOutsideContent(String argsJson, Agent agent) {
        var args = JsonParser.parseString(argsJson).getAsJsonObject();
        if (!args.has(ARG_ACTION) || !ACTION_READ_FILE.equals(args.get(ARG_ACTION).getAsString())) return false;
        var resolved = FsPaths.resolveTargetPath(args, agent, ACTION_READ_FILE);
        if (resolved.error() != null) return false;
        var target = resolved.resolvedTarget().toAbsolutePath().normalize();
        var name = target.getFileName();
        if (name == null || !PersonaFileApprovals.isPersonaFile(name.toString())
                || !resolved.resolvedWorkspace().toAbsolutePath().normalize().equals(target.getParent())) {
            return true;
        }
        var owner = WorkspaceFiles.workspaceOwner(agent);
        var approved = PersonaFileApprovals.approved(owner, name.toString());
        return approved == null || !approved.content().equals(PersonaFileApprovals.textOnDisk(owner, name.toString()));
    }

    /** A skill's SKILL.md holds the agent's instructions for the rest of the conversation, not one turn's data. */
    @Override
    public boolean keepsResultInContext(String argsJson) {
        try {
            var parsed = JsonParser.parseString(argsJson);
            if (!parsed.isJsonObject()) return false;
            var args = parsed.getAsJsonObject();
            if (!args.has(ARG_ACTION) || !ACTION_READ_FILE.equals(args.get(ARG_ACTION).getAsString())) return false;
            var path = args.get("path");
            if (path == null || !path.isJsonPrimitive()) return false;
            var normalized = path.getAsString().replace('\\', '/');
            return normalized.equals(SKILL_MD) || normalized.endsWith("/" + SKILL_MD);
        } catch (JsonParseException | IllegalStateException | UnsupportedOperationException _) {
            return false;
        }
    }

    private static FsOutcome dispatchAction(String action, JsonObject args, Agent agent, Path target) {
        return switch (action) {
            case ACTION_READ_FILE -> FsReader.readFile(target);
            case ACTION_LIST_FILES -> FsReader.listFiles(target);
            case ACTION_WRITE_FILE -> FsLocks.withLock(target, () -> FsWriter.writeFile(target, stringArg(args, ARG_CONTENT)));
            case ACTION_APPEND_FILE -> FsLocks.withLock(target, () -> FsWriter.appendFile(target, stringArg(args, ARG_CONTENT)));
            case ACTION_EDIT_FILE -> FsLocks.withLock(target, () -> {
                if (!args.has(ARG_EDITS) || !args.get(ARG_EDITS).isJsonArray()) {
                    return FsOutcome.fail(ToolErrorTemplates.fsEditRejected("editFile requires an 'edits' array"));
                }
                return FsTextEditor.editFile(target, args.getAsJsonArray(ARG_EDITS));
            });
            case ACTION_EDIT_LINES -> FsLocks.withLock(target, () -> {
                if (!args.has(ARG_OPERATIONS) || !args.get(ARG_OPERATIONS).isJsonArray()) {
                    return FsOutcome.fail(ToolErrorTemplates.fsLineOpRejected("editLines requires an 'operations' array"));
                }
                return FsLineEditor.editLines(agent, target, args.getAsJsonArray(ARG_OPERATIONS));
            });
            default -> FsOutcome.fail(ToolErrorTemplates.fsUnknownAction(action, String.join(", ", ACTIONS)));
        };
    }

    private static String stringArg(JsonObject args, String name) {
        return args.has(name) ? args.get(name).getAsString() : "";
    }

}
