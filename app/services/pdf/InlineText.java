package services.pdf;

import org.jspecify.annotations.Nullable;

import java.awt.Color;
import java.io.IOException;
import java.text.Bidi;
import java.text.BreakIterator;
import java.text.StringCharacterIterator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * One paragraph's styled text, with a font and an advance width for every character, broken into
 * lines at the opportunities {@link BreakIterator} finds (spaces, and between CJK characters) outside
 * an inline code span and a token's {@code .}, {@code -} and {@code /}, and drawn in visual order,
 * right-to-left runs reversed by {@link Bidi}.
 */
final class InlineText {

    /** Text and the style it is drawn in; a {@code '\n'} is a hard line break. */
    record Span(String text, Style style) {}

    /** Characters {@code [start, end)} of the text, trailing spaces left out, and the line's largest font size. */
    record Line(int start, int end, float width, float size) {}

    enum Align { LEFT, CENTER, RIGHT }

    private record Piece(String text, Style style, PdfFonts.Face face, float width) {}

    static final Color CODE_BACKGROUND = new Color(0xF2, 0xF2, 0xF2);
    private static final Map<Character, Character> MIRRORED = Map.of(
            '(', ')', ')', '(', '[', ']', ']', '[', '{', '}', '}', '{', '<', '>', '>', '<', '«', '»', '»', '«');

    private final String text;
    private final char[] chars;
    private final Style[] styles;
    /** The span each character came from, so a break can tell the inside of a code span from its edge. */
    private final int[] spans;
    private final PdfFonts.@Nullable Face[] faces;
    /** {@code offsets[i]} is the advance of the characters before index {@code i}, so a width is one subtraction. */
    private final double[] offsets;
    private final boolean rightToLeft;

    private InlineText(String text, Style[] styles, int[] spans, PdfFonts.@Nullable Face[] faces, float[] advances) {
        this.text = text;
        this.chars = text.toCharArray();
        this.styles = styles;
        this.spans = spans;
        this.faces = faces;
        this.offsets = new double[advances.length + 1];
        for (int i = 0; i < advances.length; i++) offsets[i + 1] = offsets[i] + advances[i];
        this.rightToLeft = Bidi.requiresBidi(chars, 0, chars.length)
                && !new Bidi(text, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT).baseIsLeftToRight();
    }

    /**
     * Lays out {@code spans}. Outside {@code preserveSpaces}, runs of whitespace collapse to one space as
     * HTML collapses them; inside it, spaces stay and tabs expand to the next multiple of four columns. An
     * emoji no font has is left out, where text in a script no font has draws {@link PdfFonts#MISSING_GLYPH}.
     */
    static InlineText of(List<Span> spans, PdfFonts fonts, boolean preserveSpaces) {
        var input = collect(spans, preserveSpaces, fonts);
        int[] cps = input[0];
        int[] owners = input[1];
        if (ArabicShaping.needed(cps)) {
            var shaped = ArabicShaping.shape(cps, fonts::drawable);
            var shapedOwners = new int[shaped.codePoints().length];
            for (int k = 0; k < shapedOwners.length; k++) shapedOwners[k] = owners[shaped.sources()[k]];
            cps = shaped.codePoints();
            owners = shapedOwners;
        }

        var text = new StringBuilder();
        var styles = new ArrayList<Style>();
        var spanOf = new ArrayList<Integer>();
        var faces = new ArrayList<PdfFonts.@Nullable Face>();
        var advances = new ArrayList<Float>();
        for (int k = 0; k < cps.length; k++) {
            int cp = cps[k];
            var style = spans.get(owners[k]).style();
            if (cp == '\n') {
                text.append('\n');
                styles.add(style);
                spanOf.add(owners[k]);
                faces.add(null);
                advances.add(0f);
                continue;
            }
            int type = Character.getType(cp);
            if (type == Character.CONTROL || type == Character.FORMAT || cp == 0xAD) continue;
            var face = fonts.face(cp, style);
            if (face == null) {
                if (type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK
                        || Character.isEmojiModifier(cp)) {
                    continue;
                }
                face = fonts.missingFace(style);
                cp = PdfFonts.missingGlyph(face);
            }
            text.appendCodePoint(cp);
            styles.add(style);
            spanOf.add(owners[k]);
            faces.add(face);
            advances.add(fonts.advance(face, cp, style.size()));
            if (Character.isSupplementaryCodePoint(cp)) {
                styles.add(style);
                spanOf.add(owners[k]);
                faces.add(face);
                advances.add(0f);
            }
        }
        var adv = new float[advances.size()];
        for (int i = 0; i < adv.length; i++) adv[i] = advances.get(i);
        return new InlineText(text.toString(), styles.toArray(Style[]::new),
                spanOf.stream().mapToInt(Integer::intValue).toArray(), faces.toArray(PdfFonts.Face[]::new), adv);
    }

