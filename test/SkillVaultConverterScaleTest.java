import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.SkillPromotionService;
import services.SkillVaultConverter;
import services.SkillVaultConverter.Check;
import services.SkillVaultConverter.Declared;
import services.SkillVaultConverter.ValueFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import java.util.function.IntUnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static services.SkillVaultConverter.SECRET;

/**
 * Converting a file that holds thousands of values (JF-795): eight times the values take at most twice eight times as
 * long, and each value is named, numbered and given its line as {@code SkillVaultConverterTest} pins for a few.
 */
class SkillVaultConverterScaleTest extends UnitTest {

    private static final String HEAD = "---\nname: probe\ndescription: d\n---\n# Probe\n";
    private static final String SECTION = """

            ## Secrets

            The operator adds these in this skill's Secrets panel on the agent that uses it. An agent cannot.

            ```secrets
            """;
    private static final String PEM = "-----BEGIN PRIVATE KEY-----\nMIIEvQIBADANBgkqhkiG9w0BAQEFAASC\n-----END PRIVATE KEY-----";
    private static final int VALUES = 30_000;
    private static final int FEWER = VALUES / 8;
    private static final int MAX_DECLARED = 32;
    /**
     * Twice the eightfold growth a time proportional to the values gives. On a developer's Mac, going from 3,750 values
     * to 30,000 took 7.7 to 8.6 times as long (one value a line: 8.6 to 10.8 with every core busy), and 24 to 64
     * times with any one of these reverted to rereading the file for each value: numbering a name, relining, a value's
     * line, a URL password's {@code ://} lookback, an element's overlap check (elements only), the name beside a
     * value's lookback to its line's start (pairs on one line only). A ratio, unlike a time limit, does not let a
     * regression pass on a faster host.
     */
    private static final double MAX_GROWTH = 16;
    /** Each size converts this often and its fastest run counts, so a pause from other work on the host is not counted. */
    private static final int RUNS = 3;
    /**
     * One conversion's bound, so a converter that rereads for every value fails in seconds rather than minutes: with
     * numbering a name reverted, 30,000 values took 70 s.
     */
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private Path root;

    @BeforeEach
    void setUp() throws Exception {
        root = Files.createTempDirectory("vault-converter-scale-");
    }

    @AfterEach
    void tearDown() throws Exception {
        SkillPromotionService.deleteRecursive(root);
    }

    private Path skill(String... pathsAndTexts) throws Exception {
        return skillIn(root, pathsAndTexts);
    }

    private static Path skillIn(Path parent, String... pathsAndTexts) throws Exception {
        var dir = parent.resolve("probe");
        for (int i = 0; i < pathsAndTexts.length; i += 2) {
            var file = dir.resolve(pathsAndTexts[i]);
            Files.createDirectories(file.getParent());
            Files.writeString(file, pathsAndTexts[i + 1]);
        }
        return dir;
    }

    private static Map<String, String> written(SkillVaultConverter.Converted converted) throws Exception {
        var out = new LinkedHashMap<String, String>();
        for (var entry : converted.files().entrySet()) {
            var output = entry.getValue();
            out.put(entry.getKey(), output.text() != null ? output.text()
                    : new String(Files.readAllBytes(output.source()), StandardCharsets.UTF_8));
        }
        return out;
    }

    /** The name the converter numbers the {@code i}th value under PASSWORD by: PASSWORD, then PASSWORD_2 on. */
    private static String password(int i) {
        return i == 1 ? "PASSWORD" : "PASSWORD_" + i;
    }

    private static String value(int i) {
        return "Xk9pQ" + i + "vLm2";
    }

    private static String joined(IntFunction<String> each) {
        return joined(VALUES, each);
    }

    private static String joined(int count, IntFunction<String> each) {
        return IntStream.rangeClosed(1, count).mapToObj(each).collect(Collectors.joining());
    }

    private record Timed(SkillVaultConverter.Converted converted, long nanos) {}

    private static Timed timed(Path dir) {
        return assertTimeoutPreemptively(LIMIT, () -> {
            long start = System.nanoTime();
            var converted = SkillVaultConverter.convert(dir);
            return new Timed(converted, System.nanoTime() - start);
        });
    }

