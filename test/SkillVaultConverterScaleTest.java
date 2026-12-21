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
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static services.SkillVaultConverter.SECRET;

/**
 * Converting a file that holds thousands of values (JF-795): the time grows in proportion to their count, and each
 * value is named, numbered and given its line as {@code SkillVaultConverterTest} pins for a few.
 */
class SkillVaultConverterScaleTest extends UnitTest {

    private static final String HEAD = "---\nname: probe\ndescription: d\n---\n# Probe\n";
    private static final String SECTION = "\n## Secrets\n\nThe operator adds these in this skill's Secrets panel on the"
            + " agent that uses it. An agent cannot.\n\n```secrets\n";
    private static final String PEM = "-----BEGIN PRIVATE KEY-----\nMIIEvQIBADANBgkqhkiG9w0BAQEFAASC\n-----END PRIVATE KEY-----";
    private static final int VALUES = 30_000;
    private static final int MAX_DECLARED = 32;
    /**
     * About 40 times the 0.5 to 0.9 s 30,000 values take on a developer's Mac, and under a third of the 97 to 110 s
     * they took when each value reread the file before it.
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
        var dir = root.resolve("probe");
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

    private static String lines(IntFunction<String> line) {
        return IntStream.rangeClosed(1, VALUES).mapToObj(line).collect(Collectors.joining());
    }

    /**
     * What converting {@code path}, whose {@code i}th value stands on line {@code i + 2}, must give: every value
     * replaced by its numbered name, the first 32 declared on their lines and the rest named in a warning.
     */
    private static void assertConvertedWithEveryValueNumbered(SkillVaultConverter.Converted converted, String path,
                                                             String replaced) throws Exception {
        var c = converted.conversion();
        var names = IntStream.rangeClosed(1, VALUES).mapToObj(SkillVaultConverterScaleTest::password).toList();
        var declared = IntStream.rangeClosed(1, MAX_DECLARED)
                .mapToObj(i -> new Declared(password(i), SECRET, "%s (line %d)".formatted(path, i + 2))).toList();
        assertEquals(declared, c.declared());
        assertEquals(List.of(new ValueFile(path, "keys-replaced", names, null)), c.valueFiles());
        assertEquals(List.of(Check.warning(("SKILL.md's secrets section declares at most 32 values, so %d more were not"
                + " declared: %s. Declare them in another skill the agent has.").formatted(VALUES - MAX_DECLARED,
                String.join(", ", names.subList(MAX_DECLARED, VALUES))))), c.checks());
        var section = declared.stream().map(d -> d.name() + "=   # From " + d.origin() + "\n")
                .collect(Collectors.joining());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION + section + "```\n", path, replaced), written(converted));
    }

    @Test
    void thirtyThousandPasswordElementsInOneXmlFileConvertInSecondsEachUnderItsOwnNumber() throws Exception {
        var xml = "<?xml version=\"1.0\"?>\n<config>\n%s</config>\n";
        var dir = skill("SKILL.md", HEAD,
                "tools/data.xml", xml.formatted(lines(i -> "  <password>" + value(i) + "</password>\n")));

        var converted = assertTimeoutPreemptively(LIMIT, () -> SkillVaultConverter.convert(dir));

        assertConvertedWithEveryValueNumbered(converted, "tools/data.xml",
                xml.formatted(lines(i -> "  <password>$" + password(i) + "</password>\n")));
    }

    @Test
    void thirtyThousandPasswordLinesInOneDocumentConvertInSecondsEachUnderItsOwnNumber() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "references/notes.md", "# Notes\n\n" + lines(i -> "password=" + value(i) + "\n"));

        var converted = assertTimeoutPreemptively(LIMIT, () -> SkillVaultConverter.convert(dir));

        assertConvertedWithEveryValueNumbered(converted, "references/notes.md",
                "# Notes\n\n" + lines(i -> "password=$" + password(i) + "\n"));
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