    /**
     * The spans' code points, whitespace collapsed or kept, each paired with the index of its span. An emoji no
     * font draws is dropped before the whitespace around it collapses, so it leaves no doubled space.
     */
    private static int[][] collect(List<Span> spans, boolean preserveSpaces, PdfFonts fonts) {
        var cps = new int[16];
        var owners = new int[16];
        int n = 0;
        int column = 0;
        boolean afterSpace = true;
        for (int s = 0; s < spans.size(); s++) {
            var style = spans.get(s).style();
            var cpsOfSpan = spans.get(s).text().codePoints().toArray();
            int next = 0;
            while (next < cpsOfSpan.length) {
                int cp = cpsOfSpan[next];
                if (pictograph(cp) && fonts.face(cp, style) == null) {
                    next = emojiEnd(cpsOfSpan, next);
                    continue;
                }
                next++;
                int repeat = 1;
                if (preserveSpaces) {
                    if (cp == '\r') continue;
                    if (cp == '\t') {
                        repeat = 4 - column % 4;
                        cp = ' ';
                    }
                    column = cp == '\n' ? 0 : column + repeat;
                } else if (cp == '\n') {
                    if (n > 0 && cps[n - 1] == ' ') n--;
                    afterSpace = true;
                } else if (Character.isWhitespace(cp)) {
                    if (afterSpace) continue;
                    cp = ' ';
                    afterSpace = true;
                } else {
                    afterSpace = false;
                }
                for (int r = 0; r < repeat; r++) {
                    if (n == cps.length) {
                        cps = Arrays.copyOf(cps, n * 2);
                        owners = Arrays.copyOf(owners, n * 2);
                    }
                    cps[n] = cp;
                    owners[n++] = s;
                }
            }
        }
        if (!preserveSpaces && n > 0 && cps[n - 1] == ' ') n--;
        return new int[][] {Arrays.copyOf(cps, n), Arrays.copyOf(owners, n)};
    }

    /** An emoji or pictograph, a regional indicator (half a flag) included. */
    private static boolean pictograph(int cp) {
        return Character.isExtendedPictographic(cp) || cp >= 0x1F1E6 && cp <= 0x1F1FF;
    }

    /**
     * The end of the emoji starting at {@code start}: a flag's two regional indicators, or a pictograph with its
     * variation selectors, skin-tone modifiers, keycap mark, tag characters and the pictographs it joins with ZWJ.
     */
    private static int emojiEnd(int[] cps, int start) {
        int end = start + 1;
        if (cps[start] >= 0x1F1E6 && cps[start] <= 0x1F1FF) {
            return end < cps.length && cps[end] >= 0x1F1E6 && cps[end] <= 0x1F1FF ? end + 1 : end;
        }
        while (end < cps.length) {
            int cp = cps[end];
            if (cp == 0xFE0E || cp == 0xFE0F || cp == 0x20E3 || Character.isEmojiModifier(cp)
                    || cp >= 0xE0020 && cp <= 0xE007F) {
                end++;
            } else if (cp == 0x200D && end + 1 < cps.length && pictograph(cps[end + 1])) {
                end += 2;
            } else {
                break;
            }
        }
        return end;
    }