    /**
     * Converts a skill whose {@code path} holds {@link #FEWER} values and one whose {@code path} holds {@link #VALUES},
     * in turn after a conversion that warms the JIT, asserts the second took at most {@link #MAX_GROWTH} times as long
     * as the first, and gives the second's result.
     */
    private SkillVaultConverter.Converted convertedInTimeProportionalToItsValues(String path, IntFunction<String> text)
            throws Exception {
        var fewer = skillIn(root.resolve("fewer"), "SKILL.md", HEAD, path, text.apply(FEWER));
        var all = skillIn(root.resolve("all"), "SKILL.md", HEAD, path, text.apply(VALUES));
        timed(fewer);
        long fewerNanos = Long.MAX_VALUE;
        long allNanos = Long.MAX_VALUE;
        SkillVaultConverter.Converted converted = null;
        for (int run = 0; run < RUNS; run++) {
            fewerNanos = Math.min(fewerNanos, timed(fewer).nanos());
            var timed = timed(all);
            allNanos = Math.min(allNanos, timed.nanos());
            converted = timed.converted();
        }
        double growth = (double) allNanos / fewerNanos;
        long fewerMs = fewerNanos / 1_000_000;
        long allMs = allNanos / 1_000_000;
        assertTrue(growth <= MAX_GROWTH, () -> "%,d values took %d ms and %,d took %d ms, %.1f times as long: over %.0f"
                .formatted(FEWER, fewerMs, VALUES, allMs, growth, MAX_GROWTH));
        return converted;
    }

