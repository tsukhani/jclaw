package tools;

import models.Agent;
import org.jspecify.annotations.Nullable;
import services.AgentService;
import services.CodingRunFolders;
import services.HeldFiles;
import tools.FsSupport.EditResult;
import tools.FsSupport.FsOutcome;
import tools.FsSupport.Line;
import tools.FsSupport.LoadedFile;
import tools.UnifiedPatchParser.FileOp;
import tools.UnifiedPatchParser.PatchChunk;
import tools.UnifiedPatchParser.PatchLine;
import tools.UnifiedPatchParser.PatchParseException;
import utils.ErrorTemplate;
import utils.ToolErrorTemplates;
import utils.WorkspacePathGuard;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The {@code applyPatch} family for {@link FileSystemTools}: parse a multi-file unified-diff
 * patch, resolve and guard every op's path (via {@link FsPaths}), acquire the ordered lock set
 * (via {@link FsLocks}), then validate and apply all ops transactionally with best-effort
 * rollback on IO failure.
 */
final class FsPatchApplier {

    private static final String BYTE_ORDER_MARK = "\uFEFF";
    private static final String BACKUP_PREFIX = ".jclaw-deleted-";

    private FsPatchApplier() {}

    /**
     * Apply a multi-file patch in the OpenClaw/unified-diff format:
     *
     * <pre>
     * *** Begin Patch
     * *** Add File: path/new.txt
     * +line 1
     * +line 2
     * *** End of File
     * *** Update File: path/existing.md
     * *** Move to: path/renamed.md
     * @@ optional anchor @@
     *  context
     * -old line
     * +new line
     * *** End of File
     * *** Delete File: path/gone.txt
     * *** End Patch
     * </pre>
     *
     * All file operations are validated atomically before any write hits disk, each against what the
     * ones before it leave, so several may name one file. On an IO error while they are applied, the
     * files are put back as they were, and what the patch made is removed.
     */
    static FsOutcome applyPatch(Agent agent, String patchBody) {
        if (patchBody == null || patchBody.isBlank()) {
            return rejected("applyPatch requires a non-empty 'patch' field");
        }

        List<FileOp> ops;
        try {
            ops = UnifiedPatchParser.parse(patchBody);
        } catch (PatchParseException e) {
            return rejected("malformed patch at line %d: %s".formatted(e.line, e.getMessage()));
        }

        if (ops.isEmpty()) {
            return rejected("patch contains no file operations");
        }

        var workspace = AgentService.workspacePath(agent.name);
        var resolution = resolvePatchOps(ops, agent, workspace);
        if (resolution.error != null) return FsOutcome.fail(resolution.error);

        var resolvedOps = resolution.resolvedOps();
        var lockTargets = new ArrayList<Path>();
        for (var r : resolvedOps) {
            lockTargets.add(r.target);
            if (r.moveTarget != null) lockTargets.add(r.moveTarget);
        }
        return FsLocks.runUnderFileLocks(lockTargets, () -> applyPatchLocked(resolvedOps));
    }

    /** The patch family's failures all share one code and one remedy. */
    private static FsOutcome rejected(String whatBroke) {
        return FsOutcome.fail(ToolErrorTemplates.fsPatchRejected(whatBroke));
    }

    private record PatchResolution(@Nullable List<ResolvedOp> resolved, @Nullable ErrorTemplate error) {
        static PatchResolution ok(List<ResolvedOp> resolved) { return new PatchResolution(resolved, null); }
        static PatchResolution err(ErrorTemplate error) { return new PatchResolution(null, error); }

        /** Valid only once {@link #error()} has been checked null — {@code err()} resolves no ops. */
        List<ResolvedOp> resolvedOps() {
            if (resolved == null) throw new IllegalStateException("patch unresolved: " + error);
            return resolved;
        }
    }