    boolean isEmpty() {
        return text.isEmpty();
    }

    /**
     * Breaks the text into lines no wider than {@code maxWidth}. A token wider than a line on its own is split
     * at the opportunities {@link #breakable} withholds: spaces inside a code span first, then after a
     * {@code .}, {@code -} or {@code /}, then between characters. A width of zero or less puts each character
     * on a line of its own.
     */
    List<Line> lines(float maxWidth) {
        var lines = new ArrayList<Line>();
        if (text.isEmpty()) return lines;
        float max = Math.max(maxWidth, 0f);
        int groupStart = 0;
        for (int i = 0; i <= text.length(); i++) {
            if (i == text.length() || text.charAt(i) == '\n') {
                breakGroup(groupStart, i, max, lines);
                groupStart = i + 1;
            }
        }
        return lines;
    }

    /** The width the text takes unbroken: its widest hard-broken line. */
    float naturalWidth() {
        float widest = 0;
        for (var line : lines(Float.MAX_VALUE)) widest = Math.max(widest, line.width());
        return widest;
    }

    /** The width of its widest unbreakable token. */
    float minimumWidth() {
        float widest = 0;
        int groupStart = 0;
        for (int i = 0; i <= text.length(); i++) {
            if (i < text.length() && text.charAt(i) != '\n') continue;
            int start = groupStart;
            for (int end : boundaries(groupStart, i)) {
                if (end < i && !breakable(end)) continue;
                widest = Math.max(widest, width(start, visibleEnd(start, end)));
                start = end;
            }
            groupStart = i + 1;
        }
        return widest;
    }

    /** The line being filled: where it starts, or -1 before it holds anything, and its width so far. */
    private static final class Cursor {
        int start = -1;
        float width;
    }

    private void breakGroup(int start, int end, float max, List<Line> out) {
        if (start == end) {
            out.add(new Line(start, end, 0, sizeAt(start)));
            return;
        }
        var all = boundaries(start, end);
        var cursor = new Cursor();
        int tokenStart = start;
        for (int b : all) {
            if (b < end && !breakable(b)) continue;
            place(tokenStart, b, max, 0, all, cursor, out);
            tokenStart = b;
        }
        if (cursor.start >= 0 && cursor.start < end) out.add(line(cursor.start, end));
    }

    /** The line break opportunities {@link BreakIterator} finds in {@code [start, end)}, ending with {@code end}. */
    private int[] boundaries(int start, int end) {
        if (start == end) return new int[0];
        var it = BreakIterator.getLineInstance(Locale.ROOT);
        it.setText(new StringCharacterIterator(text, start, end, start));
        var out = new int[8];
        int n = 0;
        for (int b = it.next(); b != BreakIterator.DONE; b = it.next()) {
            if (n == out.length) out = Arrays.copyOf(out, n * 2);
            out[n++] = b;
        }
        return Arrays.copyOf(out, n);
    }

    /** Whether a line may break before {@code index}: not inside an inline code span, nor inside a token. */
    private boolean breakable(int index) {
        boolean insideCode = spans[index - 1] == spans[index] && styles[index].codeBackground();
        return !insideCode && !splitsToken(index);
    }

    /**
     * Whether a break before {@code index} falls inside a token at a {@code .}, {@code -} or {@code /}, which
     * {@link BreakIterator} allows and which would split {@code -m} from its dash or {@code acp.workdir} at
     * its dot.
     */
    private boolean splitsToken(int index) {
        char before = chars[index - 1];
        return !Character.isWhitespace(before) && (joins(before) || joins(chars[index]));
    }

    private static boolean joins(char c) {
        return c == '.' || c == '-' || c == '/';
    }

