package services.pdf;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.function.IntPredicate;

/**
 * Contextual forms for Arabic letters. PDFBox draws a font's glyphs one character at a time and runs
 * no OpenType shaping, so each letter is swapped here for its isolated, final, initial or medial
 * presentation form, and lam followed by alef for their ligature. Text extraction maps the forms
 * back to the letters.
 */
final class ArabicShaping {

    private ArabicShaping() {}

    private static final int LAM = 0x0644;
    private static final int TATWEEL = 0x0640;

    /** Letter, its isolated presentation form, and how many forms follow it in order isolated, final,
     *  initial, medial: 1 joins neither side, 2 joins only the letter before it, 4 joins both. */
    private static final int[][] TABLE = {
            {0x0621, 0xFE80, 1}, {0x0622, 0xFE81, 2}, {0x0623, 0xFE83, 2}, {0x0624, 0xFE85, 2},
            {0x0625, 0xFE87, 2}, {0x0626, 0xFE89, 4}, {0x0627, 0xFE8D, 2}, {0x0628, 0xFE8F, 4},
            {0x0629, 0xFE93, 2}, {0x062A, 0xFE95, 4}, {0x062B, 0xFE99, 4}, {0x062C, 0xFE9D, 4},
            {0x062D, 0xFEA1, 4}, {0x062E, 0xFEA5, 4}, {0x062F, 0xFEA9, 2}, {0x0630, 0xFEAB, 2},
            {0x0631, 0xFEAD, 2}, {0x0632, 0xFEAF, 2}, {0x0633, 0xFEB1, 4}, {0x0634, 0xFEB5, 4},
            {0x0635, 0xFEB9, 4}, {0x0636, 0xFEBD, 4}, {0x0637, 0xFEC1, 4}, {0x0638, 0xFEC5, 4},
            {0x0639, 0xFEC9, 4}, {0x063A, 0xFECD, 4}, {0x0641, 0xFED1, 4}, {0x0642, 0xFED5, 4},
            {0x0643, 0xFED9, 4}, {0x0644, 0xFEDD, 4}, {0x0645, 0xFEE1, 4}, {0x0646, 0xFEE5, 4},
            {0x0647, 0xFEE9, 4}, {0x0648, 0xFEED, 2}, {0x0649, 0xFEEF, 2}, {0x064A, 0xFEF1, 4},
            {0x067E, 0xFB56, 4}, {0x0686, 0xFB7A, 4}, {0x0698, 0xFB8A, 2}, {0x06A9, 0xFB8E, 4},
            {0x06AF, 0xFB92, 4}, {0x06CC, 0xFBFC, 4},
    };

    /** Alef that follows a lam, and the isolated form of their ligature; the final form is the next code point. */
    private static final Map<Integer, Integer> LAM_ALEF = Map.of(0x0622, 0xFEF5, 0x0623, 0xFEF7, 0x0625, 0xFEF9, 0x0627, 0xFEFB);

    private static final Map<Integer, int[]> FORMS = new HashMap<>();

    static {
        for (var row : TABLE) FORMS.put(row[0], new int[] {row[1], row[2]});
    }

    /** Shaped text: each output code point with the index of the input code point it came from. */
    record Shaped(int[] codePoints, int[] sources) {
        @Override
        public boolean equals(Object o) {
            return o instanceof Shaped(var otherCodePoints, var otherSources)
                    && Arrays.equals(codePoints, otherCodePoints) && Arrays.equals(sources, otherSources);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(codePoints) + Arrays.hashCode(sources);
        }

        @Override
        public String toString() {
            return "Shaped[codePoints=" + Arrays.toString(codePoints) + ", sources=" + Arrays.toString(sources) + "]";
        }
    }

    static boolean needed(int[] codePoints) {
        for (int cp : codePoints) {
            if (FORMS.containsKey(cp)) return true;
        }
        return false;
    }

    /**
     * Rewrites the Arabic letters of {@code cps} into presentation forms, keeping a letter as it is when
     * {@code drawable} has no glyph for its form.
     */
    static Shaped shape(int[] cps, IntPredicate drawable) {
        var out = new int[cps.length];
        var sources = new int[cps.length];
        int n = 0;
        for (int i = 0; i < cps.length; i++) {
            int cp = cps[i];
            var forms = FORMS.get(cp);
            if (forms == null) {
                out[n] = cp;
                sources[n++] = i;
                continue;
            }
            int prev = neighbor(cps, i, -1);
            int next = neighbor(cps, i, 1);
            boolean joinsPrev = prev >= 0 && joinsForward(cps[prev]);
            Integer ligature = cp == LAM && next == i + 1 ? LAM_ALEF.get(cps[next]) : null;
            if (ligature != null) {
                int form = ligature + (joinsPrev ? 1 : 0);
                if (drawable.test(form)) {
                    out[n] = form;
                    sources[n++] = i;
                    i++;
                    continue;
                }
            }
            boolean joinsNext = forms[1] == 4 && next >= 0 && joinsBackward(cps[next]);
            int offset = switch (forms[1]) {
                case 4 -> (joinsPrev ? 1 : 0) + (joinsNext ? 2 : 0);
                case 2 -> joinsPrev ? 1 : 0;
                default -> 0;
            };
            int form = forms[0] + offset;
            out[n] = drawable.test(form) ? form : cp;
            sources[n++] = i;
        }
        return new Shaped(Arrays.copyOf(out, n), Arrays.copyOf(sources, n));
    }

    /** The nearest code point before ({@code step} -1) or after (+1) index {@code i} that is not a combining mark. */
    private static int neighbor(int[] cps, int i, int step) {
        for (int j = i + step; j >= 0 && j < cps.length; j += step) {
            if (Character.getType(cps[j]) != Character.NON_SPACING_MARK) return j;
        }
        return -1;
    }

    private static boolean joinsForward(int cp) {
        if (cp == TATWEEL) return true;
        var forms = FORMS.get(cp);
        return forms != null && forms[1] == 4;
    }

    private static boolean joinsBackward(int cp) {
        if (cp == TATWEEL) return true;
        var forms = FORMS.get(cp);
        return forms != null && forms[1] >= 2;
    }
}