    /**
     * Resolve + validate paths and enforce the built-in skills' read-only guard for every op,
     * building the ResolvedOp list the application phase needs. Bails on the first error.
     */
    private static PatchResolution resolvePatchOps(List<FileOp> ops, Agent agent, Path workspace) {
        var resolved = new ArrayList<ResolvedOp>();
        for (var op : ops) {
            var resolvedTarget = FsPaths.resolvePath(agent, op.path(), true);
            if (resolvedTarget.error() != null) return PatchResolution.err(resolvedTarget.resolvedError());
            var target = resolvedTarget.resolvedTarget();
            var guardError = FsPaths.checkBuiltInSkillReadOnly(agent, workspace, target);
            if (guardError != null) return PatchResolution.err(guardError);
            if (WorkspacePathGuard.isInSkillCredentials(workspace, target)) {
                return PatchResolution.err(ToolErrorTemplates.fsCredentials(op.path()));
            }

            var newPath = op instanceof FileOp.Update u ? u.newPath() : null;
            Path moveTarget = null;
            if (newPath != null) {
                var resolvedMove = FsPaths.resolvePath(agent, newPath, true);
                if (resolvedMove.error() != null) return PatchResolution.err(resolvedMove.resolvedError());
                moveTarget = resolvedMove.resolvedTarget();
                var moveGuard = FsPaths.checkBuiltInSkillReadOnly(agent, workspace, moveTarget);
                if (moveGuard != null) return PatchResolution.err(moveGuard);
                if (WorkspacePathGuard.isInSkillCredentials(workspace, moveTarget)) {
                    return PatchResolution.err(ToolErrorTemplates.fsCredentials(newPath));
                }
            }
            // A move to the file's own name would end by deleting what it wrote: it is an update in place.
            resolved.add(new ResolvedOp(op, target, target.equals(moveTarget) ? null : moveTarget));
        }
        return PatchResolution.ok(resolved);
    }

    private static FsOutcome applyPatchLocked(List<ResolvedOp> resolved) {
        // === Phase 1: validate every op and compute the post-patch content for Add/Update ops. ===
        var plans = new ArrayList<OpPlan>();
        var files = new PlannedFiles();
        for (int i = 0; i < resolved.size(); i++) {
            var planned = planOp(resolved.get(i), i + 1, files);
            if (planned.error != null) return FsOutcome.fail(planned.error);
            plans.add(planned.plan);
        }

        // === Phase 2: apply. On IO failure mid-application, roll back successful writes. ===
        var committed = new ArrayList<CommittedOp>();
        try {
            for (var plan : plans) {
                var err = applyPlannedOp(plan, committed);
                if (err != null) return FsOutcome.fail(ToolErrorTemplates.fsPatchUndone(err, rollback(committed)));
            }
        } catch (RuntimeException rt) {
            rollback(committed);
            throw rt;
        }

        return FsOutcome.ok(summarize(plans) + removeBackups(committed));
    }

    private record PlannedOp(@Nullable OpPlan plan, @Nullable ErrorTemplate error) {
        static PlannedOp ok(OpPlan plan) { return new PlannedOp(plan, null); }
        static PlannedOp err(String whatBroke) {
            return new PlannedOp(null, ToolErrorTemplates.fsPatchRejected(whatBroke));
        }
        static PlannedOp err(ErrorTemplate error) { return new PlannedOp(null, error); }
    }

    /**
     * Validate a single resolved op against what the ones before it leave, and compute its post-patch content (for
     * Add/Update) and the content an Update replaces, which a rollback writes back.
     */
    private static PlannedOp planOp(ResolvedOp r, int opIndex, PlannedFiles files) {
        return switch (r.op) {
            case FileOp.Add(var path, var content) -> {
                if (files.exists(r.target)) {
                    yield PlannedOp.err("op #%d Add File '%s' failed — file already exists".formatted(opIndex, path));
                }
                files.write(r.target, content);
                yield PlannedOp.ok(new OpPlan(r, content, null));
            }
            case FileOp.Delete(var path) -> {
                if (!files.exists(r.target)) {
                    yield PlannedOp.err("op #%d Delete File '%s' failed — file does not exist".formatted(opIndex, path));
                }
                if (Files.isDirectory(r.target)) {
                    yield PlannedOp.err("op #%d Delete File '%s' failed — it is a folder".formatted(opIndex, path));
                }
                files.remove(r.target);
                yield PlannedOp.ok(new OpPlan(r, null, null));
            }
            case FileOp.Update upd -> planUpdate(r, upd, opIndex, files);
        };
    }

