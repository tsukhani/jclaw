package tools;

import agents.SkillLoader;
import agents.ToolResultPruner;
import org.jspecify.annotations.Nullable;
import services.HeldFiles;
import tools.FsSupport.FsOutcome;
import utils.ToolErrorTemplates;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.function.Function;

/**
 * Write/create family for {@link FileSystemTools}: {@code writeFile} (the single sink through
 * which all content-producing actions land on disk, so the SKILL.md version-bump pipeline
 * fires exactly once) and {@code appendFile}. {@link #writeFile} is shared by the edit and
 * patch families for that reason.
 */
final class FsWriter {

    private FsWriter() {}

    /** What an append made: whether the file is new, and its size in bytes now. */
    record Appended(boolean created, long size) {}

    static FsOutcome writeFile(Path path, String content) {
        return writeFile(path, content, path);
    }

    /** {@link #writeFile(Path, String)} where the file whose text this replaces is at {@code replaced} by now. */
    static FsOutcome writeFile(Path path, String content, Path replaced) {
        try {
            HeldFiles.makeFolderFor(path);

            // Deterministic version handling for skill definitions: any write to
            // workspace/{agent}/skills/{skill-name}/SKILL.md is routed through
            // SkillLoader.finalizeSkillMdWrite, which auto-bumps the patch version on
            // material changes and ignores whatever the LLM wrote in the version: field.
            String finalContent = content;
            String versionNote = "";
            if (isSkillDefinitionFile(path)) {
                var previous = textBefore(replaced);
                var previousInfo = previous == null ? null : SkillLoader.parseSkillText(previous, path);
                finalContent = SkillLoader.finalizeSkillMd(previous, content);
                var newInfo = SkillLoader.parseSkillContent(finalContent, path);
                if (newInfo != null) {
                    if (previousInfo == null) {
                        versionNote = " (new skill at version " + newInfo.version() + ")";
                    } else if (!previousInfo.version().equals(newInfo.version())) {
                        versionNote = " (version bumped " + previousInfo.version()
                                + " → " + newInfo.version() + ")";
                    } else {
                        versionNote = " (no material change; version " + newInfo.version() + " preserved)";
                    }
                }
                versionNote += sizeWarning(finalContent);
            }

            HeldFiles.write(path, finalContent);
            return FsOutcome.ok("File written successfully: " + path.getFileName() + versionNote);
        } catch (IOException e) {
            return FsOutcome.fail(ToolErrorTemplates.fsIoFailure(
                    "Writing the file failed: %s".formatted(e.getMessage())));
        }
    }

    /** The text a write replaces, or null where there is none that can be read. */
    private static @Nullable String textBefore(Path path) {
        try {
            return HeldFiles.readString(path);
        } catch (IOException _) {
            return null;
        }
    }

    /** Every agent edit to a skill lands here, skill-creator's or not, so this is where the size limit is told. */
    private static String sizeWarning(String skillMd) {
        if (skillMd.length() <= ToolResultPruner.SKILL_KEEP_CHARS) return "";
        return String.format(Locale.ROOT, " Warning: SKILL.md is now %,d characters, over the %,d-character limit, and a long "
                        + "conversation keeps only its first %,d. Split it: keep the workflow and the rules that always apply in "
                        + "SKILL.md, and move detailed material into references/ (see skill-creator's SKILL.md size limit).",
                skillMd.length(), ToolResultPruner.SKILL_KEEP_CHARS, ToolResultPruner.SKILL_KEEP_CHARS);
    }

    /**
     * Append content to the tail of an existing file, or create it if missing.
     * Primary use case is letting the LLM build up a large file across multiple
     * tool calls when a single {@code writeFile} would exceed its output token
     * budget. Skill definition files route through {@code writeFile} for their
     * version-bump pipeline, so appending to a SKILL.md is explicitly rejected —
     * an append is ambiguous against the version-management semantics and the
     * LLM should use writeFile (or editFile) for skill authoring.
     */
    static FsOutcome appendFile(Path path, String content) {
        return appendFile(path, content, appended -> appended.created()
                ? "File created (appendFile on missing file): " + path.getFileName() + " (" + content.length() + " chars)"
                : "Appended %d chars to %s (total %d bytes)".formatted(content.length(), path.getFileName(), appended.size()));
    }

    /** {@link #appendFile(Path, String)}, its success told in the caller's {@code words}. */
    static FsOutcome appendFile(Path path, String content, Function<Appended, String> words) {
        try {
            if (isSkillDefinitionFile(path)) {
                return FsOutcome.fail(ToolErrorTemplates.fsAppendUnsupported());
            }
            HeldFiles.makeFolderFor(path);
            boolean created = HeldFiles.attributes(path) == null;
            return FsOutcome.ok(words.apply(new Appended(created, HeldFiles.append(path, content))));
        } catch (IOException e) {
            return FsOutcome.fail(ToolErrorTemplates.fsIoFailure(
                    "Appending to the file failed: %s".formatted(e.getMessage())));
        }
    }

    /**
     * True when {@code path} points at a SKILL.md directly inside a skill folder —
     * i.e., the path ends in {@code .../skills/{skillName}/SKILL.md}. Used to scope
     * the deterministic version bump logic to actual skill definition writes.
     */
    private static boolean isSkillDefinitionFile(Path path) {
        if (!"SKILL.md".equals(path.getFileName().toString())) return false;
        var parent = path.getParent();
        if (parent == null) return false;
        var grandparent = parent.getParent();
        if (grandparent == null) return false;
        return "skills".equals(grandparent.getFileName().toString());
    }
}
