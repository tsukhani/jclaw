package channels;

import org.jspecify.annotations.Nullable;
import services.AgentService;
import services.EventLogger;
import services.WorkspaceFiles;
import utils.Filenames;
import utils.WorkspacePathGuard;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Gatherers;
import java.util.stream.Stream;

/**
 * Segments an outbound agent response into ordered text + file chunks so the
 * Telegram channel can dispatch each piece with the right Bot API method
 * (sendMessage for text, a per-kind media send for files).
 *
 * <p>Detection runs before the markdown-to-HTML formatter: we scan the raw
 * markdown for the JClaw Workspace File Delivery convention —
 * {@code [filename](<path>)} or the bare-path variant — and, for each match that
 * resolves to a real file inside the agent's workspace, emit a
 * {@link FileSegment} in its place. Non-workspace links (HTTP URLs, broken
 * paths, traversal attempts) stay inside the surrounding {@link TextSegment}
 * so the agent's intent at least survives as visible text.
 *
 * <p>Pure functional entry point so the unit tests don't need a running Play
 * server — {@link #plan} takes primitives and returns primitives.
 */
public final class TelegramOutboundPlanner {

    private static final String LOG_CATEGORY = "channel";
    private static final String LOG_SOURCE = "telegram";

    /** Set of file extensions that Telegram renders as an inline photo. */
    private static final List<String> IMAGE_EXTS = List.of(
            ".png", ".jpg", ".jpeg", ".webp", ".gif");

    /** Extensions routed to {@code sendVoice} (Telegram voice note — OGG/Opus). */
    private static final List<String> VOICE_EXTS = List.of(".ogg", ".oga", ".opus");

    /** Extensions routed to {@code sendAudio} (music / spoken-word tracks). */
    private static final List<String> AUDIO_EXTS = List.of(
            ".mp3", ".m4a", ".aac", ".flac", ".wav");

    /** Extensions routed to {@code sendVideo}. */
    private static final List<String> VIDEO_EXTS = List.of(
            ".mp4", ".mov", ".mkv", ".webm", ".avi", ".m4v");

    /**
     * Telegram caption hard limit (1024 UTF-16 code units). Prose longer than
     * this stays a standalone text message rather than being truncated into a
     * caption — losing content silently would be worse than an extra bubble.
     */
    static final int CAPTION_MAX = 1024;

    /**
     * How a {@link FileSegment} should be dispatched. The channel's dispatch
     * switches on this to pick the right {@code trySend*} call; unknown file
     * types fall back to {@link #DOCUMENT}.
     */
    public enum MediaKind {
        PHOTO, VOICE, AUDIO, VIDEO, DOCUMENT
    }

    /**
     * Markdown link pattern. Accepts both the canonical angle-bracket form
     * {@code [text](<path>)} from the file delivery convention and the plain
     * {@code [text](path)} form — agents produce both. The optional leading
     * {@code !?} lets the match envelope include a markdown-image prefix so
     * the {@code !} doesn't leak into a standalone text segment when the
     * planner cuts around the match (a visible bug pre-JCLAW-104 once
     * {@code buildImagePrefix} started prepending {@code ![Screenshot](url)}
     * on every turn). Group 1 is the display text, group 2 is the path
     * (angle brackets stripped if present).
     */
    private static final Pattern LINK_PATTERN = Pattern.compile(
            "!?\\[([^\\]]+)\\]\\(<([^>]+)>\\)"
                    + "|!?\\[([^\\]]+)\\]\\(([^)\\s]+)\\)");

    private static final String BOLD = "**";

    /** A code span, or a fenced block, which reads the same: text between two equal runs of backticks. */
    private static final Pattern CODE = Pattern.compile("(?s)(`++)(.+?)\\1");

    /**
     * Matches JClaw's workspace-file serve URL as produced by the Playwright tool
     * (and any other tool that hands an API URL back to the agent). The web UI
     * consumes these URLs directly; on Telegram we need to pull the
     * workspace-relative path out (capture group 1) and resolve it locally so we
     * can upload the file natively instead of letting it render as an unclickable
     * absolute-path link that Telegram can't follow.
     */
    private static final Pattern API_FILES_URL = Pattern.compile(
            "^/api/agents/\\d+/files/(.+)$");