    private static PlannedOp planUpdate(ResolvedOp r, FileOp.Update upd, int opIndex, PlannedFiles files) {
        var failed = "op #%d Update File '%s' failed — ".formatted(opIndex, upd.path());
        if (!files.exists(r.target)) return PlannedOp.err(failed + "file does not exist");
        var before = files.load(r.target);
        if (before.error() != null) return PlannedOp.err(before.resolvedError().startingWith(failed));
        var applied = applyUpdateChunks(before.resolvedContent(), upd.chunks(), upd.path(), opIndex);
        if (applied.error() != null) return PlannedOp.err(applied.resolvedError());
        if (r.moveTarget != null) files.remove(r.target);
        files.write(r.moveTarget != null ? r.moveTarget : r.target, applied.resolvedResult());
        return PlannedOp.ok(new OpPlan(r, applied.resolvedResult(), before.resolvedContent()));
    }

    /**
     * Apply one validated plan, appending CommittedOp markers used for rollback.
     * Returns a non-null error message if this op failed; callers must rollback before returning.
     */
    private static @Nullable String applyPlannedOp(OpPlan plan, List<CommittedOp> committed) {
        var r = plan.resolved;
        try {
            switch (r.op) {
                case FileOp.Add _ -> {
                    // Two paths the patch tells apart are one file on a disk that ignores case.
                    if (HeldFiles.attributes(r.target) != null) throw new IOException(r.target.getFileName() + " already exists");
                    create(r.target, plan.content(), null, committed);
                }
                case FileOp.Delete _ -> setAside(r.target, committed);
                case FileOp.Update _ when r.moveTarget != null -> move(r.target, r.moveTarget, plan.content(), committed);
                case FileOp.Update _ -> {
                    committed.add(new CommittedOp.Updated(r.target, plan.snapshot()));
                    write(r.target, plan.content(), r.target);
                }
            }
            return null;
        } catch (IOException e) {
            return "applying %s failed: %s".formatted(nameOf(r), e.getMessage());
        }
    }

    private static String nameOf(ResolvedOp r) {
        return switch (r.op) {
            case FileOp.Add(var path, _) -> "Add File '%s'".formatted(path);
            case FileOp.Delete(var path) -> "Delete File '%s'".formatted(path);
            case FileOp.Update upd when r.moveTarget != null -> "Update+Move '%s'→'%s'".formatted(upd.path(), upd.newPath());
            case FileOp.Update upd -> "Update File '%s'".formatted(upd.path());
        };
    }

    private static void move(Path from, Path to, String content, List<CommittedOp> committed) throws IOException {
        var there = HeldFiles.attributes(to);
        if (there != null && !there.isRegularFile()) throw new IOException(to.getFileName() + " is there and is not a file");
        setAside(from, committed);
        // Looked up again: on a disk that ignores case, what was there can be the file just set aside.
        var replaced = HeldFiles.attributes(to) == null ? null : setAside(to, committed);
        create(to, content, replaced, committed);
    }

    /**
     * Writes a file where there is none. Its marker goes first, since a write can fail with part of it done.
     *
     * @param like the file whose permissions it gets, before any text is in it, or null for those of any new file
     */
    private static void create(Path file, String content, @Nullable Path like, List<CommittedOp> committed) throws IOException {
        committed.add(new CommittedOp.Added(file, HeldFiles.makeFolderFor(file)));
        if (like != null) HeldFiles.makeEmptyLike(like, file);
        write(file, content, textReplacedAt(file, committed));
    }

    /** Where the text that a new file at {@code file} replaces is by now: in the backup of the last one there, if the patch took one away. */
    private static Path textReplacedAt(Path file, List<CommittedOp> committed) {
        return committed.reversed().stream()
                .flatMap(c -> c instanceof CommittedOp.Deleted(var path, var backup) && path.equals(file) ? Stream.of(backup) : Stream.empty())
                .findFirst().orElse(file);
    }

