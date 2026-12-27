package services;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Rewrites the paths SKILL.md gives for files the vault converter moved (JF-410): wherever a moved file's old relative
 * path stands as a whole token in a link target, an inline code span, a fenced code block or the front matter's
 * {@code license} line, which is where SKILL.md files give the paths an agent runs or reads and the file a license's
 * terms are in. Prose is left alone. A path may stand after the skill's own folder or a template such as
 * {@code {baseDir}/}, so {@code skills/x/scripts/run.py} follows the file too.
 */
final class SkillMdPaths {

    private SkillMdPaths() {}

    private static final Pattern FENCE = Pattern.compile(" {0,3}(`{3,}+|~{3,}+).*");
    private static final Pattern INLINE_CODE = Pattern.compile("(`++)(.+?)\\1");
    private static final Pattern LINK_TARGET = Pattern.compile("]\\(([^)\\s]++)");
    /** Anthropic's skills give {@code license: Complete terms in LICENSE.txt}. */
    private static final Pattern LICENSE_LINE = Pattern.compile("(?m)^license:[ \t]*+(\\S.*(?<![ \t]))");
    private static final Pattern FRONT_MATTER = Pattern.compile("\\A---\\r?\\n(.*?)\\r?\\n---(?:\\r?\\n|\\z)", Pattern.DOTALL);
    private static final String STARTS = " \t\n`'\"([=:,<";
    private static final String ENDS = " \t\n`'\")],;:#?!>";

    private record Region(int start, int end) {}

    /**
     * {@code md} with each of {@code fileMoves} (old path to new) and {@code folderMoves} (old {@code folder/} to new)
     * rewritten in its code, link targets and {@code license} line. Adds to {@code named} each old path or folder it
     * rewrote.
     */
    static String rewrite(String md, Map<String, String> fileMoves, Map<String, String> folderMoves, String skillFolder,
                          Set<String> named) {
        if (fileMoves.isEmpty() && folderMoves.isEmpty()) return md;
        var olds = new ArrayList<String>(fileMoves.keySet());
        olds.addAll(folderMoves.keySet());
        olds.sort(Comparator.comparingInt(String::length).reversed());
        var out = new StringBuilder(md.length() + 64);
        int at = 0;
        for (var region : regions(md)) {
            out.append(md, at, region.start());
            out.append(rewriteRegion(md.substring(region.start(), region.end()), olds, fileMoves, folderMoves, skillFolder, named));
            at = region.end();
        }
        return out.append(md, at, md.length()).toString();
    }

    /**
     * The fenced code blocks, inline code spans, link targets and {@code license} value of {@code md}, in order and
     * apart.
     */
    private static List<Region> regions(String md) {
        var out = new ArrayList<Region>();
        var fenced = new ArrayList<Region>();
        String fence = null;
        int lineStart = 0;
        int blockStart = -1;
        while (lineStart <= md.length()) {
            int nl = md.indexOf('\n', lineStart);
            int lineEnd = nl < 0 ? md.length() : nl;
            var line = md.substring(lineStart, lineEnd);
            if (fence == null) {
                var m = FENCE.matcher(line);
                if (m.matches()) {
                    fence = m.group(1);
                    blockStart = lineEnd;
                }
            } else if (closes(line, fence)) {
                fenced.add(new Region(blockStart, lineStart));
                fence = null;
            }
            if (nl < 0) break;
            lineStart = nl + 1;
        }
        int at = 0;
        for (var block : fenced) {
            inlineRegions(md, at, block.start(), out);
            out.add(block);
            at = block.end();
        }
        inlineRegions(md, at, md.length(), out);
        var license = licenseValue(md);
        if (license != null && out.stream().noneMatch(r -> license.start() < r.end() && license.end() > r.start())) {
            out.add(license);
            out.sort(Comparator.comparingInt(Region::start));
        }
        return out;
    }

    /** The value of the front matter's top-level {@code license} line, or null when it has none. */
    private static @Nullable Region licenseValue(String md) {
        var front = FRONT_MATTER.matcher(md);
        if (!front.find()) return null;
        var line = LICENSE_LINE.matcher(md).region(front.start(1), front.end(1));
        return line.find() ? new Region(line.start(1), line.end(1)) : null;
    }

    /** A fence closes on a run of its own character, at least as long, with nothing after it. */
    private static boolean closes(String line, String fence) {
        var run = line.strip();
        return run.length() >= fence.length() && run.chars().allMatch(c -> c == fence.charAt(0));
    }

    private static void inlineRegions(String md, int from, int to, List<Region> out) {
        var spans = new ArrayList<Region>();
        var code = INLINE_CODE.matcher(md).region(from, to);
        while (code.find()) spans.add(new Region(code.start(2), code.end(2)));
        var link = LINK_TARGET.matcher(md).region(from, to);
        while (link.find()) {
            var r = new Region(link.start(1), link.end(1));
            if (spans.stream().noneMatch(s -> r.start() < s.end() && r.end() > s.start())) spans.add(r);
        }
        spans.sort(Comparator.comparingInt(Region::start));
        out.addAll(spans);
    }

    private static String rewriteRegion(String text, List<String> olds, Map<String, String> fileMoves,
                                        Map<String, String> folderMoves, String skillFolder, Set<String> named) {
        var out = new StringBuilder(text.length() + 32);
        int i = 0;
        while (i < text.length()) {
            var old = movedPathAt(text, i, olds, skillFolder);
            if (old == null) {
                out.append(text.charAt(i++));
                continue;
            }
            out.append(old.endsWith("/") ? folderMoves.get(old) : fileMoves.get(old));
            named.add(old);
            i += old.length();
        }
        return out.toString();
    }

    /** The first of {@code olds} that stands as a whole path at {@code i}, or null. */
    private static @Nullable String movedPathAt(String text, int i, List<String> olds, String skillFolder) {
        for (var old : olds) {
            if (!text.startsWith(old, i) || !startsToken(text, i, skillFolder)) continue;
            if (old.endsWith("/") || endsToken(text, i + old.length())) return old;
        }
        return null;
    }

    /**
     * Whether a path may start at {@code i}: at the start, after a space, quote or bracket, after {@code ./}, or after
     * the skill's own folder or a template's closing brace, as in {@code skills/x/} or {@code {baseDir}/}.
     */
    private static boolean startsToken(String s, int i, String skillFolder) {
        if (i == 0 || STARTS.indexOf(s.charAt(i - 1)) >= 0) return true;
        if (s.charAt(i - 1) != '/') return false;
        int slash = i - 1;
        int k = slash;
        while (k > 0 && isSegmentChar(s.charAt(k - 1))) k--;
        var segment = s.substring(k, slash);
        return segment.equals(".") || segment.endsWith("}") || (!skillFolder.isEmpty() && segment.equals(skillFolder));
    }

    private static boolean isSegmentChar(char c) {
        return Character.isLetterOrDigit(c) || "-_.{}$".indexOf(c) >= 0;
    }

    private static boolean endsToken(String s, int end) {
        if (end == s.length() || ENDS.indexOf(s.charAt(end)) >= 0) return true;
        return s.charAt(end) == '.' && (end + 1 == s.length() || !Character.isLetterOrDigit(s.charAt(end + 1)));
    }
}