    /**
     * Adds {@code [a, b)} to the line being filled, or starts the next line with it when it does not fit. A
     * piece wider than a whole line is split at the opportunities of the next {@code level}, its first parts
     * filling the current line: 1, the spaces inside a code span; 2, after a {@code .}, {@code -} or
     * {@code /}; past that, between characters, from a line of its own.
     */
    private void place(int a, int b, float max, int level, int[] all, Cursor cursor, List<Line> out) {
        if (width(a, visibleEnd(a, b)) > max) {
            if (level < 2) {
                int s = a;
                for (int k : opportunities(a, b, level + 1, all)) {
                    place(s, k, max, level + 1, all, cursor, out);
                    s = k;
                }
                return;
            }
            if (cursor.start >= 0) out.add(line(cursor.start, a));
            int x = a;
            while (width(x, visibleEnd(x, b)) > max) {
                int cut = fit(x, b, max);
                out.add(line(x, cut));
                x = cut;
            }
            cursor.start = x;
            cursor.width = width(x, b);
            return;
        }
        if (cursor.start >= 0 && cursor.width + width(a, visibleEnd(a, b)) > max) {
            out.add(line(cursor.start, a));
            cursor.start = -1;
        }
        if (cursor.start < 0) {
            cursor.start = a;
            cursor.width = width(a, b);
        } else {
            cursor.width += width(a, b);
        }
    }

    /** The opportunities of {@code level} inside {@code (a, b)}, then {@code b}. */
    private int[] opportunities(int a, int b, int level, int[] all) {
        var out = new int[8];
        int n = 0;
        for (int k = a + 1; k <= b; k++) {
            boolean take = k == b || (level == 1 ? Arrays.binarySearch(all, k) >= 0 && !splitsToken(k)
                    : Arrays.binarySearch(all, k) >= 0 || joins(chars[k - 1]));
            if (!take) continue;
            if (n == out.length) out = Arrays.copyOf(out, n * 2);
            out[n++] = k;
        }
        return Arrays.copyOf(out, n);
    }

    /** The end of the longest run of whole characters from {@code start} that fits, never less than one. */
    private int fit(int start, int end, float max) {
        var it = BreakIterator.getCharacterInstance(Locale.ROOT);
        it.setText(new StringCharacterIterator(text, start, end, start));
        int fitted = it.next();
        for (int next = it.next(); next != BreakIterator.DONE; next = it.next()) {
            if (width(start, next) > max) break;
            fitted = next;
        }
        return fitted;
    }

    private Line line(int start, int end) {
        int visible = visibleEnd(start, end);
        float size = start < visible ? 0 : sizeAt(start);
        for (int i = start; i < visible; i++) size = Math.max(size, styles[i].size());
        return new Line(start, visible, width(start, visible), size);
    }

    private int visibleEnd(int start, int end) {
        int e = end;
        while (e > start && chars[e - 1] == ' ') e--;
        return e;
    }

    private float width(int start, int end) {
        return (float) (offsets[end] - offsets[start]);
    }

    private float sizeAt(int index) {
        return styles.length == 0 ? 0 : styles[Math.min(index, styles.length - 1)].size();
    }