    private static void write(Path file, String content, Path replaced) throws IOException {
        var result = FsWriter.writeFile(file, content, replaced);
        if (result.failed()) throw new IOException(result.resolvedError().whatBroke());
    }

    /**
     * Takes a file away by renaming it beside itself, which reads none of it, until the whole patch is applied.
     *
     * @return where it is until then
     */
    private static Path setAside(Path file, List<CommittedOp> committed) throws IOException {
        var backup = file.resolveSibling(BACKUP_PREFIX + UUID.randomUUID());
        HeldFiles.rename(file, backup);
        committed.add(new CommittedOp.Deleted(file, backup));
        return backup;
    }

    private static String summarize(List<OpPlan> plans) {
        int added = 0;
        int updated = 0;
        int deleted = 0;
        var names = new ArrayList<String>();
        for (var plan : plans) {
            var r = plan.resolved;
            if (r.moveTarget != null) {
                added++;
                deleted++;
                names.add(r.moveTarget.getFileName().toString());
            } else {
                switch (r.op) {
                    case FileOp.Add _ -> added++;
                    case FileOp.Update _ -> updated++;
                    case FileOp.Delete _ -> deleted++;
                }
            }
            names.add(r.target.getFileName().toString());
        }
        return "Applied patch: %d added, %d updated, %d deleted (files: %s)"
                .formatted(added, updated, deleted, String.join(", ", names));
    }

    /** Ends each delete, and returns what to add to the summary: a file that could not be removed is named, not left in silence. */
    private static String removeBackups(List<CommittedOp> committed) {
        var left = new StringBuilder();
        for (var c : committed) {
            if (c instanceof CommittedOp.Deleted deleted) {
                try {
                    HeldFiles.deleteIfExists(deleted.backup());
                } catch (IOException e) {
                    left.append(notUndone(deleted, e));
                }
            }
        }
        return left.toString();
    }

    /** Replay in reverse, putting each file back as it was, and return what to tell of those that could not be. */
    private static String rollback(List<CommittedOp> committed) {
        var left = new StringBuilder();
        for (var c : committed.reversed()) {
            try {
                undo(c);
            } catch (IOException e) {
                left.append(notUndone(c, e));
            }
        }
        return left.toString();
    }

    private static void undo(CommittedOp committed) throws IOException {
        switch (committed) {
            case CommittedOp.Added(var path, var madeFolder) -> {
                HeldFiles.deleteIfExists(path);
                // A file the patch deleted can have been where the folder is now.
                if (madeFolder != null) madeFolder.removeMade();
            }
            case CommittedOp.Updated(var path, var preSnapshot) -> {
                // Where the write itself was refused, the file is as it was and the one back would be refused too.
                if (!preSnapshot.equals(FsWriter.textBefore(path))) HeldFiles.write(path, preSnapshot);
            }
            case CommittedOp.Deleted(var path, var backup) -> HeldFiles.rename(backup, path);
        }
    }

    private static String notUndone(CommittedOp committed, IOException why) {
        return switch (committed) {
            case CommittedOp.Added(var path, _) -> " '%s' could not be removed".formatted(path.getFileName());
            case CommittedOp.Updated(var path, _) -> " '%s' could not be put back and may be cut short".formatted(path.getFileName());
            case CommittedOp.Deleted(var path, var backup) -> " '%s' is now '%s'".formatted(path.getFileName(), backup.getFileName());
        } + ": " + why.getMessage() + ".";
    }

    /**
     * Apply a list of patch chunks to the current file content, each to what the ones before it left. A chunk's
     * non-`+` lines (context + remove) must appear in the file, and only once unless it has an @@ anchor, which
     * restricts the search to the region after the anchor.
     */
    private static EditResult applyUpdateChunks(String original, List<PatchChunk> chunks, String path, int opIndex) {
        var working = original;
        for (int c = 0; c < chunks.size(); c++) {
            var applied = applySingleChunk(working, chunks.get(c),
                    "op #%d Update File '%s' chunk #%d".formatted(opIndex, path, c + 1));
            if (applied.error() != null) return applied;
            working = applied.resolvedResult();
        }
        return EditResult.ok(working);
    }