    /**
     * Text that tells a reader nothing beside a file: a list's mark, punctuation, or one word that only joins two
     * links. A backtick is not in it, since it can be half of a code fence.
     */
    private static final Pattern SAYS_NOTHING = Pattern.compile(
            "(?i)[\\p{P}\\s|+→]*+(?:\\d{1,3}[.)]|and|or|vs|versus|plus|then)?[\\p{P}\\s|+→]*+");

    private TelegramOutboundPlanner() {}

    /**
     * Telegram caps a single {@code sendMediaGroup} album at 10 items
     * (JCLAW-365). Runs longer than this chunk into successive groups of
     * {@link #MEDIA_GROUP_MAX}.
     */
    private static final int MEDIA_GROUP_MAX = 10;

    /** Ordered piece of an outbound response — text to format and send, or a file to upload. */
    public sealed interface Segment permits TextSegment, FileSegment, MediaGroupSegment {}

    public record TextSegment(String markdown) implements Segment {}

    /**
     * JCLAW-365: a run of 2–10 photo/video {@link FileSegment}s the channel
     * dispatches as a single {@code sendMediaGroup} album instead of N
     * individual sends. The caption (if any) rides the first item only;
     * {@link #caption()} folds the lead-in prose of the first grouped file.
     * Built only for genuinely groupable runs — a lone media item keeps its
     * standalone {@link FileSegment} so the single-send path is unchanged.
     *
     * @param items   2–10 foreground PHOTO/VIDEO segments, in order
     * @param caption prose to attach to the album (first item); null when none
     */
    public record MediaGroupSegment(List<FileSegment> items, @Nullable String caption) implements Segment {}

    /**
     * File segment dispatched via the matching {@code trySend*} method per
     * {@link #kind}.
     *
     * @param displayName  the link's text; {@link #sentName} is the file's
     *                     name as the channel sends it
     * @param file         on-disk file to upload
     * @param isImage      true when the file should ride as a photo (rendered
     *                     inline) vs a document (file chip). Retained alongside
     *                     {@link #kind} ({@code isImage == (kind == PHOTO)}) so
     *                     the JCLAW-123 photo+document duplicate logic and its
     *                     tests read clearly.
     * @param isBackground marks the JCLAW-123 quality-duplicate document emit
     *                     (second segment in the photo+document pair for an
     *                     image). The channel fires background segments on a
     *                     virtual thread and does not block subsequent
     *                     dispatch on them — critical because these uploads
     *                     of the already-rendered photo can take multiple
     *                     minutes server-side, and we don't want text
     *                     messages to wait behind them.
     * @param kind         JCLAW-364: how the channel should dispatch the file
     *                     (photo / voice / audio / video / document).
     * @param caption      JCLAW-364: prose folded in from the immediately
     *                     preceding text run, attached to the media instead of
     *                     sent as a separate message; {@code null} when none.
     */
    public record FileSegment(String displayName, File file, boolean isImage, boolean isBackground,
                              MediaKind kind, @Nullable String caption) implements Segment {

        /** Convenience constructor for the no-caption case. */
        public FileSegment(String displayName, File file, boolean isImage, boolean isBackground, MediaKind kind) {
            this(displayName, file, isImage, isBackground, kind, null);
        }

        /** Return a copy of this segment with {@code newCaption} attached. */
        public FileSegment withCaption(@Nullable String newCaption) {
            return new FileSegment(displayName, file, isImage, isBackground, kind, newCaption);
        }

        /**
         * The link's text when it names the file, with the same extension, and otherwise the file's own name: a file
         * saved as "the report" opens in nothing.
         */
        public String sentName() {
            return namesFile(displayName, file) ? displayName : file.getName();
        }
    }

    /**
     * Split {@code markdown} into an ordered list of text and file segments.
     * When {@code agentName} is {@code null} (e.g. the webhook error-fallback
     * path with no agent context), no file detection is attempted and the whole
     * input is returned as a single {@link TextSegment}.
     */
    public static List<Segment> plan(String markdown, String agentName) {
        if (markdown == null || markdown.isEmpty()) return List.of();
        if (agentName == null) return List.of(new TextSegment(markdown));

        var segments = new ArrayList<Segment>();
        var matcher = LINK_PATTERN.matcher(markdown);
        int cursor = 0;
        // JCLAW-104 + JCLAW-123: tools like the Playwright screenshot produce
        // both a markdown image ({@code ![alt](url)}) and a plain text link
        // ({@code [text](url)}) pointing at the same file URL. Our regex
        // matches both. Dedupe by canonical resolved path.
        var seenFiles = new HashSet<String>();

        while (matcher.find()) {
            var processed = processMatch(matcher, markdown, agentName, segments, cursor, seenFiles);
            if (processed != null) cursor = processed;
        }

        if (cursor < markdown.length()) {
            appendOrMergeText(segments,
                    withBoldClosed(markdown.substring(cursor), boldRunsThrough(markdown, cursor), false));
        }

        // No file references found — hand back a single-segment list so the
        // caller has a single uniform code path.
        if (segments.isEmpty()) return List.of(new TextSegment(markdown));
        // A reply with no file is sent as it is, even one that is only "?".
        if (segments.stream().noneMatch(FileSegment.class::isInstance)) return segments;
        return coalesceMediaGroups(foldCaptions(segments));
    }

