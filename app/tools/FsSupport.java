package tools;

import org.jspecify.annotations.Nullable;
import services.HeldFiles;
import utils.ErrorTemplate;
import utils.ToolErrorTemplates;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Cross-family shared support for {@link FileSystemTools}: the shared read/edit size cap,
 * the small result records the edit and patch paths pass around, {@link #loadEditableFile}
 * — the single reader the text-edit and line-edit families agree on so their size-limit and
 * not-found behavior stay identical — and {@link #splitLines} and {@link #detectLineEnding},
 * the one reading of a file's lines the line-edit and patch families share.
 */
final class FsSupport {

    private FsSupport() {}

    static final long MAX_FILE_READ_BYTES = 1_048_576; // 1MB

    private static final Pattern LINE_ENDING = Pattern.compile("\r\n|\n|\r");

    /** One line of a file and the characters that end it, none for the last. */
    record Line(String text, String ending) {}

    /** The lines of {@code text} in a new list: the last has no ending, so after a trailing newline it is an empty one. */
    static List<Line> splitLines(String text) {
        var lines = new ArrayList<Line>();
        var endings = LINE_ENDING.matcher(text);
        int start = 0;
        while (endings.find()) {
            lines.add(new Line(text.substring(start, endings.start()), endings.group()));
            start = endings.end();
        }
        lines.add(new Line(text.substring(start), ""));
        return lines;
    }

    /** Detect the file's predominant newline sequence. Defaults to LF for empty or single-line files. */
    static String detectLineEnding(String text) {
        int crlf = 0;
        int lf = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                if (i > 0 && text.charAt(i - 1) == '\r') crlf++;
                else lf++;
            }
        }
        return crlf > lf ? "\r\n" : "\n";
    }

    /**
     * What a filesystem action produced: the text the model reads, and — on failure — the
     * {@link ErrorTemplate} behind it (JCLAW-1132).
     *
     * <p>The template rather than the text is what the family passes around, so a caller
     * asking "did this fail?" reads a field instead of matching the prose.
     */
    record FsOutcome(String text, @Nullable ErrorTemplate error) {
        static FsOutcome ok(String text) { return new FsOutcome(text, null); }

        static FsOutcome fail(ErrorTemplate template) {
            return new FsOutcome(ToolErrorTemplates.render(template), template);
        }

        boolean failed() { return error != null; }

        /** Valid only once {@link #failed()} has answered true. */
        ErrorTemplate resolvedError() {
            if (error == null) throw new IllegalStateException("action succeeded: " + text);
            return error;
        }
    }

    record EditResult(@Nullable String result, @Nullable ErrorTemplate error, @Nullable String note) {
        static EditResult ok(String result) { return new EditResult(result, null, null); }
        static EditResult okWithNote(String result, String note) { return new EditResult(result, null, note); }
        static EditResult err(ErrorTemplate error) { return new EditResult(null, error, null); }

        /** Valid only once {@link #error()} has been checked null — {@code err()} carries no result. */
        String resolvedResult() {
            if (result == null) throw new IllegalStateException("edit failed: " + error);
            return result;
        }

        /** Valid only once {@link #error()} has been checked non-null. */
        ErrorTemplate resolvedError() {
            if (error == null) throw new IllegalStateException("edit succeeded");
            return error;
        }
    }

    record LoadedFile(@Nullable String content, @Nullable ErrorTemplate error) {
        static LoadedFile ok(String content) { return new LoadedFile(content, null); }
        static LoadedFile err(ErrorTemplate error) { return new LoadedFile(null, error); }

        /** Valid only once {@link #error()} has been checked null — {@code err()} carries no content. */
        String resolvedContent() {
            if (content == null) throw new IllegalStateException("load failed: " + error);
            return content;
        }

        /** Valid only once {@link #error()} has been checked non-null. */
        ErrorTemplate resolvedError() {
            if (error == null) throw new IllegalStateException("load succeeded");
            return error;
        }
    }

    /**
     * Validate that {@code target} exists and is within the edit-size limit, then read its
     * full content. Returns the content, or the template for the failure.
     */
    static LoadedFile loadEditableFile(Path target) {
        try {
            var file = HeldFiles.attributes(target);
            if (file == null) {
                return LoadedFile.err(ToolErrorTemplates.fsNotFound(String.valueOf(target.getFileName())));
            }
            if (file.size() > MAX_FILE_READ_BYTES) {
                return LoadedFile.err(ToolErrorTemplates.fsTooLarge(
                        "File exceeds edit size limit (%d bytes). File size: %d bytes."
                                .formatted(MAX_FILE_READ_BYTES, file.size())));
            }
            return LoadedFile.ok(HeldFiles.readString(target));
        } catch (IOException e) {
            return LoadedFile.err(ToolErrorTemplates.fsIoFailure(
                    "Reading the file failed: %s".formatted(e.getMessage())));
        }
    }
}