    private static EditResult applySingleChunk(String working, PatchChunk chunk, String chunkName) {
        var oldBlock = new StringBuilder();
        var newBlock = new StringBuilder();
        for (var line : chunk.lines()) {
            appendChunkLine(line, oldBlock, newBlock);
        }
        var oldText = oldBlock.toString();
        var newText = newBlock.toString();
        if (oldText.isEmpty()) {
            return chunkRejected(chunkName, "has no removal or context lines — "
                    + "a chunk must include at least one '-' or ' ' line to anchor the edit.");
        }

        var anchor = chunk.anchor();
        int searchStart = 0;
        if (anchor != null && !anchor.isEmpty()) {
            var anchorIdx = working.indexOf(anchor);
            if (anchorIdx < 0) {
                return chunkRejected(chunkName, "anchor '%s' not found in file".formatted(anchor));
            }
            searchStart = anchorIdx;
        }

        // The text as the patch writes it goes first: it also matches a first line given without its indentation,
        // which whole lines do not, and in a file of mixed endings it may be found where they would be ambiguous.
        var hit = working.indexOf(oldText, searchStart);
        if (hit < 0) return applyToWholeLines(working, chunk, searchStart, chunkName);
        // For non-anchored chunks, require uniqueness to avoid accidental mis-apply.
        if (anchor == null && working.indexOf(oldText, hit + oldText.length()) >= 0) return notUnique(chunkName);
        return EditResult.ok(working.substring(0, hit) + newText + working.substring(hit + oldText.length()));
    }

    /**
     * Apply a chunk where its context and removed lines equal whole lines of the file, whatever ends those: CRLF, or
     * nothing for a last line. Lines the chunk keeps or does not reach keep their endings, and a file with no
     * trailing newline still has none.
     */
    private static EditResult applyToWholeLines(String working, PatchChunk chunk, int searchStart, String chunkName) {
        var oldTexts = chunk.lines().stream().filter(line -> !(line instanceof PatchLine.AddLine)).map(PatchLine::text).toList();
        // A byte order mark is invisible, so a chunk rarely writes it: then it stays, and is no part of the first line.
        var mark = working.startsWith(BYTE_ORDER_MARK) && !oldTexts.getFirst().startsWith(BYTE_ORDER_MARK) ? BYTE_ORDER_MARK : "";
        var lines = FsSupport.splitLines(working.substring(mark.length()));
        var last = lines.removeLast();
        boolean trailingNewline = last.text().isEmpty() && !lines.isEmpty();
        // Until the result is joined, a last line with no ending has the file's.
        if (!trailingNewline) lines.add(new Line(last.text(), FsSupport.detectLineEnding(working)));

        var texts = lines.stream().map(Line::text).toList();
        int from = firstLineAtOrAfter(searchStart - mark.length(), lines);
        int hit = Collections.indexOfSubList(texts.subList(from, texts.size()), oldTexts);
        if (hit < 0) {
            return chunkRejected(chunkName, "context did not match the current file content. "
                    + "Regenerate the chunk against the latest file state.");
        }
        int start = from + hit;
        int end = start + oldTexts.size();
        if (chunk.anchor() == null && Collections.indexOfSubList(texts.subList(end, texts.size()), oldTexts) >= 0) {
            return notUnique(chunkName);
        }

        var result = new ArrayList<>(lines.subList(0, start));
        result.addAll(chunkResult(chunk, lines.subList(start, end)));
        result.addAll(lines.subList(end, lines.size()));
        if (!trailingNewline && !result.isEmpty()) result.add(new Line(result.removeLast().text(), ""));
        return EditResult.ok(result.stream().map(line -> line.text() + line.ending()).collect(Collectors.joining("", mark, "")));
    }