    /**
     * JCLAW-365: collapse a run of 2+ consecutive foreground photo/video
     * {@link FileSegment}s into a {@link MediaGroupSegment} so the channel sends
     * one Telegram album ({@code sendMediaGroup}) instead of N individual
     * uploads. Telegram only groups photos + videos — documents, voice, and
     * audio are never group-eligible and stay individual.
     *
     * <p>Interplay with the JCLAW-123 photo+document pair: an image emits a
     * foreground PHOTO immediately followed by a <em>background</em> DOCUMENT
     * (the original-quality re-upload). A run of N images therefore reads
     * {@code PHOTO, bgDOC, PHOTO, bgDOC, ...}. The grouped run absorbs the
     * foreground photos into one album; the interleaved background documents are
     * preserved and re-emitted <em>after</em> the album so the
     * background-original-document behavior is unchanged.
     *
     * <p>A lone media item (run of 1) keeps its standalone {@link FileSegment} —
     * the single-send path is untouched. Runs longer than {@link #MEDIA_GROUP_MAX}
     * chunk into successive albums of 10.
     *
     * <p>Prose between two media files ends a run: a text segment too long for a
     * caption, or the caption {@link #foldCaptions} made of it, which Telegram
     * would not show on a later item ({@link #joinsRun}).
     */
    private static List<Segment> coalesceMediaGroups(List<Segment> segments) {
        var out = new ArrayList<Segment>(segments.size());
        int i = 0;
        while (i < segments.size()) {
            var run = new ArrayList<FileSegment>();        // foreground photos/videos
            var trailingBg = new ArrayList<FileSegment>(); // interleaved background docs
            int j = i;
            while (j < segments.size()) {
                var seg = segments.get(j);
                if (seg instanceof FileSegment fs
                        && (joinsRun(fs, run) || (fs.isBackground() && !run.isEmpty()))) {
                    if (fs.isBackground()) trailingBg.add(fs); else run.add(fs);
                    j++;
                } else {
                    break;
                }
            }
            if (run.size() >= 2) {
                emitGroups(out, run);
                out.addAll(trailingBg);
                i = j;
            } else {
                // Not a groupable run — emit this single segment as-is and advance one.
                out.add(segments.get(i));
                i++;
            }
        }
        return out;
    }

    private static boolean namesFile(String linkText, File file) {
        var extension = Filenames.extensionOf(file.getName());
        return !extension.isEmpty() && extension.equalsIgnoreCase(Filenames.extensionOf(linkText))
                && linkText.indexOf('/') < 0 && linkText.indexOf('\\') < 0;
    }

    /** Whether {@code linkText} tells the reader more than {@link FileSegment#sentName} does. */
    private static boolean saysMoreThanName(String linkText, File file) {
        var name = file.getName();
        var stem = name.substring(0, name.length() - Filenames.extensionOf(name).length());
        return !namesFile(linkText, file) && !linkText.contains(name) && !linkText.equalsIgnoreCase(stem);
    }

    private static boolean joinsRun(FileSegment fs, List<FileSegment> run) {
        if (!isGroupEligible(fs)) return false;
        if (!run.isEmpty() && fs.caption() != null && !endsInLinkText(fs)) return false;
        var caption = albumCaption(Stream.concat(run.stream(), Stream.of(fs)).toList());
        return caption == null || caption.length() <= CAPTION_MAX;
    }

    /**
     * Telegram shows an album's first caption alone, so a later item's joins it. Only one that ends in that item's link
     * text ({@link #processMatch}) comes here: one that is prose alone starts an album of its own.
     */
    private static @Nullable String albumCaption(List<FileSegment> items) {
        var kept = items.stream().map(FileSegment::caption).filter(Objects::nonNull).collect(Collectors.joining(" "));
        return kept.isEmpty() ? null : kept;
    }