    /**
     * What converting {@code path}, whose {@code i}th value stands on line {@code lineOf(i)}, must give: every value
     * replaced by its numbered name, the first 32 declared on their lines and the rest named in a warning.
     */
    private static void assertConvertedWithEveryValueNumbered(SkillVaultConverter.Converted converted, String path,
                                                             IntUnaryOperator lineOf, String replaced)
            throws Exception {
        var c = converted.conversion();
        var names = IntStream.rangeClosed(1, VALUES).mapToObj(SkillVaultConverterScaleTest::password).toList();
        var declared = IntStream.rangeClosed(1, MAX_DECLARED).mapToObj(
                i -> new Declared(password(i), SECRET, "%s (line %d)".formatted(path, lineOf.applyAsInt(i)))).toList();
        assertEquals(declared, c.declared());
        assertEquals(List.of(new ValueFile(path, "keys-replaced", names, null)), c.valueFiles());
        var left = names.subList(MAX_DECLARED, VALUES);
        assertEquals(List.of(new Check("warning", null, null, left, null, null, null,
                ("SKILL.md's secrets section declares at most 32 values, so %d more were not declared: %s. Declare them"
                        + " in another skill the agent has.").formatted(left.size(), String.join(", ", left)))), c.checks());
        var section = declared.stream().map(d -> d.name() + "=   # From " + d.origin() + "\n")
                .collect(Collectors.joining());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION + section + "```\n", path, replaced), written(converted));
    }

    @Test
    void passwordElementsInOneXmlFileConvertInTimeProportionalToTheirCountEachUnderItsOwnNumber() throws Exception {
        var xml = "<?xml version=\"1.0\"?>\n<config>\n%s</config>\n";

        var converted = convertedInTimeProportionalToItsValues("tools/data.xml",
                count -> xml.formatted(joined(count, i -> "  <password>" + value(i) + "</password>\n")));

        assertConvertedWithEveryValueNumbered(converted, "tools/data.xml", i -> i + 2,
                xml.formatted(joined(i -> "  <password>$" + password(i) + "</password>\n")));
    }

    /** Elements on one line, as a minified file holds them: a step reading a value's whole line reads the file. */
    @Test
    void passwordElementsOnOneLineConvertInTimeProportionalToTheirCountEachUnderItsOwnNumber() throws Exception {
        var xml = "<?xml version=\"1.0\"?>\n<config>\n%s\n</config>\n";

        var converted = convertedInTimeProportionalToItsValues("tools/data.xml",
                count -> xml.formatted(joined(count, i -> "<password>" + value(i) + "</password>")));

        assertConvertedWithEveryValueNumbered(converted, "tools/data.xml", _ -> 3,
                xml.formatted(joined(i -> "<password>$" + password(i) + "</password>")));
    }

    @Test
    void passwordLinesInOneDocumentConvertInTimeProportionalToTheirCountEachUnderItsOwnNumber() throws Exception {
        var converted = convertedInTimeProportionalToItsValues("references/notes.md",
                count -> "# Notes\n\n" + joined(count, i -> "password=" + value(i) + "\n"));

        assertConvertedWithEveryValueNumbered(converted, "references/notes.md", i -> i + 2,
                "# Notes\n\n" + joined(i -> "password=$" + password(i) + "\n"));
    }

    /**
     * On one line, a value's lookback to its line's start reads back to the file's start. The words between pairs
     * lengthen it against the work done for each value: with one space between them, {@code besideName}'s old lookback
     * grew 17.9 times, just over the ceiling; with these words, 24.7.
     */
    @Test
    void passwordPairsOnOneLineConvertInTimeProportionalToTheirCountEachUnderItsOwnNumber() throws Exception {
        var words = " and so on".repeat(4) + " ";

        var converted = convertedInTimeProportionalToItsValues("references/notes.md",
                count -> "# Notes\n\n" + joined(count, i -> "password=" + value(i) + words) + "\n");

        assertConvertedWithEveryValueNumbered(converted, "references/notes.md", _ -> 3,
                "# Notes\n\n" + joined(i -> "password=$" + password(i) + words) + "\n");
    }

    /**
     * Numbering goes on from the last number a name took, and still skips one a value took under its own name
     * meanwhile, as PASSWORD_3 here, or one SKILL.md already declares, as PASSWORD_5.
     */
    @Test
    void numberingSkipsANumberTakenSinceTheLastOneItGave() throws Exception {
        var dir = skill("SKILL.md", HEAD + SECTION + "PASSWORD_5=   # set by hand\n```\n",
                "credentials/a.env", "PASSWORD=" + value(1) + "\n",
                "credentials/b.env", "PASSWORD=" + value(2) + "\n",
                "credentials/c.env", "PASSWORD_3=" + value(3) + "\n",
                "credentials/d.env", "PASSWORD=" + value(4) + "\n",
                "references/notes.md", "# Notes\n\npassword=" + value(6) + "\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Declared("PASSWORD", SECRET, "credentials/a.env (PASSWORD)"),
                new Declared("PASSWORD_2", SECRET, "credentials/b.env (PASSWORD)"),
                new Declared("PASSWORD_3", SECRET, "credentials/c.env (PASSWORD_3)"),
                new Declared("PASSWORD_4", SECRET, "credentials/d.env (PASSWORD)"),
                new Declared("PASSWORD_6", SECRET, "references/notes.md (line 3)")), converted.conversion().declared());
        assertEquals("# Notes\n\npassword=$PASSWORD_6\n", written(converted).get("references/notes.md"));
    }

    /**
     * A declaration's line is where its own {@code $NAME} first stands once the file is converted: a key of three
     * lines replaced by one moves the lines after it up, and {@code $PASSWORD_2} on an earlier line is not
     * {@code $PASSWORD}.
     */
    @Test
    void aDeclarationTakesTheLineOfItsOwnNameNotOfALongerOneItBegins() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "credentials/old.env", "PASSWORD_2=" + value(2) + "\n",
                "references/notes.md", "# Notes\n\n" + PEM + "\npassword=" + value(2) + "\npassword=" + value(1) + "\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Declared("PASSWORD_2", SECRET, "credentials/old.env (PASSWORD_2)"),
                new Declared("PRIVATE_KEY", SECRET, "references/notes.md (line 3)"),
                new Declared("PASSWORD", SECRET, "references/notes.md (line 5)")), converted.conversion().declared());
        assertEquals("# Notes\n\n$PRIVATE_KEY\npassword=$PASSWORD_2\npassword=$PASSWORD\n",
                written(converted).get("references/notes.md"));
    }
}