    /**
     * Draws {@code line} on its baseline inside {@code [left, left + width]}. A right-to-left paragraph
     * set {@link Align#LEFT} is drawn against the right edge instead.
     */
    void draw(PdfCanvas canvas, Line line, float left, float width, float baseline, Align align) throws IOException {
        var effective = align == Align.LEFT && rightToLeft ? Align.RIGHT : align;
        float x = switch (effective) {
            case LEFT -> left;
            case CENTER -> left + (width - line.width()) / 2;
            case RIGHT -> left + width - line.width();
        };
        var pieces = pieces(line);

        float px = x;
        for (var p : pieces) {
            if (p.style().codeBackground()) {
                float size = p.style().size();
                canvas.fillRect(px - 1.5f, baseline - size * 0.3f, p.width() + 3f, size * 1.2f, CODE_BACKGROUND);
            }
            px += p.width();
        }
        px = x;
        for (var p : pieces) {
            canvas.text(p.text(), p.face(), p.style(), px, baseline);
            px += p.width();
        }
        px = x;
        String link = null;
        float linkStart = 0;
        float linkSize = 0;
        for (var p : pieces) {
            var style = p.style();
            float size = style.size();
            if (style.underline()) {
                canvas.line(px, baseline - size * 0.12f, px + p.width(), baseline - size * 0.12f, size * 0.06f, style.color());
            }
            if (style.strike()) {
                canvas.line(px, baseline + size * 0.3f, px + p.width(), baseline + size * 0.3f, size * 0.06f, style.color());
            }
            if (!Objects.equals(link, style.link())) {
                if (link != null) canvas.link(linkStart, baseline - linkSize * 0.25f, px - linkStart, linkSize * 1.2f, link);
                link = style.link();
                linkStart = px;
                linkSize = 0;
            }
            linkSize = Math.max(linkSize, size);
            px += p.width();
        }
        if (link != null) canvas.link(linkStart, baseline - linkSize * 0.25f, px - linkStart, linkSize * 1.2f, link);
    }

    /** The line cut where style or font changes, in the order the pieces are drawn left to right. */
    private List<Piece> pieces(Line line) {
        int s = line.start();
        int e = line.end();
        var pieces = new ArrayList<Piece>();
        if (s == e) return pieces;
        if (!Bidi.requiresBidi(chars, s, e)) {
            split(s, e, false, pieces);
            return pieces;
        }
        var bidi = new Bidi(text.substring(s, e), rightToLeft ? Bidi.DIRECTION_RIGHT_TO_LEFT : Bidi.DIRECTION_LEFT_TO_RIGHT);
        var levels = new ArrayList<Byte>();
        for (int r = 0; r < bidi.getRunCount(); r++) {
            int before = pieces.size();
            int level = bidi.getRunLevel(r);
            split(s + bidi.getRunStart(r), s + bidi.getRunLimit(r), level % 2 == 1, pieces);
            for (int k = before; k < pieces.size(); k++) levels.add((byte) level);
        }
        var ordered = pieces.toArray();
        var levelArray = new byte[levels.size()];
        for (int k = 0; k < levelArray.length; k++) levelArray[k] = levels.get(k);
        Bidi.reorderVisually(levelArray, 0, ordered, 0, ordered.length);
        var visual = new ArrayList<Piece>(ordered.length);
        for (var o : ordered) visual.add((Piece) o);
        return visual;
    }

    private void split(int start, int end, boolean reversed, List<Piece> out) {
        int i = start;
        while (i < end) {
            int j = i + 1;
            while (j < end && styles[j].equals(styles[i]) && Objects.equals(faces[j], faces[i])) j++;
            var face = Objects.requireNonNull(faces[i], "a line holds no hard break");
            var part = text.substring(i, j);
            out.add(new Piece(reversed ? reverse(part) : part, styles[i], face, width(i, j)));
            i = j;
        }
    }

    /** Reverses {@code s} by whole characters, a base letter kept ahead of its marks, and mirrors brackets. */
    private static String reverse(String s) {
        var it = BreakIterator.getCharacterInstance(Locale.ROOT);
        it.setText(s);
        var clusters = new ArrayList<String>();
        int start = it.first();
        for (int end = it.next(); end != BreakIterator.DONE; start = end, end = it.next()) {
            clusters.add(s.substring(start, end));
        }
        var out = new StringBuilder(s.length());
        for (int k = clusters.size() - 1; k >= 0; k--) {
            var cluster = clusters.get(k);
            var mirror = cluster.length() == 1 ? MIRRORED.get(cluster.charAt(0)) : null;
            out.append(mirror != null ? mirror.toString() : cluster);
        }
        return out.toString();
    }
}