    private static boolean endsInLinkText(FileSegment fs) {
        return fs.caption() != null
                && (fs.caption().endsWith(fs.displayName()) || fs.caption().endsWith(fs.displayName() + BOLD));
    }

    /** A foreground photo or video FileSegment — the only kinds Telegram bundles into an album. */
    private static boolean isGroupEligible(FileSegment fs) {
        return !fs.isBackground()
                && (fs.kind() == MediaKind.PHOTO || fs.kind() == MediaKind.VIDEO);
    }

    /**
     * Emit {@code run} as one or more {@link MediaGroupSegment}s, chunked at
     * {@link #MEDIA_GROUP_MAX}, each captioned by {@link #albumCaption}.
     */
    private static void emitGroups(List<Segment> out, List<FileSegment> run) {
        for (var chunk : run.stream().gather(Gatherers.windowFixed(MEDIA_GROUP_MAX)).toList()) {
            // A lone tail (e.g. the 11th of 11 photos) isn't a valid media group —
            // Telegram requires 2-10. Emit it as a single send rather than a 1-item
            // MediaGroupSegment that sendMediaGroup would reject and fall back from.
            if (chunk.size() == 1) {
                out.add(chunk.getFirst());
            } else {
                out.add(new MediaGroupSegment(chunk, albumCaption(chunk)));
            }
        }
    }

    /**
     * JCLAW-364: fold the prose immediately preceding a media file into that
     * file's caption, dropping the standalone {@link TextSegment} so the user
     * sees the prose attached to the media rather than as a separate bubble.
     *
     * <p>Scoped to be safe against the JCLAW-123 photo+document pair:
     * <ul>
     *   <li>only a <em>foreground</em> segment ({@code !isBackground}) absorbs a
     *       caption — the quality-duplicate background document keeps none, so a
     *       photo's lead-in prose rides the visible photo, not the silent file
     *       re-upload;</li>
     *   <li>the preceding text must be the segment directly before the file and
     *       must not already belong to another file (i.e. it is a real
     *       {@link TextSegment});</li>
     *   <li>prose longer than {@link #CAPTION_MAX} stays a standalone message —
     *       captioning it would silently truncate.</li>
     * </ul>
     *
     * <p>Text whose every line {@link #SAYS_NOTHING} is dropped, before a file
     * or after it, and so are such lines at either end of a caption: the "-" of
     * a list whose item is the link, or the full stop of the sentence before.
     */
    private static List<Segment> foldCaptions(List<Segment> segments) {
        var out = new ArrayList<Segment>(segments.size());
        for (var segment : segments) {
            if (segment instanceof TextSegment(String text) && withoutEmptyEnds(text).isEmpty()) continue;
            if (segment instanceof FileSegment fs && !fs.isBackground() && fs.caption() == null
                    && !out.isEmpty() && out.getLast() instanceof TextSegment(String prose)) {
                var trimmed = withoutEmptyEnds(prose);
                if (trimmed.length() <= CAPTION_MAX) {
                    out.removeLast();
                    out.add(fs.withCaption(trimmed));
                    continue;
                }
            }
            out.add(segment);
        }
        return out;
    }

    /** {@code prose} less the lines at its start and end that {@link #SAYS_NOTHING}. */
    private static String withoutEmptyEnds(String prose) {
        var lines = prose.lines().toList();
        int from = 0;
        int to = lines.size();
        while (from < to && SAYS_NOTHING.matcher(lines.get(from)).matches()) from++;
        while (to > from && SAYS_NOTHING.matcher(lines.get(to - 1)).matches()) to--;
        return String.join("\n", lines.subList(from, to)).strip();
    }