    /** The index of the first line that starts at {@code offset} in the file or after it. */
    private static int firstLineAtOrAfter(int offset, List<Line> lines) {
        int start = 0;
        int index = 0;
        while (start < offset && index < lines.size()) {
            var line = lines.get(index);
            start += line.text().length() + line.ending().length();
            index++;
        }
        return index;
    }

    /** What the chunk makes of the lines it matched. An added line ends as the line before it did, or the first matched one. */
    private static List<Line> chunkResult(PatchChunk chunk, List<Line> matched) {
        var result = new ArrayList<Line>();
        var remaining = matched.iterator();
        var ending = matched.getFirst().ending();
        for (var line : chunk.lines()) {
            switch (line) {
                case PatchLine.AddLine(var text) -> result.add(new Line(text, ending));
                case PatchLine.RemoveLine _ -> ending = remaining.next().ending();
                case PatchLine.ContextLine _ -> {
                    var kept = remaining.next();
                    result.add(kept);
                    ending = kept.ending();
                }
            }
        }
        return result;
    }

    private static EditResult notUnique(String chunkName) {
        return chunkRejected(chunkName, "context is not unique. Add an @@ anchor @@ line or include more context.");
    }

    private static EditResult chunkRejected(String chunkName, String whatBroke) {
        return EditResult.err(ToolErrorTemplates.fsPatchRejected(chunkName + " " + whatBroke));
    }

    private static void appendChunkLine(PatchLine line, StringBuilder oldBlock, StringBuilder newBlock) {
        switch (line) {
            case PatchLine.ContextLine(var text) -> {
                oldBlock.append(text).append('\n');
                newBlock.append(text).append('\n');
            }
            case PatchLine.RemoveLine(var text) -> oldBlock.append(text).append('\n');
            case PatchLine.AddLine(var text) -> newBlock.append(text).append('\n');
        }
    }

    // === Patch apply support types ===
    // FileOp/PatchChunk/PatchLine (the pure parse output) and PatchParseException live in
    // UnifiedPatchParser. The types below are specific to the transactional apply phase and
    // stay here since they carry filesystem Paths.

    private record ResolvedOp(FileOp op, Path target, @Nullable Path moveTarget) {}

    private record OpPlan(ResolvedOp resolved, @Nullable String newContent, @Nullable String preSnapshot) {
        /** Set for Add and Update by {@link #planOp}; Delete never reads it. */
        String content() { return require(newContent, "newContent"); }

        /** Set by {@link #planUpdate}; Add and Delete never read it. */
        String snapshot() { return require(preSnapshot, "preSnapshot"); }

        private static String require(@Nullable String v, String field) {
            if (v == null) throw new IllegalStateException("OpPlan." + field + " unset for this op kind");
            return v;
        }
    }

    /** The files as the ops planned so far leave them, so that a later op on one of them builds on the earlier ones. */
    private static final class PlannedFiles {

        /** Empty for a file an op takes away. One no op has written yet is as it is on disk. */
        private final Map<Path, Optional<String>> textAfter = new HashMap<>();

        boolean exists(Path file) {
            var planned = textAfter.get(file);
            return planned == null ? Files.exists(file) : planned.isPresent();
        }

        LoadedFile load(Path file) {
            var planned = textAfter.get(file);
            return planned == null ? FsSupport.loadEditableFile(file) : LoadedFile.ok(planned.orElseThrow());
        }

        void write(Path file, String text) {
            textAfter.put(file, Optional.of(text));
        }

        void remove(Path file) {
            textAfter.put(file, Optional.empty());
        }
    }

    /** What a rollback needs to undo one change. */
    private sealed interface CommittedOp {
        /** @param madeFolder the folder made for the file, or null where it was there */
        record Added(Path path, CodingRunFolders.@Nullable Folder madeFolder) implements CommittedOp {}
        record Updated(Path path, String preSnapshot) implements CommittedOp {}

        /** @param backup the name beside {@code path} that the file has until the patch is done */
        record Deleted(Path path, Path backup) implements CommittedOp {}
    }
}