    /**
     * Resolve a single regex match into a file reference (or skip if not a
     * workspace file). Returns the new cursor position when the match was
     * consumed, or {@code null} when the match should be left in the
     * surrounding text. Mutates {@code segments} and {@code seenFiles}.
     */
    private static @Nullable Integer processMatch(Matcher matcher, String markdown, String agentName,
                                         List<Segment> segments, int cursor,
                                         Set<String> seenFiles) {
        String path = linkTarget(matcher);
        String display = matcher.group(matcher.group(1) != null ? 1 : 3);

        String relative = extractWorkspaceRelative(path);
        if (relative == null) return null;

        File resolved = resolveWorkspaceFile(agentName, relative);
        if (resolved == null) return null;

        // JCLAW-123: advance cursor past every file-ref match (whether
        // we're emitting a new segment or deduping a repeat). Pre-JCLAW-123
        // dedup left the duplicate markdown in the text segment, which the
        // HTML formatter converted to an anchor pointing at the localhost
        // /api/agents/... URL — a visible-but-broken link in Telegram.
        // Cutting the match out uniformly means the surrounding text stays
        // clean regardless of how many times the LLM mentions the file.
        boolean firstMention = seenFiles.add(canonicalPath(resolved));
        String before = markdown.substring(cursor, matcher.start());
        // An image's alt text stands in for the picture, so it is not prose.
        if (firstMention && !matcher.group().startsWith("!") && saysMoreThanName(display, resolved)) {
            before += display;
        }
        if (!before.isEmpty()) {
            appendOrMergeText(segments, withBoldClosed(before,
                    boldRunsThrough(markdown, cursor), boldRunsThrough(markdown, matcher.start())));
        }
        int newCursor = matcher.end();

        if (!firstMention) return newCursor;

        MediaKind kind = classify(resolved.getName());
        boolean isImage = kind == MediaKind.PHOTO;
        segments.add(new FileSegment(display, resolved, isImage, false, kind));
        // JCLAW-123: Telegram compresses photos aggressively (JPEG re-encode,
        // downscaled). For image files we also emit a sendDocument pass so
        // the user gets the original-quality downloadable file alongside
        // the inline preview. Non-image files already deliver as documents
        // on the first pass — no duplicate needed. Marked isBackground=true
        // (JCLAW-126) so the channel fires it async — Telegram document
        // uploads of a just-sent photo can stall for 2+ minutes, and we
        // don't want text messages to wait behind that.
        if (isImage) {
            segments.add(new FileSegment(display, resolved, false, true, MediaKind.DOCUMENT));
        }
        return newCursor;
    }

    /** Whether a bold span opened earlier on the line closes only after {@code index}, where a file is cut out. */
    private static boolean boldRunsThrough(String markdown, int index) {
        int start = markdown.lastIndexOf('\n', index - 1) + 1;
        int end = markdown.indexOf('\n', index);
        boolean closesLater = markdown.substring(index, end < 0 ? markdown.length() : end).contains(BOLD);
        return closesLater && markdown.substring(start, index).split(Pattern.quote(BOLD), -1).length % 2 == 0;
    }

    /** {@code text}, cut from the Markdown around it, with no half of a bold span the cut went through. */
    private static String withBoldClosed(String text, boolean boldAtStart, boolean boldAtEnd) {
        var words = text.strip();
        if (words.isEmpty()) return text;
        int from = text.indexOf(words);
        var tail = text.substring(from + words.length());
        if (boldAtStart) words = words.startsWith(BOLD) ? words.substring(BOLD.length()) : BOLD + words;
        if (boldAtEnd) words = words.endsWith(BOLD) ? words.substring(0, words.length() - BOLD.length()) : words + BOLD;
        return text.substring(0, from) + words + tail;
    }

    /**
     * Reduce a raw link target to its workspace-relative path, or {@code null}
     * if the target can't be delivered (external URL, anchor, foreign absolute
     * path). Returns the same string for already-relative paths.
     */
    private static @Nullable String extractWorkspaceRelative(String path) {
        // External URLs and in-page anchors aren't workspace files — leave
        // them inside the surrounding text so the formatter renders them
        // as normal links.
        if (path.contains("://")) return null;
        if (path.startsWith("#")) return null;

        // Absolute paths are only resolvable when they match the JClaw
        // workspace-file serve URL that the Playwright tool (and similar)
        // hand to the agent. Extract the relative portion; skip any other
        // absolute path — those are neither workspace files nor something
        // we can deliver on Telegram.
        if (path.startsWith("/")) {
            var apiMatch = API_FILES_URL.matcher(path);
            if (!apiMatch.matches()) return null;
            return apiMatch.group(1);
        }
        return path;
    }

    private static String canonicalPath(File resolved) {
        try {
            return resolved.getCanonicalPath();
        } catch (IOException _) {
            return resolved.getAbsolutePath();
        }
    }

    /**
     * Whether {@link #plan} would upload a file that {@code markdown} links outside code, where a link is only shown.
     * Logs nothing, so a caller can ask about ordinary links too: a {@code mailto:} one reads as a workspace path here.
     */
    static boolean linksWorkspaceFile(String markdown, @Nullable String agentName) {
        if (agentName == null) return false;
        // A space, not nothing: a label that is all code must stay a label.
        return LINK_PATTERN.matcher(CODE.matcher(markdown).replaceAll(" ")).results()
                .map(link -> extractWorkspaceRelative(linkTarget(link)))
                .anyMatch(relative -> relative != null && lookUp(agentName, relative).file() != null);
    }

    /** The path of a {@link #LINK_PATTERN} match, whichever of its two forms matched. */
    private static String linkTarget(MatchResult link) {
        return link.group(link.group(2) != null ? 2 : 4);
    }

    /**
     * {@link #lookUp}'s file, or {@code null} with a warning that says why the path can't be delivered. The caller
     * falls back to emitting the original markdown text.
     */
    private static @Nullable File resolveWorkspaceFile(String agentName, String relativePath) {
        var found = lookUp(agentName, relativePath);
        if (found.file() == null) EventLogger.warn(LOG_CATEGORY, agentName, LOG_SOURCE, found.refusal());
        return found.file();
    }

    /** A linked path's file, or null and why it can't be delivered. */
    private record Lookup(@Nullable File file, String refusal) {

        static Lookup refused(String why) {
            return new Lookup(null, why);
        }
    }

    /**
     * Resolve {@code relativePath} against {@code agentName}'s workspace via
     * {@link AgentService#acquireWorkspacePath} (which does lexical and canonical path-traversal validation).
     */
    private static Lookup lookUp(String agentName, String relativePath) {
        try {
            var path = AgentService.acquireWorkspacePath(agentName, relativePath);
            if (WorkspacePathGuard.isInSkillCredentials(AgentService.workspacePath(agentName), path)) {
                return Lookup.refused(
                        "File delivery refused: %s holds a skill's credentials or saved state".formatted(relativePath));
            }
            var file = path.toFile();
            if (!file.exists() || !file.isFile()) {
                return Lookup.refused("File delivery: workspace path does not exist: %s".formatted(relativePath));
            }
            return new Lookup(file, "");
        } catch (WorkspaceFiles.WorkspaceRefusedException e) {
            return Lookup.refused("File not delivered: %s: %s".formatted(relativePath, e.getMessage()));
        } catch (SecurityException _) {
            return Lookup.refused("File delivery rejected (path traversal): %s".formatted(relativePath));
        } catch (Exception e) {
            return Lookup.refused("File delivery resolution error for %s: %s".formatted(relativePath, e.getMessage()));
        }
    }

    /**
     * JCLAW-364: route {@code filename} to the native Telegram send method best
     * matching its extension. Images → {@link MediaKind#PHOTO}, OGG/Opus →
     * {@link MediaKind#VOICE}, other audio → {@link MediaKind#AUDIO}, video →
     * {@link MediaKind#VIDEO}; everything else (including a null/extension-less
     * name) falls back to {@link MediaKind#DOCUMENT}.
     */
    public static MediaKind classify(String filename) {
        if (hasExtensionIn(filename, IMAGE_EXTS)) return MediaKind.PHOTO;
        if (hasExtensionIn(filename, VOICE_EXTS)) return MediaKind.VOICE;
        if (hasExtensionIn(filename, AUDIO_EXTS)) return MediaKind.AUDIO;
        if (hasExtensionIn(filename, VIDEO_EXTS)) return MediaKind.VIDEO;
        return MediaKind.DOCUMENT;
    }

    private static boolean hasExtensionIn(String filename, List<String> exts) {
        if (filename == null) return false;
        var lower = filename.toLowerCase(Locale.ROOT);
        return exts.stream().anyMatch(lower::endsWith);
    }

    /**
     * Append {@code text} to the tail of {@code segments} if the last segment is
     * already text, otherwise add a new {@link TextSegment}. Keeps the output
     * list alternating text/file cleanly even when multiple file references sit
     * in one markdown blob.
     */
    private static void appendOrMergeText(List<Segment> segments, String text) {
        if (!segments.isEmpty() && segments.getLast() instanceof TextSegment(String markdown)) {
            segments.set(segments.size() - 1, new TextSegment(markdown + text));
        } else {
            segments.add(new TextSegment(text));
        }
    }
}
