import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.EventLogger;
import services.SkillPromotionService;
import services.SkillSecrets;
import services.SkillVaultConverter;
import services.SkillVaultConverter.Check;
import services.SkillVaultConverter.Declared;
import services.SkillVaultConverter.LeftOut;
import services.SkillVaultConverter.Moved;
import services.SkillVaultConverter.ValueFile;
import utils.GsonHolder;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static services.SkillVaultConverter.SECRET;
import static services.SkillVaultConverter.SETTING;

/**
 * What converting a skill to the vault format does (JF-410): its values declared and their files removed, its files
 * laid out in tools/ and references/, SKILL.md's paths following them, and the record of it holding no value.
 */
class SkillVaultConverterTest extends UnitTest {

    private static final String HEAD = "---\nname: probe\ndescription: d\n---\n# Probe\n";
    private static final String SECTION = """

            ## Secrets

            The operator adds these in this skill's Secrets panel on the agent that uses it. An agent cannot.

            ```secrets
            """;
    private static final String STRIPE_KEY = "sk_" + "live_51HxQk2eZvKYlo2C0aBcDeFgH";

    private Path root;

    @BeforeEach
    void setUp() throws Exception {
        root = Files.createTempDirectory("vault-converter-");
    }

    @AfterEach
    void tearDown() throws Exception {
        SkillPromotionService.deleteRecursive(root);
    }

    /** A skill folder named {@code probe} holding {@code pathsAndTexts}. */
    private Path skill(String... pathsAndTexts) throws Exception {
        var dir = root.resolve("probe");
        for (int i = 0; i < pathsAndTexts.length; i += 2) {
            var file = dir.resolve(pathsAndTexts[i]);
            Files.createDirectories(file.getParent());
            Files.writeString(file, pathsAndTexts[i + 1]);
        }
        return dir;
    }

    /** Each file of the converted skill with its text, as publishing it would write it. */
    private static Map<String, String> written(SkillVaultConverter.Converted converted) throws Exception {
        var out = new LinkedHashMap<String, String>();
        for (var entry : converted.files().entrySet()) {
            var output = entry.getValue();
            out.put(entry.getKey(), output.text() != null ? output.text()
                    : new String(Files.readAllBytes(output.source()), StandardCharsets.UTF_8));
        }
        return out;
    }

    /** A one-page PDF holding {@code text}, or no text at all when it is null. */
    private static void pdf(Path file, String text) throws Exception {
        try (var doc = new PDDocument()) {
            var page = new PDPage();
            doc.addPage(page);
            if (text != null) {
                try (var cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(
                            FontName.HELVETICA), 12);
                    cs.newLineAtOffset(72, 700);
                    cs.showText(text);
                    cs.endText();
                }
            }
            doc.save(file.toFile());
        }
    }

    /** {@code text} as PowerShell 5 writes it: UTF-16LE, after a byte order mark unless {@code bom} is false. */
    private static byte[] utf16le(String text, boolean bom) {
        var body = text.getBytes(StandardCharsets.UTF_16LE);
        if (!bom) return body;
        var out = new byte[body.length + 2];
        out[0] = (byte) 0xFF;
        out[1] = (byte) 0xFE;
        System.arraycopy(body, 0, out, 2, body.length);
        return out;
    }

    /** Every file of the converted skill as one text, to show no value reached any of them. */
    private static String allText(SkillVaultConverter.Converted converted) throws Exception {
        return String.join("\n", written(converted).values());
    }

    // ==================== the acceptance skill ====================

    @Test
    void aCredentialsFileIsDeclaredKeyByKeyAndRemovedAndItsNotesMoveWithTheirLink() throws Exception {
        var dir = skill("SKILL.md", HEAD + "\nRead [the notes](docs/notes.md).\n",
                "credentials/config.json", "{\"stripe_api_key\": \"" + STRIPE_KEY + "\", \"account_email\": \"ops@example.com\"}",
                "docs/notes.md", "Notes.\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("STRIPE_API_KEY", SECRET, "credentials/config.json (stripe_api_key)"),
                new Declared("ACCOUNT_EMAIL", SETTING, "credentials/config.json (account_email)")), c.declared());
        assertEquals(List.of(new ValueFile("credentials/config.json", "removed", List.of("STRIPE_API_KEY", "ACCOUNT_EMAIL"), null)),
                c.valueFiles());
        assertEquals(List.of(new Moved("docs/notes.md", "references/notes.md", 1, true, null)), c.moved());
        assertEquals(List.of(), c.leftOut());
        assertEquals(List.of(), c.checks());
        assertTrue(c.declaresValues());
        assertTrue(c.oldFormat());
        assertEquals(Map.of(
                "SKILL.md", HEAD + "\nRead [the notes](references/notes.md).\n" + SECTION
                        + "STRIPE_API_KEY=   # From credentials/config.json (stripe_api_key)\n"
                        + "setting ACCOUNT_EMAIL=   # From credentials/config.json (account_email)\n```\n",
                "references/notes.md", "Notes.\n"), written(converted));
        var skillMd = written(converted).get("SKILL.md");
        assertEquals(List.of("STRIPE_API_KEY"), SkillSecrets.declaredIn(skillMd).stream().map(SkillSecrets.Declared::name).toList());
        assertEquals(List.of("ACCOUNT_EMAIL"), SkillSecrets.settingsIn(skillMd).stream().map(SkillSecrets.DeclaredSetting::name).toList());
    }

    @Test
    void theRecordOfAConversionHoldsNoValue() throws Exception {
        var dir = skill("SKILL.md", HEAD + "\nCall with `-H \"Authorization: Bearer " + STRIPE_KEY + "\"`.\n",
                "credentials/config.json", "{\"stripe_api_key\": \"" + STRIPE_KEY + "\", \"account_email\": \"ops@example.com\"}",
                "token.txt", "ghp_0123456789abcdefghijABCDEFGHIJ0123\n");

        var json = GsonHolder.GSON.toJson(SkillVaultConverter.convert(dir).conversion());

        assertEquals("{\"declared\":["
                + "{\"name\":\"STRIPE_API_KEY\",\"kind\":\"secret\",\"origin\":\"credentials/config.json (stripe_api_key)\"},"
                + "{\"name\":\"ACCOUNT_EMAIL\",\"kind\":\"setting\",\"origin\":\"credentials/config.json (account_email)\"},"
                + "{\"name\":\"TOKEN\",\"kind\":\"secret\",\"origin\":\"token.txt (the whole file)\"}],"
                + "\"valueFiles\":["
                + "{\"path\":\"credentials/config.json\",\"outcome\":\"removed\",\"names\":[\"STRIPE_API_KEY\",\"ACCOUNT_EMAIL\"],\"why\":null},"
                + "{\"path\":\"token.txt\",\"outcome\":\"removed\",\"names\":[\"TOKEN\"],\"why\":null},"
                + "{\"path\":\"SKILL.md\",\"outcome\":\"keys-replaced\",\"names\":[\"STRIPE_API_KEY\"],\"why\":null}],"
                + "\"moved\":[],\"leftOut\":[],"
                + "\"checks\":[],\"declaresValues\":true}", json);
    }

    // ==================== a skill already in the vault format ====================

    @Test
    void aSkillInTheVaultFormatIsLeftByteForByte() throws Exception {
        var skillMd = HEAD + SECTION + "WEATHER_API_KEY=api.example.com   # The API key\n```\n\nRun `tools/run.py`.\n";
        var dir = skill("SKILL.md", skillMd, "tools/run.py", "print('hi')\n", "references/guide.md", "Guide.\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(), c.declared());
        assertEquals(List.of(), c.valueFiles());
        assertEquals(List.of(), c.moved());
        assertEquals(List.of(), c.leftOut());
        assertEquals(List.of(), c.checks());
        assertTrue(c.declaresValues(), "its declared key still needs a value");
        assertFalse(c.changed());
        assertFalse(SkillVaultConverter.isOldFormat(dir));
        for (var output : converted.files().values()) assertNull(output.text(), "nothing is rewritten");
        assertEquals(Map.of("SKILL.md", skillMd, "tools/run.py", "print('hi')\n", "references/guide.md", "Guide.\n"),
                written(converted));
    }

    // ==================== values files ====================

    @Test
    void aNestedKeyIsDeclaredAsOneValueBesideThePlainKeys() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "credentials/stripe.json", "{\"api_key\": \"" + STRIPE_KEY + "\", \"options\": {\"retries\": 3}}");

        var c = SkillVaultConverter.convert(dir).conversion();

        assertEquals(List.of(new Declared("STRIPE_API_KEY", SECRET, "credentials/stripe.json (api_key)"),
                new Declared("STRIPE_OPTIONS", SECRET, "credentials/stripe.json (options)")), c.declared());
    }

    /** A JSON null is no value: it is not declared, and a file whose only other keys are nested is one whole value. */
    @Test
    void aNullKeyIsNotDeclaredAndDoesNotSplitAFileOfNestedKeys() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "credentials/oauth.json", "{\"installed\": {\"client_id\": \"x.apps.googleusercontent.com\"}, \"note\": null}",
                "credentials/stripe.json", "{\"api_key\": \"" + STRIPE_KEY + "\", \"note\": null}",
                "credentials/unset.json", "{\"api_key\": null}");

        var c = SkillVaultConverter.convert(dir).conversion();

        assertEquals(List.of(new Declared("OAUTH", SECRET, "credentials/oauth.json (the whole file)"),
                new Declared("STRIPE_API_KEY", SECRET, "credentials/stripe.json (api_key)")), c.declared());
        assertEquals(List.of(new ValueFile("credentials/oauth.json", "removed", List.of("OAUTH"), null),
                new ValueFile("credentials/stripe.json", "removed", List.of("STRIPE_API_KEY"), null),
                new ValueFile("credentials/unset.json", "removed-undeclared", List.of(), "it holds no value")), c.valueFiles());
    }

    @Test
    void aFileWithNoPlainValueIsOneWholeFileValueNamedAfterIt() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "credentials/google-oauth.json", "{\"installed\": {\"client_id\": \"x.apps.googleusercontent.com\"}}");

        var c = SkillVaultConverter.convert(dir).conversion();

        assertEquals(List.of(new Declared("GOOGLE_OAUTH", SECRET, "credentials/google-oauth.json (the whole file)")),
                c.declared());
    }

    @Test
    void anEmptyJsonObjectIsRemovedWithNothingDeclared() throws Exception {
        var dir = skill("SKILL.md", HEAD, "credentials/config.json", "{}");

        var c = SkillVaultConverter.convert(dir).conversion();

        assertEquals(List.of(), c.declared());
        assertEquals(List.of(new ValueFile("credentials/config.json", "removed-undeclared", List.of(), "it holds no value")),
                c.valueFiles());
    }

    /** A key is named after its file unless the stem is config, credentials or secrets, so settings.yaml prefixes. */
    @Test
    void yamlAndEnvFilesGiveEachLineItsName() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "credentials/secrets.yaml", "api_token: 9f8e7d6c5b4a39281706\nregion: eu-west-1\n",
                "credentials/settings.yaml", "api_token: 0a1b2c3d4e5f60718293\n",
                "credentials/slack.env", "export SLACK_BOT_TOKEN=xoxb-1234567890-abcdefghij\nCHANNEL=general\n");

        var c = SkillVaultConverter.convert(dir).conversion();

        assertEquals(List.of(new Declared("API_TOKEN", SECRET, "credentials/secrets.yaml (api_token)"),
                new Declared("REGION", SETTING, "credentials/secrets.yaml (region)"),
                new Declared("SETTINGS_API_TOKEN", SECRET, "credentials/settings.yaml (api_token)"),
                new Declared("SLACK_BOT_TOKEN", SECRET, "credentials/slack.env (SLACK_BOT_TOKEN)"),
                new Declared("CHANNEL", SETTING, "credentials/slack.env (CHANNEL)")), c.declared());
    }

    /** A colon is a separator only before a space, so an address or a user:password pair is one whole-file value. */
    @Test
    void aFileHoldingOneUrlOrPairIsOneWholeFileValueAndANameColonLineIsStillAName() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "credentials/api-base-url.txt", "https://api.example.com/v2\n",
                "credentials/basic-auth.txt", "admin:hunter2-pass\n",
                "credentials/service.txt", "API_TOKEN: 9f8e7d6c5b4a39281706\n",
                "credentials/slack-webhook.txt", "https://hooks.slack.com/services/" + "T0001/B0001/abcdefghijklmnopqrstuvwx\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Declared("API_BASE_URL", SETTING, "credentials/api-base-url.txt (the whole file)"),
                new Declared("BASIC_AUTH", SECRET, "credentials/basic-auth.txt (the whole file)"),
                new Declared("API_TOKEN", SECRET, "credentials/service.txt (API_TOKEN)"),
                new Declared("SLACK_WEBHOOK", SECRET, "credentials/slack-webhook.txt (the whole file)")),
                converted.conversion().declared());
        assertEquals(List.of("SKILL.md"), List.copyOf(converted.files().keySet()));
    }

    /** A block scalar is its text, and a nested key is its JSON, each one value whose kind its content decides. */
    @Test
    void aYamlBlockScalarIsItsTextAndANestedKeyIsOneValue() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "credentials/gcp.yaml", """
                        project_id: my-project
                        service_account: |
                          {"type": "service_account", "client_email": "bot@my-project.iam.gserviceaccount.com"}
                        options:
                          retries: 3
                          scopes: [read, write]
                        """);

        var c = SkillVaultConverter.convert(dir).conversion();

        assertEquals(List.of(new Declared("GCP_PROJECT_ID", SETTING, "credentials/gcp.yaml (project_id)"),
                new Declared("GCP_SERVICE_ACCOUNT", SECRET, "credentials/gcp.yaml (service_account)"),
                new Declared("GCP_OPTIONS", SECRET, "credentials/gcp.yaml (options)")), c.declared());
    }

    @Test
    void aYamlFileOfOnlyNestedKeysIsOneWholeFileValue() throws Exception {
        var dir = skill("SKILL.md", HEAD, "credentials/oauth.yaml", "installed:\n  client_id: x.apps.example.com\n");

        var c = SkillVaultConverter.convert(dir).conversion();

        assertEquals(List.of(new Declared("OAUTH", SECRET, "credentials/oauth.yaml (the whole file)")), c.declared());
    }

    @Test
    void aDocumentInCredentialsMovesToReferencesAndDeclaresNothing() throws Exception {
        var dir = skill("SKILL.md", HEAD + "\nSee `credentials/README.md`.\n",
                "credentials/README.md", "Put your key in config.json.\n",
                "credentials/config.json", "{\"api_key\": \"" + STRIPE_KEY + "\"}");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("API_KEY", SECRET, "credentials/config.json (api_key)")), c.declared());
        assertEquals(List.of(new Moved("credentials/README.md", "references/README.md", 1, true, null)), c.moved());
        assertEquals(Map.of("SKILL.md", HEAD + "\nSee `references/README.md`.\n" + SECTION
                        + "API_KEY=   # From credentials/config.json (api_key)\n```\n",
                "references/README.md", "Put your key in config.json.\n"), written(converted));
    }

    /**
     * Only a credentials/ document JClaw read for keys may leave the folder: a PDF it cannot read, or a document too
     * large to read, is dropped as any unreadable values file is, and only a README by its exact name is a document.
     */
    @Test
    void aCredentialsDocumentJclawCannotReadIsDroppedAndAReadmeLookalikeIsAValuesFile() throws Exception {
        var limit = 2 * 1024 * 1024;
        var dir = skill("SKILL.md", HEAD, "credentials/guide.md", "x".repeat(limit + 1),
                "credentials/readme-token.txt", "ghp_0123456789abcdefghijABCDEFGHIJ0123\n");
        Files.write(dir.resolve("credentials/keys.pdf"), new byte[]{'%', 'P', 'D', 'F', '-', '1', '.', '4', '\n', 0, (byte) 0xE2});

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("README_TOKEN", SECRET, "credentials/readme-token.txt (the whole file)")),
                c.declared());
        assertEquals(List.of(
                new ValueFile("credentials/guide.md", "removed-undeclared", List.of(), "too large to read"),
                new ValueFile("credentials/keys.pdf", "removed-undeclared", List.of(),
                        "a binary file, which JClaw cannot read names from"),
                new ValueFile("credentials/readme-token.txt", "removed", List.of("README_TOKEN"), null)), c.valueFiles());
        assertEquals(List.of(Check.dropped("credentials/guide.md", "JClaw does not read a file this large"),
                Check.dropped("credentials/keys.pdf", "JClaw cannot read names from a binary file")), c.checks());
        assertEquals(List.of("SKILL.md"), List.copyOf(converted.files().keySet()));
    }

    @Test
    void aCredentialsFileOverTheReadLimitIsDroppedAsTooLargeAndOneAtTheLimitIsRead() throws Exception {
        var limit = 2 * 1024 * 1024;
        var dir = skill("SKILL.md", HEAD, "credentials/at-limit.txt", "a".repeat(limit),
                "credentials/over-limit.txt", "a".repeat(limit + 1));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("AT_LIMIT", SECRET, "credentials/at-limit.txt (the whole file)")), c.declared());
        assertEquals(new ValueFile("credentials/over-limit.txt", "removed-undeclared", List.of(), "too large to read"),
                c.valueFiles().get(1));
        assertEquals(List.of(Check.dropped("credentials/over-limit.txt", "JClaw does not read a file this large")), c.checks());
        assertEquals(List.of("SKILL.md"), List.copyOf(converted.files().keySet()));
    }

    @Test
    void aBinaryCredentialsFileIsRemovedUndeclaredAndTheOperatorIsTold() throws Exception {
        var dir = skill("SKILL.md", HEAD);
        Files.createDirectories(dir.resolve("credentials"));
        Files.write(dir.resolve("credentials/keystore.p12"), new byte[]{0x30, (byte) 0x82, 0, 0x0A, 0});

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(), c.declared());
        assertEquals(List.of(new ValueFile("credentials/keystore.p12", "removed-undeclared", List.of(),
                "a binary file, which JClaw cannot read names from")), c.valueFiles());
        assertEquals(List.of(Check.dropped("credentials/keystore.p12", "JClaw cannot read names from a binary file")), c.checks());
        assertEquals(List.of("SKILL.md"), List.copyOf(converted.files().keySet()));
    }

    @Test
    void aSecondValueForTheSameNameIsNumberedAndTheSameValueSharesOneName() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "credentials/a.env", "API_TOKEN=9f8e7d6c5b4a39281706\n",
                "credentials/b.env", "API_TOKEN=0a1b2c3d4e5f60718293\n",
                "credentials/c.env", "API_TOKEN=9f8e7d6c5b4a39281706\n");

        var c = SkillVaultConverter.convert(dir).conversion();

        assertEquals(List.of(new Declared("API_TOKEN", SECRET, "credentials/a.env (API_TOKEN)"),
                new Declared("API_TOKEN_2", SECRET, "credentials/b.env (API_TOKEN)")), c.declared());
        assertEquals(List.of("API_TOKEN"), c.valueFiles().get(2).names());
    }

    @Test
    void thirtyTwoValuesAreDeclaredAndTheThirtyThirdIsNamedInAWarning() throws Exception {
        var env = new StringBuilder();
        IntStream.rangeClosed(1, 33).forEach(i ->
                env.append("TOKEN_%02d=%s%02d".formatted(i, "9f8e7d6c5b4a392817", i)).append('\n'));
        var exactly = skill("SKILL.md", HEAD, "credentials/many.env", env.toString().lines().limit(32)
                .map(l -> l + "\n").reduce("", String::concat));
        var thirtyTwo = SkillVaultConverter.convert(exactly).conversion();
        assertEquals(32, thirtyTwo.declared().size());
        assertEquals(List.of(), thirtyTwo.checks());

        Files.writeString(exactly.resolve("credentials/many.env"), env.toString());
        var thirtyThree = SkillVaultConverter.convert(exactly).conversion();

        assertEquals(32, thirtyThree.declared().size());
        assertEquals("TOKEN_32", thirtyThree.declared().getLast().name());
        assertEquals(List.of(new Check("warning", null, null, List.of("TOKEN_33"), null, null, null,
                "SKILL.md's secrets section declares at most 32 values, so 1 more were not declared: TOKEN_33. Declare"
                        + " them in another skill the agent has.")), thirtyThree.checks());
    }

    // ==================== values in tools/, credentials/ and structured files ====================

    /**
     * Only real code in tools/ keeps what it holds: a file of values there, such as a .env or a config.json, goes to the
     * vault and is removed, and the result names each script that reads it.
     */
    @Test
    void aValuesFileInToolsGoesToTheVaultAndEachScriptThatReadsItIsNamed() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "tools/.env", "API_KEY=correcthorsebatterystaple\n",
                "tools/config.json", "{\"password\": \"correcthorsebatterystaple2\", \"region\": \"eu-west-1\"}",
                "tools/run.py", "from dotenv import load_dotenv\nload_dotenv('.env')\nconfig = json.load(open(HERE / 'config.json'))\n",
                "tools/settings.py", "API_KEY = \"" + STRIPE_KEY + "\"\n",
                "tools/colors.csv", "red,#f00\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("API_KEY", SECRET, "tools/.env (API_KEY)"),
                new Declared("PASSWORD", SECRET, "tools/config.json (password)"),
                new Declared("REGION", SETTING, "tools/config.json (region)"),
                new Declared("API_KEY_2", SECRET, "tools/settings.py (line 1)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/.env", "removed", List.of("API_KEY"), null),
                new ValueFile("tools/config.json", "removed", List.of("PASSWORD", "REGION"), null),
                new ValueFile("tools/settings.py", "keys-replaced", List.of("API_KEY_2"), null)), c.valueFiles());
        assertEquals(List.of(Check.keysReplaced("tools/settings.py", List.of("API_KEY_2")),
                Check.script("tools/run.py", "tools/.env", List.of("API_KEY")),
                Check.script("tools/run.py", "tools/config.json", List.of("PASSWORD", "REGION"))), c.checks());
        assertEquals(List.of("SKILL.md", "tools/colors.csv", "tools/run.py", "tools/settings.py"),
                List.copyOf(converted.files().keySet()));
        assertFalse(allText(converted).contains("correcthorsebatterystaple"), allText(converted));
    }

    /**
     * Only real code in tools/ keeps what it holds (comment 17431): a values or key file is never code, whatever its
     * mode, as conformance once marked every file it took for a binary executable, and a text file that starts with
     * {@code MZ} is no Windows program. A data file with the executable bit is data.
     */
    @Test
    void aValuesOrKeyFileIsNeverCodeWhateverItsModeOrFirstBytes() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "tools/.env", "DB_PASSWORD=correcthorsebatterystaple\n",
                "tools/mz.txt", "MZ_API_PASSWORD=correcthorsebatterystaple\n",
                "tools/datasets/colors.csv", "ghp_0123456789abcdefghijABCDEFGHIJ0123\n",
                "tools/run.py", "load_dotenv('.env')\n");
        Files.write(dir.resolve("tools/client.p12"), new byte[]{0x30, (byte) 0x82, 0, 0x0A, 0});
        for (var path : List.of("tools/.env", "tools/client.p12", "tools/datasets/colors.csv")) {
            Files.setPosixFilePermissions(dir.resolve(path), PosixFilePermissions.fromString("rwxr-xr-x"));
        }

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("DB_PASSWORD", SECRET, "tools/.env (DB_PASSWORD)"),
                new Declared("COLORS", SECRET, "tools/datasets/colors.csv (the whole file)"),
                new Declared("MZ_API_PASSWORD", SECRET, "tools/mz.txt (MZ_API_PASSWORD)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/.env", "removed", List.of("DB_PASSWORD"), null),
                new ValueFile("tools/client.p12", "removed-undeclared", List.of(), "a binary file, which JClaw cannot read names from"),
                new ValueFile("tools/datasets/colors.csv", "removed", List.of("COLORS"), null),
                new ValueFile("tools/mz.txt", "removed", List.of("MZ_API_PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(Check.script("tools/run.py", "tools/.env", List.of("DB_PASSWORD")),
                Check.dropped("tools/client.p12", "JClaw cannot read names from a binary file")), c.checks());
        assertEquals(List.of("SKILL.md", "tools/run.py"), List.copyOf(converted.files().keySet()));
        assertTrue(c.oldFormat(), "a library copy holding them is marked");
    }

    /**
     * A file is a program by an executable's header or a shebang: ELF, Mach-O, a Java class, or a Windows program whose
     * {@code MZ} header points at its {@code PE} signature. Two letters at the start of a text are not one.
     */
    @Test
    void onlyAnExecutablesHeaderOrAShebangMakesAFileRunnable() throws Exception {
        var dir = Files.createDirectories(root.resolve("runnable"));
        var pe = new byte[0x48];
        pe[0] = 'M';
        pe[1] = 'Z';
        pe[0x3C] = 0x40;
        pe[0x40] = 'P';
        pe[0x41] = 'E';
        var notPe = pe.clone();
        notPe[0x41] = 'X';
        var pastTheEnd = pe.clone();
        pastTheEnd[0x3C] = 0x46;
        var cases = new LinkedHashMap<String, byte[]>();
        cases.put("elf", new byte[]{0x7F, 'E', 'L', 'F', 2});
        cases.put("macho", new byte[]{(byte) 0xCF, (byte) 0xFA, (byte) 0xED, (byte) 0xFE, 7});
        cases.put("class", new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0});
        cases.put("shebang", "#!/bin/sh\necho hi\n".getBytes(StandardCharsets.UTF_8));
        cases.put("pe", pe);
        cases.put("pe-without-signature", notPe);
        cases.put("pe-signature-past-the-end", pastTheEnd);
        cases.put("mz-text", "MZ_API_PASSWORD=correcthorsebatterystaple\n".getBytes(StandardCharsets.UTF_8));
        cases.put("one-byte", new byte[]{'#'});
        cases.put("empty", new byte[0]);
        var runnable = new ArrayList<String>();
        for (var entry : cases.entrySet()) {
            var file = dir.resolve(entry.getKey());
            Files.write(file, entry.getValue());
            if (SkillVaultConverter.isRunnable(file)) runnable.add(entry.getKey());
        }

        assertEquals(List.of("elf", "macho", "class", "shebang", "pe"), runnable);
    }

    /**
     * A PDF or Word document in tools/ is a document as anywhere else (comment 17427: no PDFs in a skill folder): its
     * text becomes a Markdown reference read for keys, and one with no text is left out. A web page in tools/ is used
     * as it is.
     */
    @Test
    void aDocumentInToolsBecomesAMarkdownReferenceOrIsLeftOut() throws Exception {
        var dir = skill("SKILL.md", HEAD + "\nRead `tools/manual.pdf`.\n",
                "tools/run.py", "print(1)\n", "tools/page.html", "<html><body>Hi</body></html>\n");
        pdf(dir.resolve("tools/manual.pdf"), "password: Tr0ub4dor&3xyz");
        pdf(dir.resolve("tools/scan.pdf"), null);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Moved("tools/manual.pdf", "references/manual.md", 1, true,
                "converted to Markdown: its text only, without its layout or images")), c.moved());
        assertEquals(List.of(new LeftOut("tools/scan.pdf", "a document with no text JClaw can read")), c.leftOut());
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "references/manual.md (line 1)")), c.declared());
        assertEquals(List.of(new ValueFile("references/manual.md", "keys-replaced", List.of("PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(Check.warning("tools/scan.pdf was left out: JClaw found no text in it, and a skill keeps a"
                + " document only as Markdown.")), c.checks());
        var written = written(converted);
        assertEquals("password: $PASSWORD\n", written.get("references/manual.md"));
        assertEquals(List.of("SKILL.md", "references/manual.md", "tools/page.html", "tools/run.py"),
                List.copyOf(converted.files().keySet()));
        assertTrue(written.get("SKILL.md").startsWith(HEAD + "\nRead `references/manual.md`.\n"), written.get("SKILL.md"));
        assertTrue(SkillVaultConverter.isOldFormat(dir), "the library marks it before its text is read");
    }

    /**
     * An INI or TOML file of sections is a values file when the redactor flags a value in it, whatever the value looks
     * like: each value is named by its key, with its section in front where two sections share a key.
     */
    @Test
    void aSectionedIniOrTomlFileIsAValuesFile() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "config.ini", "; the database\n[db]\npassword = correct horse battery staple\nuser = ops\n",
                "tools/settings.toml", "[api]\napi_key = \"Xk9#mQ2vLp8wRt\"\n\n[backup.api]\napi_key = \"correct horse battery staple\"\n",
                "tools/display.ini", "[ui]\ntheme = dark\n",
                "tools/sync.py", "cfg = tomllib.load(open('settings.toml', 'rb'))\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "config.ini (db.password)"),
                new Declared("SKILL_USER", SETTING, "config.ini (db.user)"),
                new Declared("API_API_KEY", SECRET, "tools/settings.toml (api.api_key)"),
                new Declared("BACKUP_API_API_KEY", SECRET, "tools/settings.toml (backup.api.api_key)")), c.declared());
        assertEquals(List.of(new ValueFile("config.ini", "removed", List.of("PASSWORD", "SKILL_USER"), null),
                new ValueFile("tools/settings.toml", "removed", List.of("API_API_KEY", "BACKUP_API_API_KEY"), null)),
                c.valueFiles());
        assertEquals(List.of(Check.script("tools/sync.py", "tools/settings.toml", List.of("API_API_KEY", "BACKUP_API_API_KEY"))),
                c.checks());
        assertEquals(List.of("SKILL.md", "tools/display.ini", "tools/sync.py"), List.copyOf(converted.files().keySet()));
        assertFalse(allText(converted).contains("correct horse"), allText(converted));
        assertFalse(allText(converted).contains("Xk9#"), allText(converted));
    }

    /**
     * A file JClaw keeps in which the redactor flags a word JClaw did not take for a key, such as a password of plain
     * words ending its line, is named in a check, so the operator learns of it; a reference to a value, and a label
     * that runs on into prose, are no such word.
     */
    @Test
    void aKeptFileThatMayStillHoldAValueIsNamedInACheck() throws Exception {
        var dir = skill("SKILL.md", HEAD + "\nSign in with `password: $DB_PASSWORD`.\n",
                "references/setup.md", "# Setup\n\npassword: correcthorsebatterystaple\n",
                "references/usage.md", """
                        # Usage

                        Set `password: $DB_PASSWORD` first.

                        Name the renewed secret: `using SHOP_KEY in header api-key`.
                        """);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(Check.warning("references/setup.md looks like it holds a value JClaw did not replace: check it.")),
                c.checks());
        assertEquals(List.of(), c.declared());
        assertEquals("# Setup\n\npassword: correcthorsebatterystaple\n", written(converted).get("references/setup.md"));
    }

    /**
     * A script is named only for a file it reads: reading the template beside a removed .env is not reading the .env,
     * and a word such as token in its code is not the removed credentials/token.
     */
    @Test
    void aScriptIsNamedOnlyForAFileItReads() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "tools/.env", "API_KEY=correcthorsebatterystaple\n",
                "tools/.env.example", "API_KEY=\n",
                "credentials/token", "correcthorsebatterystaple3\n",
                "tools/setup.py", "shutil.copy('.env.example', 'out')\ntoken = os.environ['TOKEN']\n",
                "tools/run.py", "load_dotenv('.env')\n");

        var c = SkillVaultConverter.convert(dir).conversion();

        assertEquals(List.of(new Declared("TOKEN", SECRET, "credentials/token (the whole file)"),
                new Declared("API_KEY", SECRET, "tools/.env (API_KEY)")), c.declared());
        assertEquals(List.of(Check.script("tools/run.py", "tools/.env", List.of("API_KEY"))), c.checks());
    }

    /**
     * In credentials/ only a README by its exact name is a document; any other file there is read as values, whatever
     * its extension, so a note holding a password never reaches the library.
     */
    @Test
    void aCredentialsFileWithADocumentsExtensionIsReadAsValues() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "credentials/access.md", "Password: correct horse battery staple\n",
                "credentials/readme-first.md", "admin-console-passphrase\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "credentials/access.md (Password)"),
                new Declared("README_FIRST", SECRET, "credentials/readme-first.md (the whole file)")), c.declared());
        assertEquals(List.of(new ValueFile("credentials/access.md", "removed", List.of("PASSWORD"), null),
                new ValueFile("credentials/readme-first.md", "removed", List.of("README_FIRST"), null)), c.valueFiles());
        assertEquals(List.of(), c.moved());
        assertEquals(List.of("SKILL.md"), List.copyOf(converted.files().keySet()));
        assertFalse(allText(converted).contains("correct horse battery staple"), allText(converted));
    }

    /**
     * Outside credentials/, a JSON or YAML file the redactor flags is read as values even when it nests: its plain
     * top-level keys are split out, a nested one is one value, and a file of only nested keys is one whole value.
     */
    @Test
    void aJsonOrYamlFileWithANestedBlockTheRedactorFlagsIsReadAsValues() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "config.json", "{\"password\": \"correcthorsebatterystaple\", \"options\": {\"retries\": 3}}",
                "settings.yaml", "database:\n  host: db.example.com\n  password: correcthorsebatterystaple\n",
                "tools/schema.json", "{\"type\": \"object\", \"properties\": {\"city\": {\"type\": \"string\"}}}");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "config.json (password)"),
                new Declared("OPTIONS", SECRET, "config.json (options)"),
                new Declared("SETTINGS", SECRET, "settings.yaml (the whole file)")), c.declared());
        assertEquals(List.of(new ValueFile("config.json", "removed", List.of("PASSWORD", "OPTIONS"), null),
                new ValueFile("settings.yaml", "removed", List.of("SETTINGS"), null)), c.valueFiles());
        assertEquals(List.of("SKILL.md", "tools/schema.json"), List.copyOf(converted.files().keySet()));
        assertFalse(allText(converted).contains("correcthorsebatterystaple"), allText(converted));
    }

    /**
     * A key file written as UTF-16 with a byte order mark, as PowerShell 5 writes one, is decoded and read; one JClaw
     * cannot read as text, such as UTF-16 with no mark or a keystore, is dropped with its check line, never copied.
     */
    @Test
    void aKeyFileIsDecodedByItsByteOrderMarkOrDroppedWhenJclawCannotReadIt() throws Exception {
        var dir = skill("SKILL.md", HEAD);
        Files.createDirectories(dir.resolve("tools"));
        Files.write(dir.resolve("tools/.env"), utf16le("API_KEY=correcthorsebatterystaple\r\n", true));
        Files.write(dir.resolve("config.env"), utf16le("DB_PASSWORD=correcthorsebatterystaple\r\n", false));
        var utf8Bom = "\uFEFFSLACK_BOT_TOKEN=xoxb-1234567890-abcdefghij\n".getBytes(StandardCharsets.UTF_8);
        Files.write(dir.resolve("slack.env"), utf8Bom);
        Files.write(dir.resolve("client.p12"), new byte[]{0x30, (byte) 0x82, 0, 0x0A, 0});

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("SLACK_BOT_TOKEN", SECRET, "slack.env (SLACK_BOT_TOKEN)"),
                new Declared("API_KEY", SECRET, "tools/.env (API_KEY)")), c.declared());
        assertEquals(List.of(
                new ValueFile("client.p12", "removed-undeclared", List.of(), "a binary file, which JClaw cannot read names from"),
                new ValueFile("config.env", "removed-undeclared", List.of(), "a binary file, which JClaw cannot read names from"),
                new ValueFile("slack.env", "removed", List.of("SLACK_BOT_TOKEN"), null),
                new ValueFile("tools/.env", "removed", List.of("API_KEY"), null)), c.valueFiles());
        assertEquals(List.of(Check.dropped("client.p12", "JClaw cannot read names from a binary file"),
                Check.dropped("config.env", "JClaw cannot read names from a binary file")), c.checks());
        assertEquals(List.of("SKILL.md"), List.copyOf(converted.files().keySet()));
    }

    /**
     * A private key JClaw cannot read as text, such as one in DER, is dropped with its check line wherever it sits,
     * never copied unread; a {@code .key} that is a zip is a Keynote presentation, kept with a check that JClaw did not
     * open it. A PuTTY key is text the redactor has no shape for, so its name alone makes it one whole-file value.
     */
    @Test
    void aKeyFileJclawCannotReadIsDroppedWhereverItSitsAndAPuttyKeyIsOneValue() throws Exception {
        var ppk = """
                PuTTY-User-Key-File-3: ssh-ed25519
                Encryption: none
                Comment: deploy
                Public-Lines: 2
                AAAAC3NzaC1lZDI1NTE5AAAAIHm3p2aQ9xYz
                Q9xYz0123456789abcdefghij
                Private-Lines: 1
                AAAAIGc2V2cbz0123456789abcdefghijklmnop
                Private-MAC: 0f1e2d3c4b5a69788796a5b4c3d2e1f0
                """;
        var dir = skill("SKILL.md", HEAD, "tools/deploy.ppk", ppk, "tools/run.py", "print(1)\n");
        var der = new byte[]{0x30, (byte) 0x82, 0x04, (byte) 0xA4, 0x02, 0x01, 0x00, 0x02, (byte) 0x82, 0x01, 0x01, 0x00};
        for (var path : List.of("server.key", "tools/client.key", "tools/client.der", "tools/client.p8")) {
            Files.write(dir.resolve(path), der);
        }
        Files.write(dir.resolve("tools/slides.key"), new byte[]{'P', 'K', 3, 4, 20, 0, 0, 0, 8, 0});

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        var binary = "a binary file, which JClaw cannot read names from";
        assertEquals(List.of(new Declared("DEPLOY", SECRET, "tools/deploy.ppk (the whole file)")), c.declared());
        assertEquals(List.of(new ValueFile("server.key", "removed-undeclared", List.of(), binary),
                new ValueFile("tools/client.der", "removed-undeclared", List.of(), binary),
                new ValueFile("tools/client.key", "removed-undeclared", List.of(), binary),
                new ValueFile("tools/client.p8", "removed-undeclared", List.of(), binary),
                new ValueFile("tools/deploy.ppk", "removed", List.of("DEPLOY"), null)), c.valueFiles());
        var cannot = "JClaw cannot read names from a binary file";
        assertEquals(List.of(Check.dropped("server.key", cannot), Check.dropped("tools/client.der", cannot),
                Check.dropped("tools/client.key", cannot), Check.dropped("tools/client.p8", cannot),
                Check.warning("JClaw did not read tools/slides.key for keys, since it is an archive or a database,"
                        + " which JClaw does not open: check that it holds none.")), c.checks());
        assertEquals(List.of(), c.moved());
        assertEquals(List.of("SKILL.md", "tools/run.py", "tools/slides.key"), List.copyOf(converted.files().keySet()));
        assertFalse(allText(converted).contains("PuTTY"), allText(converted));
    }

    /**
     * A file JClaw cannot decode is never published unread: one whose name says it is text is left out with a check
     * line, as an undecodable script holding a key would otherwise reach the library unscanned; another such file, an
     * archive or a database is kept, and a check says JClaw did not read it. A picture says nothing.
     */
    @Test
    void aFileJclawCannotDecodeIsLeftOutWhenItsNameSaysTextAndNamedInACheckOtherwise() throws Exception {
        var cp1252 = Charset.forName("windows-1252");
        var dir = skill("SKILL.md", HEAD);
        Files.createDirectories(dir.resolve("tools"));
        Files.write(dir.resolve("tools/notes.txt"), ("Café notes\nkey: " + STRIPE_KEY + "\n").getBytes(cp1252));
        Files.write(dir.resolve("tools/settings.py"), ("# Café\nAPI_KEY = \"" + STRIPE_KEY + "\"\n").getBytes(cp1252));
        Files.write(dir.resolve("tools/notes16.txt"), utf16le("Notes\n", false));
        Files.write(dir.resolve("tools/data.dat"), "Café,1\n".getBytes(cp1252));
        Files.write(dir.resolve("tools/bundle.zip"), new byte[]{'P', 'K', 3, 4, 20, 0, 0, 0, 8, 0});
        Files.write(dir.resolve("tools/cache.sqlite"), "SQLite format 3\0\u0010\0".getBytes(StandardCharsets.ISO_8859_1));
        Files.write(dir.resolve("tools/logo.png"), new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0, 0});

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        var why = "a file whose text is in an encoding JClaw cannot read";
        assertEquals(List.of(new LeftOut("tools/notes.txt", why), new LeftOut("tools/notes16.txt", why),
                new LeftOut("tools/settings.py", why)), c.leftOut());
        var leftOut = "%s was left out: JClaw cannot read the encoding of its text, so it could not check it for keys."
                + " Save it as UTF-8 to keep it.";
        var unread = "JClaw did not read %s for keys, since %s: check that it holds none.";
        var archive = "it is an archive or a database, which JClaw does not open";
        assertEquals(List.of(Check.warning(leftOut.formatted("tools/notes.txt")),
                Check.warning(leftOut.formatted("tools/notes16.txt")),
                Check.warning(leftOut.formatted("tools/settings.py")),
                Check.warning(unread.formatted("tools/bundle.zip", archive)),
                Check.warning(unread.formatted("tools/cache.sqlite", archive)),
                Check.warning(unread.formatted("tools/data.dat", "JClaw cannot read the encoding of its text"))), c.checks());
        assertEquals(List.of(), c.declared());
        assertEquals(List.of(), c.valueFiles());
        assertEquals(List.of("SKILL.md", "tools/bundle.zip", "tools/cache.sqlite", "tools/data.dat", "tools/logo.png"),
                List.copyOf(converted.files().keySet()));
    }

    /**
     * A file of named values is never used as it is (comment 17431): a .env, a config or settings file, wherever it
     * sits, goes to the vault even when it holds only settings the redactor never masks, and a script that reads it is
     * named. A data file that is not named so stays, and so does a config file's schema.
     */
    @Test
    void aFileOfNamedValuesGoesToTheVaultEvenWhenItHoldsOnlySettings() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "tools/.env", "API_URL=https://api.example.com\nACCOUNT_EMAIL=ops@example.com\n",
                "tools/config.json", "{\"units\": \"metric\"}",
                "settings.yaml", "region: eu-west-1\n",
                "tools/run.py", "load_dotenv('.env')\n",
                "tools/defaults.json", "{\"timeout\": 30, \"units\": \"metric\"}",
                "tools/config.schema.json", SCHEMA);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("SETTINGS_REGION", SETTING, "settings.yaml (region)"),
                new Declared("API_URL", SETTING, "tools/.env (API_URL)"),
                new Declared("ACCOUNT_EMAIL", SETTING, "tools/.env (ACCOUNT_EMAIL)"),
                new Declared("UNITS", SETTING, "tools/config.json (units)")), c.declared());
        assertEquals(List.of(new ValueFile("settings.yaml", "removed", List.of("SETTINGS_REGION"), null),
                new ValueFile("tools/.env", "removed", List.of("API_URL", "ACCOUNT_EMAIL"), null),
                new ValueFile("tools/config.json", "removed", List.of("UNITS"), null)), c.valueFiles());
        assertEquals(List.of(Check.script("tools/run.py", "tools/.env", List.of("API_URL", "ACCOUNT_EMAIL"))), c.checks());
        assertTrue(c.declaresValues(), "an agent that adds it needs each setting");
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                        + "setting SETTINGS_REGION=   # From settings.yaml (region)\n"
                        + "setting API_URL=   # From tools/.env (API_URL)\n"
                        + "setting ACCOUNT_EMAIL=   # From tools/.env (ACCOUNT_EMAIL)\n"
                        + "setting UNITS=   # From tools/config.json (units)\n```\n",
                "tools/run.py", "load_dotenv('.env')\n",
                "tools/defaults.json", "{\"timeout\": 30, \"units\": \"metric\"}",
                "tools/config.schema.json", SCHEMA), written(converted));
    }

    /** The schema of a config file, which describes its keys and holds none of its values. */
    private static final String SCHEMA = "{\"type\": \"object\", \"properties\": {\"units\": {\"type\": \"string\"}}}";

    /**
     * A JSON or YAML data file is read as values only when it holds a real value: an API spec naming the header its
     * key goes in, a file of public OAuth endpoints and a file of UI labels stay as they are, with no check line, while
     * a data file holding a key goes to the vault.
     */
    @Test
    void anApiSpecAnEndpointsFileAndUiLabelsStayAndADataFileHoldingAKeyGoesToTheVault() throws Exception {
        var spec = """
                openapi: 3.0.0
                info:
                  title: Weather API
                  version: 1.0.0
                components:
                  securitySchemes:
                    ApiKeyAuth:
                      type: apiKey
                      in: header
                      name: X-API-Key
                """;
        var oauth = "{\"auth_uri\": \"https://accounts.google.com/o/oauth2/auth\", \"token_uri\":"
                + " \"https://oauth2.googleapis.com/token\", \"scopes\": [\"https://www.googleapis.com/auth/drive.readonly\"]}";
        var labels = "{\n  \"title\": \"Sign in\",\n  \"password\": \"Password\",\n  \"submit\": \"Submit\"\n}\n";
        var dir = skill("SKILL.md", HEAD, "tools/openapi.yaml", spec, "tools/oauth.json", oauth, "tools/i18n/en.json", labels,
                "tools/stripe.json", "{\"live\": {\"secret_key\": \"" + STRIPE_KEY + "\"}, \"account_email\": \"ops@example.com\"}");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("STRIPE_LIVE", SECRET, "tools/stripe.json (live)"),
                new Declared("STRIPE_ACCOUNT_EMAIL", SETTING, "tools/stripe.json (account_email)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/stripe.json", "removed", List.of("STRIPE_LIVE", "STRIPE_ACCOUNT_EMAIL"), null)),
                c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(List.of(), c.moved());
        var written = written(converted);
        assertEquals(List.of("SKILL.md", "tools/i18n/en.json", "tools/oauth.json", "tools/openapi.yaml"),
                List.copyOf(written.keySet()));
        assertEquals(spec, written.get("tools/openapi.yaml"));
        assertEquals(oauth, written.get("tools/oauth.json"));
        assertEquals(labels, written.get("tools/i18n/en.json"));
    }

    /** The secrets block lists the secrets first and the settings after them, each in the order they were found. */
    @Test
    void secretsAreDeclaredBeforeSettings() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "credentials/config.json", "{\"stripe_api_key\": \"" + STRIPE_KEY + "\", \"billing_email\": \"billing@example.com\"}",
                "credentials/webhook-signing-secret.txt", "whsec_0123456789abcdefABCDEF0123456789\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Declared("STRIPE_API_KEY", SECRET, "credentials/config.json (stripe_api_key)"),
                new Declared("BILLING_EMAIL", SETTING, "credentials/config.json (billing_email)"),
                new Declared("WEBHOOK_SIGNING_SECRET", SECRET, "credentials/webhook-signing-secret.txt (the whole file)")),
                converted.conversion().declared(), "the record keeps the order the values were found in");
        assertEquals(HEAD + SECTION
                + "STRIPE_API_KEY=   # From credentials/config.json (stripe_api_key)\n"
                + "WEBHOOK_SIGNING_SECRET=   # From credentials/webhook-signing-secret.txt (the whole file)\n"
                + "setting BILLING_EMAIL=   # From credentials/config.json (billing_email)\n```\n",
                written(converted).get("SKILL.md"));
    }

    // ==================== keys outside credentials/ ====================

    @Test
    void aFileHoldingOnlyAKeyIsAValuesFileAndIsRemoved() throws Exception {
        var dir = skill("SKILL.md", HEAD, "github-token.txt", "ghp_0123456789abcdefghijABCDEFGHIJ0123\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Declared("GITHUB_TOKEN", SECRET, "github-token.txt (the whole file)")),
                converted.conversion().declared());
        assertEquals(List.of("SKILL.md"), List.copyOf(converted.files().keySet()));
    }

    /**
     * A file of values outside credentials/ is removed with its values declared whatever they look like: a password
     * of letters only, one holding a space or a parenthesis is still a value the redactor masks.
     */
    @Test
    void aValuesFileIsRemovedWhateverItsValuesLookLike() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "config.env", "DB_PASSWORD=correcthorsebatterystaple\n",
                "settings.json", "{\"password\": \"correcthorsebatterystaple\"}",
                ".env", "API_KEY=Abc(123)xyz789Qw\n",
                "secret.env", "SECRET=open sesame 42\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("API_KEY", SECRET, ".env (API_KEY)"),
                new Declared("DB_PASSWORD", SECRET, "config.env (DB_PASSWORD)"),
                new Declared("SECRET", SECRET, "secret.env (SECRET)"),
                new Declared("SETTINGS_PASSWORD", SECRET, "settings.json (password)")), c.declared());
        assertEquals(List.of(new ValueFile(".env", "removed", List.of("API_KEY"), null),
                new ValueFile("config.env", "removed", List.of("DB_PASSWORD"), null),
                new ValueFile("secret.env", "removed", List.of("SECRET"), null),
                new ValueFile("settings.json", "removed", List.of("SETTINGS_PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(List.of("SKILL.md"), List.copyOf(converted.files().keySet()));
    }

    /** A template of values shows the form a value takes, and a file of settings the redactor never masks is data. */
    @Test
    void aTemplateOfValuesAndAFileOfPlainSettingsStay() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                ".env.example", "DB_PASSWORD=password\nAPI_KEY=correcthorsebatterystaple\n",
                "defaults.json", "{\"timeout\": 30, \"units\": \"metric\"}");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(), c.declared());
        assertEquals(List.of(), c.valueFiles());
        // A template's example may still be a real password of plain words, so the operator is asked to look.
        assertEquals(List.of(Check.warning("tools/.env.example looks like it holds a value JClaw did not replace: check it.")),
                c.checks());
        assertEquals(Map.of("SKILL.md", HEAD,
                "tools/.env.example", "DB_PASSWORD=password\nAPI_KEY=correcthorsebatterystaple\n",
                "tools/defaults.json", "{\"timeout\": 30, \"units\": \"metric\"}"), written(converted));
    }

    /**
     * A document keeps its text with each key replaced, even when its lines read as assignments, and a line ending in a
     * colon outside a YAML or properties file is prose, not a value to declare.
     */
    @Test
    void aDocumentOrNoteHoldingAnExportLineKeepsItsTextWithTheKeyReplaced() throws Exception {
        var dir = skill("SKILL.md", HEAD + "\nSee [setup](references/setup.md) and `notes.txt`.\n",
                "references/setup.md", "# Setup\n\nexport SLACK_BOT_TOKEN=xoxb-1234567890-abcdefghij\n",
                "notes.txt", "Run:\nexport GITHUB_TOKEN=ghp_0123456789abcdefghijABCDEFGHIJ0123\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("GITHUB_TOKEN", SECRET, "references/notes.md (line 2)"),
                new Declared("SLACK_BOT_TOKEN", SECRET, "references/setup.md (line 3)")), c.declared());
        assertEquals(List.of(new ValueFile("references/notes.md", "keys-replaced", List.of("GITHUB_TOKEN"), null),
                new ValueFile("references/setup.md", "keys-replaced", List.of("SLACK_BOT_TOKEN"), null)), c.valueFiles());
        var written = written(converted);
        assertEquals("# Setup\n\nexport SLACK_BOT_TOKEN=$SLACK_BOT_TOKEN\n", written.get("references/setup.md"));
        assertEquals("Run:\nexport GITHUB_TOKEN=$GITHUB_TOKEN\n", written.get("references/notes.md"));
        assertTrue(written.get("SKILL.md").startsWith(HEAD + "\nSee [setup](references/setup.md) and `references/notes.md`.\n"),
                written.get("SKILL.md"));
    }

    /** Only YAML and properties files take {@code NAME: value} lines, so a note of labeled lines is read as a note. */
    @Test
    void aPropertiesFileOfColonLinesIsAValuesFile() throws Exception {
        var dir = skill("SKILL.md", HEAD, "service.properties", "db.password: correcthorsebatterystaple\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Declared("DB_PASSWORD", SECRET, "service.properties (db.password)")),
                converted.conversion().declared());
        assertEquals(List.of("SKILL.md"), List.copyOf(converted.files().keySet()));
    }

    /** JClaw reads a text file for keys up to 2 MB; a larger one is kept, and the operator is told it went unread. */
    @Test
    void aTextFileTooLargeToReadForKeysIsKeptAndNamedInACheckAndOneAtTheLimitIsRead() throws Exception {
        var limit = 2 * 1024 * 1024;
        var dir = skill("SKILL.md", HEAD, "at-limit.csv", "x,y\n".repeat(limit / 4),
                "over-limit.csv", "x,y\n".repeat(limit / 4) + "z");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(Check.warning("JClaw did not read tools/over-limit.csv for keys, since it is larger"
                + " than 2 MB: check that it holds none.")), converted.conversion().checks());
        assertEquals(List.of("SKILL.md", "tools/at-limit.csv", "tools/over-limit.csv"),
                List.copyOf(converted.files().keySet()));
    }

    /**
     * A file of named values or a key file is never published unread, however large: one over the 2 MB JClaw reads is
     * dropped with its check line wherever it sits, tools/ included, a PEM file and a key store among them, since a
     * PEM may end in a private key after its certificates and a .p12 nearly always holds one, and one at the limit is
     * read. A data file as large, or an INI file not named
     * for values, is still kept, with a check that it went unread.
     */
    @Test
    void aNamedValuesOrKeyFileOverTheReadLimitIsDroppedWhereverItSitsAndADataFileAsLargeIsKept() throws Exception {
        var limit = 2 * 1024 * 1024;
        var dir = skill("SKILL.md", HEAD,
                "config.json", "{\"a\": \"" + "b".repeat(limit) + "\"}",
                "password.txt", "p".repeat(limit + 1),
                "tools/.env", "API_TOKEN=" + "b".repeat(limit),
                "tools/at-limit.env", "API_KEY=" + "c".repeat(limit - 9) + "\n",
                "tools/ca-bundle.pem", "-----BEGIN CERTIFICATE-----\n" + "M".repeat(limit) + "\n",
                "tools/client.p12", "M".repeat(limit + 1),
                "tools/data.json", "{\"a\": \"" + "b".repeat(limit) + "\"}",
                "tools/deploy.key", "k".repeat(limit + 1),
                "tools/lookup.ini", "[a]\nb = " + "c".repeat(limit) + "\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        var tooLarge = "too large to read";
        assertEquals(List.of(new Declared("API_KEY", SECRET, "tools/at-limit.env (API_KEY)")), c.declared());
        assertEquals(List.of(new ValueFile("config.json", "removed-undeclared", List.of(), tooLarge),
                new ValueFile("password.txt", "removed-undeclared", List.of(), tooLarge),
                new ValueFile("tools/.env", "removed-undeclared", List.of(), tooLarge),
                new ValueFile("tools/at-limit.env", "removed", List.of("API_KEY"), null),
                new ValueFile("tools/ca-bundle.pem", "removed-undeclared", List.of(), tooLarge),
                new ValueFile("tools/client.p12", "removed-undeclared", List.of(), tooLarge),
                new ValueFile("tools/deploy.key", "removed-undeclared", List.of(), tooLarge)), c.valueFiles());
        var dropped = "JClaw does not read a file this large";
        assertEquals(List.of(Check.dropped("config.json", dropped), Check.dropped("password.txt", dropped),
                Check.dropped("tools/.env", dropped), Check.dropped("tools/ca-bundle.pem", dropped),
                Check.dropped("tools/client.p12", dropped), Check.dropped("tools/deploy.key", dropped),
                Check.warning("JClaw did not read tools/data.json for keys, since it is larger than 2 MB: check that it"
                        + " holds none."),
                Check.warning("JClaw did not read tools/lookup.ini for keys, since it is larger than 2 MB: check that it"
                        + " holds none.")), c.checks());
        assertEquals(List.of("SKILL.md", "tools/data.json", "tools/lookup.ini"), List.copyOf(converted.files().keySet()));
    }

    /**
     * A text file named for a credential is a values file wherever it sits, whatever its value looks like, and so are
     * the files a tool keeps its sign-in in (.netrc, .pgpass, .git-credentials, .pypirc, an AWS credentials file): a
     * password of letters and digits the redactor leaves alone never reaches the library, and a script reading one is
     * named. The names comment 17482 lists are each here: password.txt, credentials.txt, secrets.txt, tools/secrets,
     * tools/token, a passwd file and api_key.
     */
    @Test
    void aFileNamedForACredentialGoesToTheVaultWhereverItSitsWhateverItHolds() throws Exception {
        var password = "Tr0ub4dor3xyz";
        var dir = skill("SKILL.md", HEAD,
                ".git-credentials", "https://bot:" + password + "@github.com\n",
                ".netrc", "machine api.example.com\n  login bot\n  password " + password + "\n",
                "aws/credentials", "[default]\naws_access_key_id = AKIAQ3EGRT5HXZ7KLM2P\nregion = eu-west-1\n",
                "credentials.txt", "user: bot\npass: " + password + "\n",
                "password.txt", password + "\n",
                "secrets.txt", "DB_PASSWORD=" + password + "\nDB_USER=bot\n",
                "tools/.pgpass", "db.example.com:5432:app:bot:" + password + "\n",
                "tools/.pypirc", "[distutils]\nindex-servers =\n    pypi\n[pypi]\nusername = bot\npassword = " + password + "\n",
                "tools/api_key", password + "\n",
                "tools/passwd", password + "\n",
                "tools/run.py", "open(HERE / 'password.txt').read()\n",
                "tools/secrets", password + "\n",
                "tools/token", password + "\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("GIT_CREDENTIALS", SECRET, ".git-credentials (the whole file)"),
                new Declared("NETRC", SECRET, ".netrc (the whole file)"),
                new Declared("AWS_ACCESS_KEY_ID", SECRET, "aws/credentials (default.aws_access_key_id)"),
                new Declared("REGION", SETTING, "aws/credentials (default.region)"),
                new Declared("SKILL_USER", SETTING, "credentials.txt (user)"),
                new Declared("PASS", SECRET, "credentials.txt (pass)"),
                new Declared("PASSWORD", SECRET, "password.txt (the whole file)"),
                new Declared("DB_PASSWORD", SECRET, "secrets.txt (DB_PASSWORD)"),
                new Declared("DB_USER", SETTING, "secrets.txt (DB_USER)"),
                new Declared("PGPASS", SECRET, "tools/.pgpass (the whole file)"),
                new Declared("PYPIRC", SECRET, "tools/.pypirc (the whole file)"),
                new Declared("API_KEY", SECRET, "tools/api_key (the whole file)"),
                new Declared("PASSWD", SECRET, "tools/passwd (the whole file)"),
                new Declared("SECRETS", SECRET, "tools/secrets (the whole file)"),
                new Declared("TOKEN", SECRET, "tools/token (the whole file)")), c.declared());
        assertEquals(List.of(new ValueFile(".git-credentials", "removed", List.of("GIT_CREDENTIALS"), null),
                new ValueFile(".netrc", "removed", List.of("NETRC"), null),
                new ValueFile("aws/credentials", "removed", List.of("AWS_ACCESS_KEY_ID", "REGION"), null),
                new ValueFile("credentials.txt", "removed", List.of("SKILL_USER", "PASS"), null),
                new ValueFile("password.txt", "removed", List.of("PASSWORD"), null),
                new ValueFile("secrets.txt", "removed", List.of("DB_PASSWORD", "DB_USER"), null),
                new ValueFile("tools/.pgpass", "removed", List.of("PGPASS"), null),
                new ValueFile("tools/.pypirc", "removed", List.of("PYPIRC"), null),
                new ValueFile("tools/api_key", "removed", List.of("API_KEY"), null),
                new ValueFile("tools/passwd", "removed", List.of("PASSWD"), null),
                new ValueFile("tools/secrets", "removed", List.of("SECRETS"), null),
                new ValueFile("tools/token", "removed", List.of("TOKEN"), null)), c.valueFiles());
        assertEquals(List.of(Check.script("tools/run.py", "password.txt", List.of("PASSWORD"))), c.checks());
        assertEquals(List.of(), c.moved());
        assertEquals(List.of("SKILL.md", "tools/run.py"), List.copyOf(converted.files().keySet()));
        assertFalse(allText(converted).contains(password), allText(converted));
        assertEquals(List.of("GIT_CREDENTIALS", "NETRC", "AWS_ACCESS_KEY_ID", "PASS", "PASSWORD", "DB_PASSWORD", "PGPASS",
                "PYPIRC", "API_KEY", "PASSWD", "SECRETS", "TOKEN"),
                SkillSecrets.declaredIn(written(converted).get("SKILL.md")).stream().map(SkillSecrets.Declared::name).toList());
        assertEquals(List.of("REGION", "SKILL_USER", "DB_USER"),
                SkillSecrets.settingsIn(written(converted).get("SKILL.md")).stream().map(d -> d.name()).toList());
    }

    /**
     * Only a credential's own names make a file a values file by its name: AUTHORS, a tokenizer, a design system's
     * tokens, a document about passwords, a script that fetches a token and a template of one all stay.
     */
    @Test
    void aFileWhoseNameOnlyResemblesACredentialsStays() throws Exception {
        var tokens = "{\"color\": {\"primary\": \"#0af\"}, \"spacing\": {\"sm\": \"4px\"}}";
        var dir = skill("SKILL.md", HEAD,
                "AUTHORS", "Ada Lovelace\n",
                "references/passwords.md", "Rotate passwords monthly.\n",
                "tools/get_token.py", "print(fetch())\n",
                "tools/password.example.txt", "changeme\n",
                "tools/tokenizer.json", "{\"model\": {\"vocab\": {\"a\": 0}}}",
                "tools/tokens.json", tokens);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(), c.declared());
        assertEquals(List.of(), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD,
                "references/AUTHORS.md", "Ada Lovelace\n",
                "references/passwords.md", "Rotate passwords monthly.\n",
                "tools/get_token.py", "print(fetch())\n",
                "tools/password.example.txt", "changeme\n",
                "tools/tokenizer.json", "{\"model\": {\"vocab\": {\"a\": 0}}}",
                "tools/tokens.json", tokens), written(converted));
    }

    /**
     * A key that is itself a value, as a token used as a JSON key or an INI section is, never becomes a name or an
     * origin: its file is one whole-file value. A key that only holds a digit, as oauth2_scope does, still splits.
     */
    @Test
    void aKeyThatIsItselfAValueMakesItsFileOneWholeFileValue() throws Exception {
        var token = "ghp_0123456789abcdefghijABCDEFGHIJ0123";
        var dir = skill("SKILL.md", HEAD,
                "credentials/bots.env", token + "=ci-bot\nREGION=eu\n",
                "credentials/hosts.ini", "[" + token + "]\nuser = bot\n",
                "credentials/keys.yaml", STRIPE_KEY + ": live\nmode: test\n",
                "credentials/scopes.json", "{\"oauth2_scope\": \"read\", \"api_key\": \"" + STRIPE_KEY + "\"}",
                "credentials/tokens.json", "{\"" + token + "\": \"ci-bot\", \"region\": \"eu\"}");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("BOTS", SECRET, "credentials/bots.env (the whole file)"),
                new Declared("HOSTS", SECRET, "credentials/hosts.ini (the whole file)"),
                new Declared("KEYS", SECRET, "credentials/keys.yaml (the whole file)"),
                new Declared("SCOPES_OAUTH2_SCOPE", SECRET, "credentials/scopes.json (oauth2_scope)"),
                new Declared("SCOPES_API_KEY", SECRET, "credentials/scopes.json (api_key)"),
                new Declared("TOKENS", SECRET, "credentials/tokens.json (the whole file)")), c.declared());
        assertEquals(HEAD + SECTION
                + "BOTS=   # From credentials/bots.env (the whole file)\n"
                + "HOSTS=   # From credentials/hosts.ini (the whole file)\n"
                + "KEYS=   # From credentials/keys.yaml (the whole file)\n"
                + "SCOPES_OAUTH2_SCOPE=   # From credentials/scopes.json (oauth2_scope)\n"
                + "SCOPES_API_KEY=   # From credentials/scopes.json (api_key)\n"
                + "TOKENS=   # From credentials/tokens.json (the whole file)\n```\n", written(converted).get("SKILL.md"));
        assertEquals(List.of("SKILL.md"), List.copyOf(converted.files().keySet()));
        var record = (c + allText(converted)).toUpperCase(Locale.ROOT);
        assertFalse(record.contains("0123456789ABCDEFGHIJ"), record);
        assertFalse(record.contains("51HXQK2EZVKYLO2C0ABCDEFGH"), record);
    }

    /**
     * A values file whose own name is a value, as a token or a UUID used as a file's name is, names nothing: its whole
     * value is named as a key found in place beside such a name is, by its shape or else SECRET, numbered when another
     * value holds that name; its keys take no prefix from it; and SKILL.md and the record give it as its folder and
     * the redactor's mask, a script that reads it and a file that cannot be read alike. A run of letters and digits one
     * short of a key's still names its file.
     */
    @Test
    void aValuesFileNamedByAValueGivesNoPartOfItsNameToSkillMdOrTheRecord() throws Exception {
        var nameToken = "ghp_" + "Zq8RtY2uVw4xKp6sLm0nBc3dFg5hJk7aQe1W";
        var valueToken = "ghp_" + "Mn4bV7cX1zLk9jH3gF6dS2aP8oI5uY0tR4eW";
        var uuid = "3f2c8a1e-9b4d-4e7a-8c6f-1d2e3f4a5b6c";
        var binaryUuid = "9e8d7c6b-5a4f-4e3d-8c2b-1a0f9e8d7c6b";
        var keyRun = "a1b2c3d4e5f6g7h8i9j0";
        var nameRun = "k1l2m3n4o5p6q7r8s9t";
        var dir = skill("SKILL.md", HEAD,
                "credentials/" + uuid + ".txt", "changeme\n",
                "credentials/" + binaryUuid + ".bin", "\u0000\u0001\u0002",
                "credentials/" + keyRun + ".txt", "Xk9mP2vL7qRt\n",
                "credentials/" + nameToken + ".txt", valueToken + "\n",
                "credentials/" + nameRun + ".txt", "Wr4nB8cT1zQy\n",
                "credentials/" + STRIPE_KEY + ".json", "{\"api_key\": \"Qw3rTy7uIo9pAs2dFg4hJk6l\", \"region\": \"eu\"}",
                "tools/fetch.py", "print(open('" + keyRun + ".txt').read())\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        var masked = "credentials/[redacted]";
        assertEquals(List.of(new Declared("SECRET", SECRET, masked + " (the whole file)"),
                new Declared("SECRET_2", SECRET, masked + " (the whole file)"),
                new Declared("GITHUB_TOKEN", SECRET, masked + " (the whole file)"),
                new Declared("K1L2M3N4O5P6Q7R8S9T", SECRET, "credentials/" + nameRun + ".txt (the whole file)"),
                new Declared("API_KEY", SECRET, masked + " (api_key)"),
                new Declared("REGION", SETTING, masked + " (region)")), c.declared());
        assertEquals(List.of(new ValueFile(masked, "removed", List.of("SECRET"), null),
                new ValueFile(masked, "removed-undeclared", List.of(), "a binary file, which JClaw cannot read names from"),
                new ValueFile(masked, "removed", List.of("SECRET_2"), null),
                new ValueFile(masked, "removed", List.of("GITHUB_TOKEN"), null),
                new ValueFile("credentials/" + nameRun + ".txt", "removed", List.of("K1L2M3N4O5P6Q7R8S9T"), null),
                new ValueFile(masked, "removed", List.of("API_KEY", "REGION"), null)), c.valueFiles());
        assertEquals(List.of(Check.script("tools/fetch.py", masked, List.of("SECRET_2")),
                Check.dropped(masked, "JClaw cannot read names from a binary file")), c.checks());
        var skillMd = HEAD + SECTION
                + "SECRET=   # From credentials/[redacted] (the whole file)\n"
                + "SECRET_2=   # From credentials/[redacted] (the whole file)\n"
                + "GITHUB_TOKEN=   # From credentials/[redacted] (the whole file)\n"
                + "K1L2M3N4O5P6Q7R8S9T=   # From credentials/" + nameRun + ".txt (the whole file)\n"
                + "API_KEY=   # From credentials/[redacted] (api_key)\n"
                + "setting REGION=   # From credentials/[redacted] (region)\n```\n";
        assertEquals(Map.of("SKILL.md", skillMd, "tools/fetch.py", "print(open('" + keyRun + ".txt').read())\n"),
                written(converted));
        var shown = (GsonHolder.GSON.toJson(c) + skillMd).toUpperCase(Locale.ROOT);
        for (var part : List.of("ZQ8RTY2UVW4XKP6SLM0NBC3DFG5HJK7AQE1W", "3F2C8A1E", "9E8D7C6B", keyRun.toUpperCase(Locale.ROOT),
                "51HXQK2EZVKYLO2C0ABCDEFGH")) {
            assertFalse(shown.contains(part), part + " in " + shown);
        }
    }

    /**
     * The name a whole file named by a value takes is its own: a placeholder declared under it earlier, which no value
     * fills, does not take that file's value, nor does a placeholder found later take the name it was given.
     */
    @Test
    void aWholeFileNamedByAValueSharesItsNameWithNoOtherFilesPlaceholder() throws Exception {
        var uuid = "3f2c8a1e-9b4d-4e7a-8c6f-1d2e3f4a5b6c";
        var nameToken = "ghp_" + "Zq8RtY2uVw4xKp6sLm0nBc3dFg5hJk7aQe1W";
        var valueToken = "ghp_" + "Mn4bV7cX1zLk9jH3gF6dS2aP8oI5uY0tR4eW";
        var dir = skill("SKILL.md", HEAD,
                "credentials/.env", "SECRET=changeme\n",
                "credentials/" + uuid + ".txt", "Xk9mP2vL7qRt\n",
                "credentials/" + nameToken + ".txt", valueToken + "\n",
                "prod.env", "GITHUB_TOKEN=your-token-here\n");

        var c = SkillVaultConverter.convert(dir).conversion();

        var masked = "credentials/[redacted]";
        assertEquals(List.of(new Declared("SECRET", SECRET, "credentials/.env (SECRET)"),
                new Declared("SECRET_2", SECRET, masked + " (the whole file)"),
                new Declared("GITHUB_TOKEN", SECRET, masked + " (the whole file)"),
                new Declared("GITHUB_TOKEN_2", SECRET, "prod.env (GITHUB_TOKEN)")), c.declared());
        assertEquals(List.of(new ValueFile("credentials/.env", "removed", List.of("SECRET"), null),
                new ValueFile(masked, "removed", List.of("SECRET_2"), null),
                new ValueFile(masked, "removed", List.of("GITHUB_TOKEN"), null),
                new ValueFile("prod.env", "removed", List.of("GITHUB_TOKEN_2"), null)), c.valueFiles());
    }

    /**
     * A whole file named by a value never takes a name SKILL.md already declares, since that declaration is another
     * value's, while its keys do, as any file's keys do; a file of them holding nothing, and one outside credentials/,
     * are shown masked too.
     */
    @Test
    void aWholeFileNamedByAValueTakesNoNameSkillMdAlreadyDeclares() throws Exception {
        var uuid = "3f2c8a1e-9b4d-4e7a-8c6f-1d2e3f4a5b6c";
        var emptyUuid = "7a6b5c4d-3e2f-4a1b-9c8d-7e6f5a4b3c2d";
        var envUuid = "5d4c3b2a-1f0e-4d9c-8b7a-6f5e4d3c2b1a";
        var nameToken = "ghp_" + "Zq8RtY2uVw4xKp6sLm0nBc3dFg5hJk7aQe1W";
        var declared = HEAD + SECTION + "SECRET=   # the webhook's signing secret\nAPI_KEY=   # the API key\n```\n";
        var dir = skill("SKILL.md", declared,
                "credentials/" + uuid + ".txt", "Xk9mP2vL7qRt\n",
                "credentials/" + emptyUuid + ".txt", "\n",
                "credentials/" + nameToken + ".json", "{\"api_key\": \"Qw3rTy7uIo9pAs2dFg4hJk6l\"}",
                envUuid + ".env", "DB_PASSWORD=Xr7mK2pQ9vLt\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        var masked = "credentials/[redacted]";
        assertEquals(List.of(new Declared("SECRET_2", SECRET, masked + " (the whole file)"),
                new Declared("DB_PASSWORD", SECRET, "[redacted] (DB_PASSWORD)")), c.declared());
        assertEquals(List.of(new ValueFile(masked, "removed", List.of("SECRET_2"), null),
                new ValueFile(masked, "removed-undeclared", List.of(), "it holds no value"),
                new ValueFile(masked, "removed-already-declared", List.of("API_KEY"), null),
                new ValueFile("[redacted]", "removed", List.of("DB_PASSWORD"), null)), c.valueFiles());
        var skillMd = HEAD + SECTION + "SECRET=   # the webhook's signing secret\nAPI_KEY=   # the API key\n"
                + "SECRET_2=   # From credentials/[redacted] (the whole file)\n"
                + "DB_PASSWORD=   # From [redacted] (DB_PASSWORD)\n```\n";
        assertEquals(Map.of("SKILL.md", skillMd), written(converted));
        var shown = (GsonHolder.GSON.toJson(c) + skillMd).toUpperCase(Locale.ROOT);
        for (var part : List.of("3F2C8A1E", "7A6B5C4D", "5D4C3B2A", "ZQ8RTY2UVW4XKP6SLM0NBC3DFG5HJK7AQE1W")) {
            assertFalse(shown.contains(part), part + " in " + shown);
        }
    }

    /**
     * A key a script holds, found in place under the name a whole file named by a value took, is numbered apart from
     * it even when that file held only a placeholder: each declaration is filled with its own value.
     */
    @Test
    void aKeyFoundInPlaceUnderTheNameOfAWholeFileNamedByAValueIsNumberedApart() throws Exception {
        var uuid = "3f2c8a1e-9b4d-4e7a-8c6f-1d2e3f4a5b6c";
        var dir = skill("SKILL.md", HEAD,
                "credentials/" + uuid + ".txt", "changeme\n",
                "tools/run.sh", "#!/bin/sh\nexport SECRET=\"Zx8cV2bN5mQw3eRt7yUi\"\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        var masked = "credentials/[redacted]";
        assertEquals(List.of(new Declared("SECRET", SECRET, masked + " (the whole file)"),
                new Declared("SECRET_2", SECRET, "tools/run.sh (line 2)")), c.declared());
        assertEquals(List.of(new ValueFile(masked, "removed", List.of("SECRET"), null),
                new ValueFile("tools/run.sh", "keys-replaced", List.of("SECRET_2"), null)), c.valueFiles());
        assertEquals("#!/bin/sh\nexport SECRET=\"$SECRET_2\"\n", written(converted).get("tools/run.sh"));
    }

    /**
     * SKILL.md's own words that name a removed values file whose name is a value show it masked, with or without its
     * extension, as the declarations' origins do; a file whose name is not a value keeps its name.
     */
    @Test
    void skillMdsOwnWordsNamingAValuesFileNamedByAValueShowItMasked() throws Exception {
        var uuid = "3f2c8a1e-9b4d-4e7a-8c6f-1d2e3f4a5b6c";
        var prose = "Read credentials/%s.txt for the key; the file %s holds it. credentials/db.txt holds the other.\n";
        var dir = skill("SKILL.md", HEAD + prose.formatted(uuid, uuid),
                "credentials/" + uuid + ".txt", "Xk9mP2vL7qRt\n",
                "credentials/db.txt", "Qw3rTy7uIo9p\n");

        var converted = SkillVaultConverter.convert(dir);

        var skillMd = HEAD + "Read credentials/[redacted] for the key; the file [redacted] holds it."
                + " credentials/db.txt holds the other.\n" + SECTION
                + "SECRET=   # From credentials/[redacted] (the whole file)\n"
                + "setting DB=   # From credentials/db.txt (the whole file)\n```\n";
        assertEquals(skillMd, written(converted).get("SKILL.md"));
    }

    /**
     * A value numbered under a name with no room left for its number keeps the number and loses the name's end, so a
     * name of 64 characters takes a third value, and one of 62 an eleventh: when the number did not fit, every number
     * gave the same fallback name and the conversion never returned.
     */
    @Test
    void aNameWithNoRoomForItsNumberIsCutSoEachValueGetsItsOwnName() {
        var full = "A".repeat(55) + "_PASSWORD";
        var roomFor9 = "B".repeat(53) + "_PASSWORD";

        assertEquals(List.of(full, full.substring(0, 62) + "_2"), namesOfDifferentValuesUnder(full, 2));
        assertEquals(List.of(full, full.substring(0, 62) + "_2", full.substring(0, 62) + "_3"),
                namesOfDifferentValuesUnder(full, 3));
        var fitting = Stream.concat(Stream.of(roomFor9),
                IntStream.rangeClosed(2, 9).mapToObj(n -> roomFor9 + "_" + n)).toList();
        var tenth = roomFor9.substring(0, 61) + "_10";
        assertEquals(Stream.concat(fitting.stream(), Stream.of(tenth)).toList(),
                namesOfDifferentValuesUnder(roomFor9, 10));
        assertEquals(Stream.concat(fitting.stream(),
                Stream.of(tenth, roomFor9.substring(0, 61) + "_11")).toList(),
                namesOfDifferentValuesUnder(roomFor9, 11));
    }

    /** The names declared for {@code count} different values of {@code key}, one values file each; fails, not hangs. */
    private List<String> namesOfDifferentValuesUnder(String key, int count) {
        var files = IntStream.rangeClosed(1, count).boxed()
                .flatMap(n -> Stream.of("credentials/v%02d.env".formatted(n), key + "=Tr0ub4dor3x" + n + "q\n"));
        var pathsAndTexts = Stream.concat(Stream.of("SKILL.md", HEAD), files)
                .toArray(String[]::new);
        var c = Assertions.assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> conversionOf(pathsAndTexts));
        return c.declared().stream().map(Declared::name).toList();
    }

    /** The conversion of a fresh skill folder holding {@code pathsAndTexts}, for a test that converts two. */
    private SkillVaultConverter.Conversion conversionOf(String... pathsAndTexts) throws Exception {
        SkillPromotionService.deleteRecursive(root.resolve("probe"));
        return SkillVaultConverter.convert(skill(pathsAndTexts)).conversion();
    }

    /**
     * A whole file named by a value shares its name with the same value, whether another file declared it before or
     * declares it after, so one key is asked for once.
     */
    @Test
    void aWholeFileNamedByAValueSharesItsNameWithTheSameValueReadBeforeOrAfterIt() throws Exception {
        var nameToken = "ghp_" + "Zq8RtY2uVw4xKp6sLm0nBc3dFg5hJk7aQe1W";
        var valueToken = "ghp_" + "Mn4bV7cX1zLk9jH3gF6dS2aP8oI5uY0tR4eW";
        var masked = "credentials/[redacted]";

        var after = conversionOf("SKILL.md", HEAD,
                "credentials/" + nameToken + ".txt", valueToken + "\n",
                "prod.env", "GITHUB_TOKEN=" + valueToken + "\n");
        assertEquals(List.of(new Declared("GITHUB_TOKEN", SECRET, masked + " (the whole file)")), after.declared());
        assertEquals(List.of(new ValueFile(masked, "removed", List.of("GITHUB_TOKEN"), null),
                new ValueFile("prod.env", "removed", List.of("GITHUB_TOKEN"), null)), after.valueFiles());

        var before = conversionOf("SKILL.md", HEAD,
                "credentials/.env", "GITHUB_TOKEN=" + valueToken + "\n",
                "credentials/" + nameToken + ".txt", valueToken + "\n");
        assertEquals(List.of(new Declared("GITHUB_TOKEN", SECRET, "credentials/.env (GITHUB_TOKEN)")), before.declared());
        assertEquals(List.of(new ValueFile("credentials/.env", "removed", List.of("GITHUB_TOKEN"), null),
                new ValueFile(masked, "removed", List.of("GITHUB_TOKEN"), null)), before.valueFiles());
    }

    /**
     * A placeholder in a whole file named by a value is still that file's own, so another file's identical placeholder
     * under the name it takes is numbered apart from it, whichever of the two is read first.
     */
    @Test
    void aPlaceholderInAWholeFileNamedByAValueIsNumberedApartFromTheSamePlaceholderInEitherOrder() throws Exception {
        var uuid = "3f2c8a1e-9b4d-4e7a-8c6f-1d2e3f4a5b6c";
        var masked = "credentials/[redacted]";

        var fileFirst = conversionOf("SKILL.md", HEAD,
                "credentials/" + uuid + ".txt", "changeme\n",
                "prod.env", "SECRET=changeme\n");
        assertEquals(List.of(new Declared("SECRET", SECRET, masked + " (the whole file)"),
                new Declared("SECRET_2", SECRET, "prod.env (SECRET)")), fileFirst.declared());
        assertEquals(List.of(new ValueFile(masked, "removed", List.of("SECRET"), null),
                new ValueFile("prod.env", "removed", List.of("SECRET_2"), null)), fileFirst.valueFiles());

        var placeholderFirst = conversionOf("SKILL.md", HEAD,
                "credentials/.env", "SECRET=changeme\n",
                "credentials/" + uuid + ".txt", "changeme\n");
        assertEquals(List.of(new Declared("SECRET", SECRET, "credentials/.env (SECRET)"),
                new Declared("SECRET_2", SECRET, masked + " (the whole file)")), placeholderFirst.declared());
        assertEquals(List.of(new ValueFile("credentials/.env", "removed", List.of("SECRET"), null),
                new ValueFile(masked, "removed", List.of("SECRET_2"), null)), placeholderFirst.valueFiles());
    }

    /**
     * A webhook's address is the credential, so one beside a webhook's name is a value whatever its token looks like,
     * and so is an address beside a name ending in a credential's word; an endpoint such as token_uri and a
     * placeholder address are not (comment 17471).
     */
    @Test
    void aWebhookAddressIsAValueAndAnEndpointOrAPlaceholderIsNot() throws Exception {
        var hook = "https://hooks.slack.com/services/" + "T0AB12CD3/B0EF45GH6/abcdefghijklmnopqrstuvwx";
        var dir = skill("SKILL.md", HEAD,
                "references/example.md", "SLACK_WEBHOOK_URL=https://hooks.slack.com/services/YOUR/WEBHOOK/URL\n",
                "references/legacy.md", "slack_token: https://hooks.slack.com/services/" + "T0AB12CD3/B0EF45GH6/zyxwvutsrqponmlkjihgfedc\n",
                "references/oauth.md", "token_uri: https://oauth2.googleapis.com/token\n",
                "references/setup.md", "Post with SLACK_WEBHOOK_URL=https://hooks.slack.com/services/T0AB12CD3/B0EF45GH6/"
                        + "qrstuvwxyzabcdefghijklmn and wait.\n",
                "tools/notify.json", "{\"webhook_url\": \"" + hook + "\", \"channel\": \"ops\"}");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("NOTIFY_WEBHOOK_URL", SECRET, "tools/notify.json (webhook_url)"),
                new Declared("NOTIFY_CHANNEL", SETTING, "tools/notify.json (channel)"),
                new Declared("SLACK_TOKEN", SECRET, "references/legacy.md (line 1)"),
                new Declared("SLACK_WEBHOOK_URL", SECRET, "references/setup.md (line 1)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/notify.json", "removed", List.of("NOTIFY_WEBHOOK_URL", "NOTIFY_CHANNEL"), null),
                new ValueFile("references/legacy.md", "keys-replaced", List.of("SLACK_TOKEN"), null),
                new ValueFile("references/setup.md", "keys-replaced", List.of("SLACK_WEBHOOK_URL"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        var written = written(converted);
        assertEquals(List.of("SKILL.md", "references/example.md", "references/legacy.md", "references/oauth.md",
                "references/setup.md"), List.copyOf(written.keySet()));
        assertEquals("SLACK_WEBHOOK_URL=https://hooks.slack.com/services/YOUR/WEBHOOK/URL\n", written.get("references/example.md"));
        assertEquals("slack_token: $SLACK_TOKEN\n", written.get("references/legacy.md"));
        assertEquals("token_uri: https://oauth2.googleapis.com/token\n", written.get("references/oauth.md"));
        assertEquals("Post with SLACK_WEBHOOK_URL=$SLACK_WEBHOOK_URL and wait.\n", written.get("references/setup.md"));
    }

    /**
     * A flat JSON or YAML file, whatever its name, is a values file when a value sits beside a name ending in a
     * credential's word, a password of plain words included; a label repeating its own name, a password policy's hint
     * and a flat list of endpoints stay. A value starting with a bracket is a value unless it parses as structure.
     */
    @Test
    void aFlatFileHoldingAPasswordBesideItsNameIsAValuesFileAndLabelsPoliciesAndEndpointsStay() throws Exception {
        var labels = "{\n  \"title\": \"Sign in\",\n  \"password\": \"Password\",\n  \"submit\": \"Submit\"\n}\n";
        var policy = "{\"password_min_length\": 12, \"password_hint\": \"Use a passphrase\"}";
        var endpoints = "{\"token_uri\": \"https://oauth2.googleapis.com/token\","
                + " \"auth_uri\": \"https://accounts.google.com/o/oauth2/auth\"}";
        var dir = skill("SKILL.md", HEAD,
                "references/note.md", "password: [Tr0ub4dor\n",
                "tools/account.json", "{\"user\": \"bob\", \"password\": \"correct horse battery\"}",
                "tools/endpoints.json", endpoints,
                "tools/i18n/en.json", labels,
                "tools/login.yaml", "login: bob\npassword: correcthorsebattery\n",
                "tools/policy.json", policy);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("ACCOUNT_USER", SETTING, "tools/account.json (user)"),
                new Declared("ACCOUNT_PASSWORD", SECRET, "tools/account.json (password)"),
                new Declared("LOGIN", SETTING, "tools/login.yaml (login)"),
                new Declared("LOGIN_PASSWORD", SECRET, "tools/login.yaml (password)"),
                new Declared("PASSWORD", SECRET, "references/note.md (line 1)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/account.json", "removed", List.of("ACCOUNT_USER", "ACCOUNT_PASSWORD"), null),
                new ValueFile("tools/login.yaml", "removed", List.of("LOGIN", "LOGIN_PASSWORD"), null),
                new ValueFile("references/note.md", "keys-replaced", List.of("PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", written(converted).get("SKILL.md"),
                "references/note.md", "password: $PASSWORD\n",
                "tools/endpoints.json", endpoints,
                "tools/i18n/en.json", labels,
                "tools/policy.json", policy), written(converted));
        assertFalse(allText(converted).contains("horse"), allText(converted));
    }

    /**
     * An address beside a webhook's name is the credential only when it carries a token, as a webhook's path does with
     * a run of 8 or more letters and digits mixing both: a docs link after "webhook:", an API endpoint a script builds
     * a webhook call from, and a data file's help link stay, and so do a run of 7 and a run of 8 letters or 8 digits.
     */
    @Test
    void anAddressBesideAWebhooksNameIsAValueOnlyWhenItCarriesAToken() throws Exception {
        var setup = """
                Create an incoming webhook: https://api.slack.com/messaging/webhooks
                See the Discord webhook https://discord.com/developers/docs/resources/webhook for details.
                """;
        var kept = """
                SHORT_WEBHOOK=https://contoso.webhook.office.com/hooks/a1b2c3d/IncomingWebhook
                LETTERS_WEBHOOK=https://contoso.webhook.office.com/hooks/abcdefgh/IncomingWebhook
                DIGITS_WEBHOOK=https://contoso.webhook.office.com/hooks/12345678/IncomingWebhook
                """;
        var hooks = "TEAMS_WEBHOOK=https://contoso.webhook.office.com/hooks/a1b2c3d4/IncomingWebhook\n" + kept;
        var bot = """
                TOKEN = os.environ["TELEGRAM_BOT_TOKEN"]
                SET_WEBHOOK = "https://api.telegram.org/bot" + TOKEN + "/setWebhook"
                """;
        var slack = "{\"webhook_help\": \"https://api.slack.com/messaging/webhooks\", \"channels\": {\"ops\": \"alerts\"}}";
        var post = "import json\nconfig = json.load(open(HERE / 'slack.json'))\n";
        var dir = skill("SKILL.md", HEAD, "references/hooks.md", hooks, "references/setup.md", setup,
                "tools/bot.py", bot, "tools/post.py", post, "tools/slack.json", slack);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("TEAMS_WEBHOOK", SECRET, "references/hooks.md (line 1)")), c.declared());
        assertEquals(List.of(new ValueFile("references/hooks.md", "keys-replaced", List.of("TEAMS_WEBHOOK"), null)),
                c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", written(converted).get("SKILL.md"),
                "references/hooks.md", "TEAMS_WEBHOOK=$TEAMS_WEBHOOK\n" + kept,
                "references/setup.md", setup, "tools/bot.py", bot, "tools/post.py", post, "tools/slack.json", slack),
                written(converted));
    }

    /**
     * A file is named for a credential only by its whole name or its last word: one whose name starts with or holds
     * such a word, as token-limits.txt, api_key_setup.txt, token_prices.csv and password_reset_email.txt do, stays,
     * and so do a word that is a credential's only as the whole name (second_pass.txt), a bare key after a word that
     * is no key's kind (hot_key.txt), a table named only keys (keys.csv), and a config file with no extension outside
     * an AWS or kubectl folder (ssh/config).
     */
    @Test
    void aFileWhoseNameOnlyStartsWithOrHoldsACredentialsWordStays() throws Exception {
        var skillMd = HEAD + "\nSee [the limits](references/token-limits.txt).\n";
        var limits = "Each model accepts up to 200k tokens.\n";
        var setup = "Create an API key in the console, then add it on the agent.\n";
        var prices = "model,price\nsonnet,3\n";
        var price = "rows = open(HERE / 'data/token_prices.csv').read()\n";
        var email = "Hello, follow the link to reset it.\n";
        var keys = "action,key\nsave,ctrl+s\n";
        var second = "Review the draft again.\n";
        var ssh = "Host build\n  HostName build.example.com\n  User deploy\n";
        var hot = "Tr0ub4dor3xyz\n";
        var dir = skill("SKILL.md", skillMd, "references/api_key_setup.txt", setup, "references/token-limits.txt", limits,
                "tools/data/token_prices.csv", prices, "tools/hot_key.txt", hot, "tools/keys.csv", keys,
                "tools/price.py", price, "tools/prompts/password_reset_email.txt", email, "tools/second_pass.txt", second,
                "tools/ssh/config", ssh);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(), c.declared());
        assertEquals(List.of(), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(List.of(new Moved("references/api_key_setup.txt", "references/api_key_setup.md", 1, false, null),
                new Moved("references/token-limits.txt", "references/token-limits.md", 1, true, null)), c.moved());
        assertEquals(Map.of("SKILL.md", HEAD + "\nSee [the limits](references/token-limits.md).\n",
                "references/api_key_setup.md", setup, "references/token-limits.md", limits,
                "tools/data/token_prices.csv", prices, "tools/hot_key.txt", hot, "tools/keys.csv", keys,
                "tools/price.py", price, "tools/prompts/password_reset_email.txt", email, "tools/second_pass.txt", second,
                "tools/ssh/config", ssh), written(converted));
    }

    /**
     * A name ending in a credential's word still makes its file a values file, as db_password.txt and github-token do,
     * and so do a bare key after its kind (deploy_key), PASS and AUTH as the whole name (pass.txt, auth.json), and a
     * config file with no extension in an AWS or kubectl folder.
     */
    @Test
    void aFileWhoseNameEndsInACredentialsWordGoesToTheVault() throws Exception {
        var dir = skill("SKILL.md", HEAD, ".aws/config", "[default]\nregion = eu-west-1\n",
                ".kube/config", "apiVersion: v1\nusers:\n- name: bot\n  user:\n    token: Tr0ub4dor3kube\n",
                "auth.json", "{\"token\": \"Tr0ub4dor3auth\"}", "pass.txt", "Tr0ub4dor3pass\n",
                "tools/db_password.txt", "Tr0ub4dor3xyz\n", "tools/deploy_key", "Tr0ub4dor3dep\n",
                "tools/github-token", "Tr0ub4dor3abc\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("REGION", SETTING, ".aws/config (default.region)"),
                new Declared("CONFIG", SECRET, ".kube/config (the whole file)"),
                new Declared("AUTH_TOKEN", SECRET, "auth.json (token)"),
                new Declared("PASS", SECRET, "pass.txt (the whole file)"),
                new Declared("DB_PASSWORD", SECRET, "tools/db_password.txt (the whole file)"),
                new Declared("DEPLOY_KEY", SECRET, "tools/deploy_key (the whole file)"),
                new Declared("GITHUB_TOKEN", SECRET, "tools/github-token (the whole file)")), c.declared());
        assertEquals(List.of(new ValueFile(".aws/config", "removed", List.of("REGION"), null),
                new ValueFile(".kube/config", "removed", List.of("CONFIG"), null),
                new ValueFile("auth.json", "removed", List.of("AUTH_TOKEN"), null),
                new ValueFile("pass.txt", "removed", List.of("PASS"), null),
                new ValueFile("tools/db_password.txt", "removed", List.of("DB_PASSWORD"), null),
                new ValueFile("tools/deploy_key", "removed", List.of("DEPLOY_KEY"), null),
                new ValueFile("tools/github-token", "removed", List.of("GITHUB_TOKEN"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "CONFIG=   # From .kube/config (the whole file)\n"
                + "AUTH_TOKEN=   # From auth.json (token)\n"
                + "PASS=   # From pass.txt (the whole file)\n"
                + "DB_PASSWORD=   # From tools/db_password.txt (the whole file)\n"
                + "DEPLOY_KEY=   # From tools/deploy_key (the whole file)\n"
                + "GITHUB_TOKEN=   # From tools/github-token (the whole file)\n"
                + "setting REGION=   # From .aws/config (default.region)\n```\n"), written(converted));
    }

    /**
     * A table named for a credential is a values file as a text file is (comment 17482: any text extension), so a
     * password in password.csv, secrets.dat, token.tsv, credentials.xml or api_keys.csv never reaches the library; a
     * table named only keys, as a list of keyboard shortcuts is, and one whose name only starts with a credential's
     * word stay.
     */
    @Test
    void aTableNamedForACredentialGoesToTheVaultAndOneNamedOnlyKeysStays() throws Exception {
        var keys = "action,key\nsave,ctrl+s\n";
        var prices = "model,price\nsonnet,3\n";
        var dir = skill("SKILL.md", HEAD,
                "tools/api_keys.csv", "service,key\nstripe,Tr0ub4dor3api\n",
                "tools/credentials.xml", "<password>Tr0ub4dor3xml</password>\n",
                "tools/data/token_prices.csv", prices,
                "tools/keys.csv", keys,
                "tools/password.csv", "Tr0ub4dor3xyz\n",
                "tools/secrets.dat", "Tr0ub4dor3dat\n",
                "tools/token.tsv", "Tr0ub4dor3tsv\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("API_KEYS", SECRET, "tools/api_keys.csv (the whole file)"),
                new Declared("CREDENTIALS", SECRET, "tools/credentials.xml (the whole file)"),
                new Declared("PASSWORD", SECRET, "tools/password.csv (the whole file)"),
                new Declared("SECRETS", SECRET, "tools/secrets.dat (the whole file)"),
                new Declared("TOKEN", SECRET, "tools/token.tsv (the whole file)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/api_keys.csv", "removed", List.of("API_KEYS"), null),
                new ValueFile("tools/credentials.xml", "removed", List.of("CREDENTIALS"), null),
                new ValueFile("tools/password.csv", "removed", List.of("PASSWORD"), null),
                new ValueFile("tools/secrets.dat", "removed", List.of("SECRETS"), null),
                new ValueFile("tools/token.tsv", "removed", List.of("TOKEN"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "API_KEYS=   # From tools/api_keys.csv (the whole file)\n"
                + "CREDENTIALS=   # From tools/credentials.xml (the whole file)\n"
                + "PASSWORD=   # From tools/password.csv (the whole file)\n"
                + "SECRETS=   # From tools/secrets.dat (the whole file)\n"
                + "TOKEN=   # From tools/token.tsv (the whole file)\n```\n",
                "tools/data/token_prices.csv", prices, "tools/keys.csv", keys), written(converted));
    }

    /**
     * A credential's word as a file's extension names it as a stem ending in one does: db.password and github.token
     * go to the vault named for the whole name, as does a key file's .key, while a plural such as model.tokens is
     * data.
     */
    @Test
    void aFileWhoseExtensionIsACredentialsWordGoesToTheVault() throws Exception {
        var counts = "sonnet 200000\n";
        var dir = skill("SKILL.md", HEAD,
                "tools/db.password", "Tr0ub4dor3xyz\n",
                "tools/github.token", "Tr0ub4dor3abc\n",
                "tools/model.tokens", counts,
                "tools/signing.key", "Tr0ub4dor3sig\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("DB_PASSWORD", SECRET, "tools/db.password (the whole file)"),
                new Declared("GITHUB_TOKEN", SECRET, "tools/github.token (the whole file)"),
                new Declared("SIGNING_KEY", SECRET, "tools/signing.key (the whole file)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/db.password", "removed", List.of("DB_PASSWORD"), null),
                new ValueFile("tools/github.token", "removed", List.of("GITHUB_TOKEN"), null),
                new ValueFile("tools/signing.key", "removed", List.of("SIGNING_KEY"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "DB_PASSWORD=   # From tools/db.password (the whole file)\n"
                + "GITHUB_TOKEN=   # From tools/github.token (the whole file)\n"
                + "SIGNING_KEY=   # From tools/signing.key (the whole file)\n```\n",
                "tools/model.tokens", counts), written(converted));
    }

    /**
     * A backup reads as the file it copies, its .bak, .old, .orig, .save or .tmp cut, a number after it included:
     * password.txt.bak, a settings.yaml.bak holding a password of plain words, a credential extension's .orig and a
     * config.ini.bak2 of two sections and a {@code ;} comment go to the vault as their originals would, a key file's
     * backup with them, and a key store's binary backup and an option file's unreadable one are dropped with their
     * check lines; a table's backup stays, and a document's has its key replaced in place.
     */
    @Test
    void aBackupOfACredentialsFileGoesToTheVaultAsItsOriginalWould() throws Exception {
        var prices = "model,price\nsonnet,3\n";
        var dir = skill("SKILL.md", HEAD,
                "tools/config.ini.bak2",
                "; INI's comment\n[db]\npassword = Tr0ub4dor3db\n[backup]\npassword = Tr0ub4dor3bk\n",
                "tools/data/prices.csv.bak", prices,
                "tools/deploy.key.old", "Tr0ub4dor3dep\n",
                "tools/github.token.orig", "Tr0ub4dor3gh\n",
                "tools/notes.md.tmp", "SMTP_PASSWORD=Tr0ub4dor3nt\n",
                "tools/password.txt.bak", "Tr0ub4dor3xyz\n",
                "tools/settings.yaml.bak", "database:\n  host: db.example.com\n  password: correct horse battery\n");
        Files.write(dir.resolve("tools/client.p12.bak"), new byte[]{0x30, (byte) 0x82, 0, 0x0A, 0});
        Files.write(dir.resolve("tools/replica.cnf.save"), utf16le("[client]\npassword = Tr0ub4dor3rp\n", false));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        var binary = "a binary file, which JClaw cannot read names from";
        assertEquals(List.of(new Declared("DB_PASSWORD", SECRET, "tools/config.ini.bak2 (db.password)"),
                new Declared("BACKUP_PASSWORD", SECRET, "tools/config.ini.bak2 (backup.password)"),
                new Declared("DEPLOY_KEY", SECRET, "tools/deploy.key.old (the whole file)"),
                new Declared("GITHUB_TOKEN", SECRET, "tools/github.token.orig (the whole file)"),
                new Declared("PASSWORD", SECRET, "tools/password.txt.bak (the whole file)"),
                new Declared("SETTINGS", SECRET, "tools/settings.yaml.bak (the whole file)"),
                new Declared("SMTP_PASSWORD", SECRET, "tools/notes.md.tmp (line 1)")), c.declared());
        assertEquals(List.of(
                new ValueFile("tools/client.p12.bak", "removed-undeclared", List.of(), binary),
                new ValueFile("tools/config.ini.bak2", "removed", List.of("DB_PASSWORD", "BACKUP_PASSWORD"), null),
                new ValueFile("tools/deploy.key.old", "removed", List.of("DEPLOY_KEY"), null),
                new ValueFile("tools/github.token.orig", "removed", List.of("GITHUB_TOKEN"), null),
                new ValueFile("tools/password.txt.bak", "removed", List.of("PASSWORD"), null),
                new ValueFile("tools/replica.cnf.save", "removed-undeclared", List.of(), binary),
                new ValueFile("tools/settings.yaml.bak", "removed", List.of("SETTINGS"), null),
                new ValueFile("tools/notes.md.tmp", "keys-replaced", List.of("SMTP_PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(Check.dropped("tools/client.p12.bak", "JClaw cannot read names from a binary file"),
                Check.dropped("tools/replica.cnf.save", "JClaw cannot read names from a binary file")), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "DB_PASSWORD=   # From tools/config.ini.bak2 (db.password)\n"
                + "BACKUP_PASSWORD=   # From tools/config.ini.bak2 (backup.password)\n"
                + "DEPLOY_KEY=   # From tools/deploy.key.old (the whole file)\n"
                + "GITHUB_TOKEN=   # From tools/github.token.orig (the whole file)\n"
                + "PASSWORD=   # From tools/password.txt.bak (the whole file)\n"
                + "SETTINGS=   # From tools/settings.yaml.bak (the whole file)\n"
                + "SMTP_PASSWORD=   # From tools/notes.md.tmp (line 1)\n```\n",
                "tools/data/prices.csv.bak", prices,
                "tools/notes.md.tmp", "SMTP_PASSWORD=$SMTP_PASSWORD\n"), written(converted));
        assertFalse(allText(converted).contains("horse"), allText(converted));
    }

    /**
     * A copy numbered as logrotate numbers its copies reads as the file it copies when that file's name counts on its
     * own or is in a format a file of values or keys comes in: password.txt.1 and .2, api_token.txt.14 (the last copy
     * {@code rotate 14} keeps), a key file's, a config.ini.3 and an app.ini.1 holding a password of plain words and a
     * settings.xml.1 go to the vault as their originals would, and a key store's binary copy is dropped with its check
     * line.
     */
    @Test
    void aNumberedCopyOfACredentialsFileGoesToTheVaultAsItsOriginalWould() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "tools/api_token.txt.14", "Tr0ub4dor3fourteen\n",
                "tools/app.ini.1", "[cache]\npassword = correct horse battery\n[queue]\npassword = Tr0ub4dor3que\n",
                "tools/config.ini.3",
                "; INI's comment\n[db]\npassword = correct horse battery\n[replica]\npassword = Tr0ub4dor3rp\n",
                "tools/deploy.key.1", "Tr0ub4dor3dep\n",
                "tools/password.txt.1", "Tr0ub4dor3one\n",
                "tools/password.txt.2", "Tr0ub4dor3two\n",
                "tools/settings.xml.1", "<settings>\n  <password>correcthorsebattery</password>\n</settings>\n");
        Files.write(dir.resolve("tools/client.p12.1"), new byte[]{0x30, (byte) 0x82, 0, 0x0A, 0});

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        var binary = "a binary file, which JClaw cannot read names from";
        assertEquals(List.of(new Declared("API_TOKEN", SECRET, "tools/api_token.txt.14 (the whole file)"),
                new Declared("CACHE_PASSWORD", SECRET, "tools/app.ini.1 (cache.password)"),
                new Declared("QUEUE_PASSWORD", SECRET, "tools/app.ini.1 (queue.password)"),
                new Declared("DB_PASSWORD", SECRET, "tools/config.ini.3 (db.password)"),
                new Declared("REPLICA_PASSWORD", SECRET, "tools/config.ini.3 (replica.password)"),
                new Declared("DEPLOY_KEY", SECRET, "tools/deploy.key.1 (the whole file)"),
                new Declared("PASSWORD", SECRET, "tools/password.txt.1 (the whole file)"),
                new Declared("PASSWORD_2", SECRET, "tools/password.txt.2 (the whole file)"),
                new Declared("SETTINGS", SECRET, "tools/settings.xml.1 (the whole file)")), c.declared());
        assertEquals(List.of(
                new ValueFile("tools/api_token.txt.14", "removed", List.of("API_TOKEN"), null),
                new ValueFile("tools/app.ini.1", "removed", List.of("CACHE_PASSWORD", "QUEUE_PASSWORD"), null),
                new ValueFile("tools/client.p12.1", "removed-undeclared", List.of(), binary),
                new ValueFile("tools/config.ini.3", "removed", List.of("DB_PASSWORD", "REPLICA_PASSWORD"), null),
                new ValueFile("tools/deploy.key.1", "removed", List.of("DEPLOY_KEY"), null),
                new ValueFile("tools/password.txt.1", "removed", List.of("PASSWORD"), null),
                new ValueFile("tools/password.txt.2", "removed", List.of("PASSWORD_2"), null),
                new ValueFile("tools/settings.xml.1", "removed", List.of("SETTINGS"), null)), c.valueFiles());
        assertEquals(List.of(Check.dropped("tools/client.p12.1", "JClaw cannot read names from a binary file")),
                c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "API_TOKEN=   # From tools/api_token.txt.14 (the whole file)\n"
                + "CACHE_PASSWORD=   # From tools/app.ini.1 (cache.password)\n"
                + "QUEUE_PASSWORD=   # From tools/app.ini.1 (queue.password)\n"
                + "DB_PASSWORD=   # From tools/config.ini.3 (db.password)\n"
                + "REPLICA_PASSWORD=   # From tools/config.ini.3 (replica.password)\n"
                + "DEPLOY_KEY=   # From tools/deploy.key.1 (the whole file)\n"
                + "PASSWORD=   # From tools/password.txt.1 (the whole file)\n"
                + "PASSWORD_2=   # From tools/password.txt.2 (the whole file)\n"
                + "SETTINGS=   # From tools/settings.xml.1 (the whole file)\n```\n"), written(converted));
    }

    /**
     * A bare number counts only after a name that counts on its own: a man page, a shared library's version, a data
     * file whose name ends in a version and a numbered text file not named for a credential stay as they were.
     */
    @Test
    void aBareNumberCountsOnlyAfterANameThatCountsOnItsOwn() throws Exception {
        var manPage = ".TH LS 1\n.SH NAME\nls \\- list directory contents\n";
        var elf = new byte[]{0x7F, 'E', 'L', 'F', 2, 1, 1, 0};
        var dir = skill("SKILL.md", HEAD,
                "tools/ls.1", manPage,
                "tools/model.v2", "layers 12\nheads 8\n",
                "tools/notes.txt.1", "Tr0ub4dor3one\n");
        Files.write(dir.resolve("tools/libfoo.so.1"), elf);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(), c.declared());
        assertEquals(List.of(), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD,
                "tools/libfoo.so.1", new String(elf, StandardCharsets.UTF_8),
                "tools/ls.1", manPage,
                "tools/model.v2", "layers 12\nheads 8\n",
                "tools/notes.txt.1", "Tr0ub4dor3one\n"), written(converted));
    }

    /**
     * A number after a name that does not count stays part of the name, so the file is read under its own: a
     * guide.md.1 holding only a key is a file of values removed whole, not a Markdown guide kept with the key
     * replaced in place.
     */
    @Test
    void aNumberedCopyOfANameThatDoesNotCountIsReadUnderItsOwnName() throws Exception {
        var dir = skill("SKILL.md", HEAD, "tools/guide.md.1", "API_KEY=" + STRIPE_KEY + "\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("API_KEY", SECRET, "tools/guide.md.1 (API_KEY)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/guide.md.1", "removed", List.of("API_KEY"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION + "API_KEY=   # From tools/guide.md.1 (API_KEY)\n```\n"),
                written(converted));
    }

    /**
     * A man page whose name is a credential's word reads as that credential's file, since its name alone cannot tell
     * it from a numbered copy of one: passwd.1 goes to the vault as passwd would (JF-790, comment 19519).
     */
    @Test
    void aManPageNamedForACredentialGoesToTheVaultAsTheFileItsNameCopies() throws Exception {
        var dir = skill("SKILL.md", HEAD, "tools/passwd.1", ".TH PASSWD 1\n.SH NAME\npasswd \\- change user password\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWD", SECRET, "tools/passwd.1 (the whole file)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/passwd.1", "removed", List.of("PASSWD"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION + "PASSWD=   # From tools/passwd.1 (the whole file)\n```\n"),
                written(converted));
    }

    /**
     * An XML element named for a credential holds a value, as Maven's {@code <password>} does, though the redactor
     * masks no element's text: a settings.xml goes to the vault whole, as a config.json does, and in any other XML
     * file the value is replaced in place, a namespace's prefix, attributes and the space around it aside. A property
     * reference, a count such as {@code <maxTokens>} and a plist's {@code <key>} naming no credential hold none, and a
     * password of plain words is named in a check.
     */
    @Test
    void anXmlElementNamedForACredentialHoldsAValue() throws Exception {
        var settings = """
                <settings>
                  <servers>
                    <server>
                      <id>releases</id>
                      <username>deploy</username>
                      <password>Tr0ub4dor3mvn</password>
                    </server>
                  </servers>
                </settings>
                """;
        var ldap = """
                <config xmlns:auth="urn:probe">
                  <auth:bindPassword encrypted="false">
                    %s
                  </auth:bindPassword>
                </config>
                """;
        var pom = """
                <project>
                  <properties>
                    <db.password>%s</db.password>
                    <signing.passphrase>${env.GPG_PASSPHRASE}</signing.passphrase>
                    <maxTokens>40961</maxTokens>
                  </properties>
                </project>
                """;
        var plist = "<dict>\n  <key>CFBundleName</key>\n  <string>Probe</string>\n</dict>\n";
        var server = "<Server>\n  <adminPassword>correcthorsebattery</adminPassword>\n</Server>\n";
        var dir = skill("SKILL.md", HEAD,
                "tools/Info.plist", plist,
                "tools/ldap.xml", ldap.formatted("Tr0ub4dor3ldap"),
                "tools/pom.xml", pom.formatted("Tr0ub4dor3pom"),
                "tools/server.xml", server,
                "tools/settings.xml", settings);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("SETTINGS", SECRET, "tools/settings.xml (the whole file)"),
                new Declared("BIND_PASSWORD", SECRET, "tools/ldap.xml (line 3)"),
                new Declared("DB_PASSWORD", SECRET, "tools/pom.xml (line 3)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/settings.xml", "removed", List.of("SETTINGS"), null),
                new ValueFile("tools/ldap.xml", "keys-replaced", List.of("BIND_PASSWORD"), null),
                new ValueFile("tools/pom.xml", "keys-replaced", List.of("DB_PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(Check.warning("tools/server.xml looks like it holds a value JClaw did not replace: check it.")),
                c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "SETTINGS=   # From tools/settings.xml (the whole file)\n"
                + "BIND_PASSWORD=   # From tools/ldap.xml (line 3)\n"
                + "DB_PASSWORD=   # From tools/pom.xml (line 3)\n```\n",
                "tools/Info.plist", plist,
                "tools/ldap.xml", ldap.formatted("$BIND_PASSWORD"),
                "tools/pom.xml", pom.formatted("$DB_PASSWORD"),
                "tools/server.xml", server), written(converted));
    }

    /**
     * An element's tags end its text where its value ends, so all of it is the value: a passphrase of several words, a
     * CDATA section's text, the space around it aside, and a password holding a bare {@code >}. A CDATA placeholder
     * holds none, and nor does an element whose name only says something about a password, such as
     * {@code <passwordMaxAge>}.
     */
    @Test
    void anXmlElementsWholeTextIsItsValueWhateverItsWords() throws Exception {
        var pom = """
                <project>
                  <properties>
                    <db.password>%s</db.password>
                    <keystore.password><![CDATA[%s]]></keystore.password>
                    <signing.passphrase>
                      <![CDATA[ %s ]]>
                    </signing.passphrase>
                    <smtp.password>%s</smtp.password>
                    <proxy.password><![CDATA[<your proxy password>]]></proxy.password>
                    <passwordMaxAge>365</passwordMaxAge>
                    <passwordExpiryDays>180</passwordExpiryDays>
                  </properties>
                </project>
                """;
        var dir = skill("SKILL.md", HEAD, "tools/pom.xml",
                pom.formatted("correct horse battery staple", "Tr0ub<4dor&3", "Tr0ub4dor3gpg", "ab>cd12"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("DB_PASSWORD", SECRET, "tools/pom.xml (line 3)"),
                new Declared("KEYSTORE_PASSWORD", SECRET, "tools/pom.xml (line 4)"),
                new Declared("SIGNING_PASSPHRASE", SECRET, "tools/pom.xml (line 6)"),
                new Declared("SMTP_PASSWORD", SECRET, "tools/pom.xml (line 8)")), c.declared());
        var names = List.of("DB_PASSWORD", "KEYSTORE_PASSWORD", "SIGNING_PASSPHRASE", "SMTP_PASSWORD");
        assertEquals(List.of(new ValueFile("tools/pom.xml", "keys-replaced", names, null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "DB_PASSWORD=   # From tools/pom.xml (line 3)\n"
                + "KEYSTORE_PASSWORD=   # From tools/pom.xml (line 4)\n"
                + "SIGNING_PASSPHRASE=   # From tools/pom.xml (line 6)\n"
                + "SMTP_PASSWORD=   # From tools/pom.xml (line 8)\n```\n",
                "tools/pom.xml", pom.formatted("$DB_PASSWORD", "$KEYSTORE_PASSWORD", "$SIGNING_PASSPHRASE",
                        "$SMTP_PASSWORD")), written(converted));
    }

    private static final String PLIST_HEAD = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0">
            <dict>
            """;

    /**
     * A property list's {@code <key>} names the value in the element after it, so a key named for a credential, as
     * {@code password} or the camel-case {@code apiToken} is, sends the {@code <string>} after it to the vault, under
     * the key's name.
     */
    @Test
    void aPlistKeyNamedForACredentialSendsTheStringAfterItToTheVault() throws Exception {
        var plist = PLIST_HEAD
                + "  <key>CFBundleName</key>\n  <string>Probe</string>\n"
                + "  <key>password</key>\n  <string>%s</string>\n"
                + "  <key>apiToken</key>\n  <string>%s</string>\n"
                + "</dict>\n</plist>\n";
        var dir = skill("SKILL.md", HEAD, "tools/Info.plist", plist.formatted("Tr0ub4dor3plist", "q7Zp2Xk9wR4m"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "tools/Info.plist (line 8)"),
                new Declared("API_TOKEN", SECRET, "tools/Info.plist (line 10)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/Info.plist", "keys-replaced", List.of("PASSWORD", "API_TOKEN"), null)),
                c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "PASSWORD=   # From tools/Info.plist (line 8)\n"
                + "API_TOKEN=   # From tools/Info.plist (line 10)\n```\n",
                "tools/Info.plist", plist.formatted("$PASSWORD", "$API_TOKEN")), written(converted));
    }

    /**
     * A {@code <data>} element after a key named for a credential holds its value in base64, all of its lines one
     * value, and a comment between the key and the value does not part them.
     */
    @Test
    void aPlistKeyNamedForACredentialSendsTheDataAfterItToTheVault() throws Exception {
        var plist = PLIST_HEAD
                + "  <key>password</key>\n  <!-- set by the installer -->\n"
                + "  <data>\n  %s\n  </data>\n"
                + "</dict>\n</plist>\n";
        var dir = skill("SKILL.md", HEAD, "tools/Signing.plist",
                plist.formatted("VHIwdWI0ZG9yM3BsaXN0LXNpZ25p\n  bmctcGFzc3dvcmQ="));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "tools/Signing.plist (line 8)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/Signing.plist", "keys-replaced", List.of("PASSWORD"), null)),
                c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION + "PASSWORD=   # From tools/Signing.plist (line 8)\n```\n",
                "tools/Signing.plist", plist.formatted("$PASSWORD")), written(converted));
    }

    /**
     * A key of several words names a label, as a strings file keys a translation by its source text: its string goes
     * to the vault only when it reads as a key, as {@code Database Password}'s {@code Tr0ub4dor3x}, one word holding a
     * digit, does, while a translation stays, of several words or of one, as {@code Administratorkennwort} is.
     */
    @Test
    void aPlistKeyOfSeveralWordsSendsTheStringAfterItToTheVaultOnlyWhenItReadsAsAKey() throws Exception {
        var plist = PLIST_HEAD
                + "  <key>Database Password</key>\n  <string>%s</string>\n"
                + "  <key>Enter your password</key>\n  <string>Saisissez votre mot de passe</string>\n"
                + "  <key>Admin Password</key>\n  <string>Administratorkennwort</string>\n"
                + "</dict>\n</plist>\n";
        var dir = skill("SKILL.md", HEAD, "tools/Settings.plist", plist.formatted("Tr0ub4dor3x"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("DATABASE_PASSWORD", SECRET, "tools/Settings.plist (line 6)")),
                c.declared());
        assertEquals(List.of(new ValueFile("tools/Settings.plist", "keys-replaced", List.of("DATABASE_PASSWORD"),
                null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "DATABASE_PASSWORD=   # From tools/Settings.plist (line 6)\n```\n",
                "tools/Settings.plist", plist.formatted("$DATABASE_PASSWORD")), written(converted));
    }

    /**
     * What a plist's key names stays when the key names no credential ({@code CFBundleName}), only says something
     * about one ({@code passwordMaxAge}), or is a sentence, as a strings file keys a translation by its source text;
     * when the value after it is no string or data, as a flag's {@code <true/>} is, the next key's string is not read
     * as its value; and when the value is a reference or a placeholder. Only a {@code <key>} and a {@code <string>}
     * spelled as the plist format spells them count, in lowercase and with no namespace prefix. Another XML
     * vocabulary's {@code <key>} followed by anything but a string or data, as an API reference's
     * {@code <description>} is, names no value.
     */
    @Test
    void aPlistValueStaysUnlessItsKeyNamesACredentialAndItHoldsOne() throws Exception {
        var plist = PLIST_HEAD
                + "  <key>CFBundleName</key>\n  <string>Probe</string>\n"
                + "  <key>passwordMaxAge</key>\n  <string>365d</string>\n"
                + "  <key>Enter your password</key>\n  <string>Saisissez votre mot de passe</string>\n"
                + "  <key>rememberPassword</key>\n  <true/>\n"
                + "  <key>CFBundleShortVersionString</key>\n  <string>1.4.2</string>\n"
                + "  <key>apiToken</key>\n  <string>${API_TOKEN}</string>\n"
                + "  <key>password</key>\n  <string>your-password-here</string>\n"
                + "  <Key>password</Key>\n  <string>Tr0ub4dor3x</string>\n"
                + "  <p:key>passphrase</p:key>\n  <string>Tr0ub4dor3y</string>\n"
                + "  <key>clientSecret</key>\n  <String>Tr0ub4dor3z</String>\n"
                + "  <key>authToken</key>\n  <p:string>Tr0ub4dor3w</p:string>\n"
                + "</dict>\n</plist>\n";
        var params = """
                <params>
                  <param>
                    <key>password</key>
                    <description>The account's password, at least 12 characters</description>
                  </param>
                </params>
                """;
        var dir = skill("SKILL.md", HEAD, "tools/Info.plist", plist, "tools/params.xml", params);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(), c.declared());
        assertEquals(List.of(), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD, "tools/Info.plist", plist, "tools/params.xml", params),
                written(converted));
    }

    /**
     * An attribute names a value as an element's own name does: a Properties file's {@code <entry key="db.password">}
     * text, as {@code storeToXML} writes it, Spring's {@code <property name="password" value="…"/>}, its attributes in
     * either quotes and either order, and .NET's {@code <add key="ApiKey" value="…"/>} are replaced in place. An entry
     * or a property not named for a credential, a property reference and a name that only says something about a
     * password, such as {@code passwordMaxAge}, hold none.
     */
    @Test
    void aValueAnAttributeNamesForACredentialIsReplacedInPlace() throws Exception {
        var config = """
                <?xml version="1.0" encoding="utf-8"?>
                <configuration>
                  <appSettings>
                    <add key="ApiBaseUrl" value="https://api.example.com/v2"/>
                    <add key="ApiKey" value="%s"/>
                  </appSettings>
                </configuration>
                """;
        var properties = """
                <?xml version="1.0" encoding="UTF-8" standalone="no"?>
                <!DOCTYPE properties SYSTEM "http://java.sun.com/dtd/properties.dtd">
                <properties>
                <comment>probe</comment>
                <entry key="db.url">jdbc:postgresql://db.internal:5432/app</entry>
                <entry key="db.password">%s</entry>
                <entry key="mail.password">${MAIL_PASSWORD}</entry>
                <entry key="passwordMaxAge">90</entry>
                </properties>
                """;
        var beans = """
                <beans>
                  <bean id="dataSource" class="com.zaxxer.hikari.HikariDataSource">
                    <property name="username" value="app"/>
                    <property name="password" value="%s"/>
                    <property name="maxPoolSize" value="10"/>
                    <property name="passwordMaxAge" value="90"/>
                  </bean>
                  <bean id="mail">
                    <property value='%s' name='smtpPassword'/>
                    <property name="apiToken" value="${mail.token}"/>
                  </bean>
                </beans>
                """;
        var dir = skill("SKILL.md", HEAD,
                "tools/app.config", config.formatted("Tr0ub4dor3net"),
                "tools/app.xml", properties.formatted("Tr0ub4dor3props"),
                "tools/beans.xml", beans.formatted("Tr0ub4dor3spring", "Tr0ub4dor3smtp"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("API_KEY", SECRET, "tools/app.config (line 5)"),
                new Declared("DB_PASSWORD", SECRET, "tools/app.xml (line 6)"),
                new Declared("PASSWORD", SECRET, "tools/beans.xml (line 4)"),
                new Declared("SMTP_PASSWORD", SECRET, "tools/beans.xml (line 9)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/app.config", "keys-replaced", List.of("API_KEY"), null),
                new ValueFile("tools/app.xml", "keys-replaced", List.of("DB_PASSWORD"), null),
                new ValueFile("tools/beans.xml", "keys-replaced", List.of("PASSWORD", "SMTP_PASSWORD"), null)),
                c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "API_KEY=   # From tools/app.config (line 5)\n"
                + "DB_PASSWORD=   # From tools/app.xml (line 6)\n"
                + "PASSWORD=   # From tools/beans.xml (line 4)\n"
                + "SMTP_PASSWORD=   # From tools/beans.xml (line 9)\n```\n",
                "tools/app.config", config.formatted("$API_KEY"),
                "tools/app.xml", properties.formatted("$DB_PASSWORD"),
                "tools/beans.xml", beans.formatted("$PASSWORD", "$SMTP_PASSWORD")), written(converted));
    }

    /**
     * With no {@code value} attribute a {@code key} names its element's text, as Spring's {@code <prop>} gives it,
     * and a {@code name} a {@code <property>}'s, as Hibernate's and Log4j's configs give a password. Any other
     * element's name names a resource whose text is mostly a label, as an Android string's is, so it is read only when
     * it reads as a key, as a Maps key in {@code google_maps_api_key} does, and a label stays with no check. A bare
     * {@code token} key names a key only by its shape, as a {@code <token>} element does, and an empty or a blank
     * value, or a tag with no value and no text, holds none.
     */
    @Test
    void aNameAttributeNamesAPropertysTextAndAnyOtherElementsOnlyWhenItReadsAsAKey() throws Exception {
        var form = """
                <form>
                  <field name="password" value=""/>
                  <property name="apiKey"/>
                  <input name="secret" value="  "/>
                </form>
                """;
        var hibernate = """
                <hibernate-configuration>
                  <session-factory>
                    <property name="hibernate.connection.username">app</property>
                    <property name="hibernate.connection.password">%s</property>
                  </session-factory>
                </hibernate-configuration>
                """;
        var log4j = """
                <Configuration>
                  <Properties>
                    <Property name="smtpPassword">%s</Property>
                  </Properties>
                </Configuration>
                """;
        var mail = """
                <beans>
                  <bean id="mailSender">
                    <property name="javaMailProperties">
                      <props>
                        <prop key="mail.smtp.password">%s</prop>
                      </props>
                    </property>
                  </bean>
                </beans>
                """;
        var strings = """
                <resources>
                  <string name="prompt_password">Password</string>
                  <string name="invalid_password">Password must be at least 8 characters</string>
                  <string name="google_maps_api_key" templateMergeStrategy="preserve" translatable="false">%s</string>
                </resources>
                """;
        var session = "<entries>\n  <entry key=\"token\">said</entry>\n  <entry key=\"token\">%s</entry>\n</entries>\n";
        var dir = skill("SKILL.md", HEAD,
                "tools/form.xml", form,
                "tools/hibernate.cfg.xml", hibernate.formatted("Tr0ub4dor3hib"),
                "tools/log4j2.xml", log4j.formatted("Tr0ub4dor3log"),
                "tools/mail.xml", mail.formatted("Tr0ub4dor3prop"),
                "tools/res/values/strings.xml", strings.formatted("AIza" + "SyB7xQ2mN4pL9vR3tK8wZ1cD5fH6jE0gU2y"),
                "tools/session.xml", session.formatted("Tr0ub4dor3tk"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("HIBERNATE_CONNECTION_PASSWORD", SECRET, "tools/hibernate.cfg.xml (line 4)"),
                new Declared("SMTP_PASSWORD", SECRET, "tools/log4j2.xml (line 3)"),
                new Declared("MAIL_SMTP_PASSWORD", SECRET, "tools/mail.xml (line 5)"),
                new Declared("GOOGLE_MAPS_API_KEY", SECRET, "tools/res/values/strings.xml (line 4)"),
                new Declared("TOKEN", SECRET, "tools/session.xml (line 3)")), c.declared());
        assertEquals(List.of(
                new ValueFile("tools/hibernate.cfg.xml", "keys-replaced", List.of("HIBERNATE_CONNECTION_PASSWORD"), null),
                new ValueFile("tools/log4j2.xml", "keys-replaced", List.of("SMTP_PASSWORD"), null),
                new ValueFile("tools/mail.xml", "keys-replaced", List.of("MAIL_SMTP_PASSWORD"), null),
                new ValueFile("tools/res/values/strings.xml", "keys-replaced", List.of("GOOGLE_MAPS_API_KEY"), null),
                new ValueFile("tools/session.xml", "keys-replaced", List.of("TOKEN"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "HIBERNATE_CONNECTION_PASSWORD=   # From tools/hibernate.cfg.xml (line 4)\n"
                + "SMTP_PASSWORD=   # From tools/log4j2.xml (line 3)\n"
                + "MAIL_SMTP_PASSWORD=   # From tools/mail.xml (line 5)\n"
                + "GOOGLE_MAPS_API_KEY=   # From tools/res/values/strings.xml (line 4)\n"
                + "TOKEN=   # From tools/session.xml (line 3)\n```\n",
                "tools/form.xml", form,
                "tools/hibernate.cfg.xml", hibernate.formatted("$HIBERNATE_CONNECTION_PASSWORD"),
                "tools/log4j2.xml", log4j.formatted("$SMTP_PASSWORD"),
                "tools/mail.xml", mail.formatted("$MAIL_SMTP_PASSWORD"),
                "tools/res/values/strings.xml", strings.formatted("$GOOGLE_MAPS_API_KEY"),
                "tools/session.xml", session.formatted("$TOKEN")), written(converted));
    }

    /**
     * A {@code key} with a namespace prefix names a resource as a {@code name} does, as XAML's {@code x:Key} names a
     * WPF dictionary's string: such a string is mostly a label, as an Android string is, so it stays with no check,
     * and it is read only when it reads as a key. A Properties file's {@code <entry key>} has no prefix.
     */
    @Test
    void aPrefixedKeyNamesAResourcesTextAsANameDoesSoAXamlLabelStays() throws Exception {
        var strings = """
                <ResourceDictionary xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml" \
                xmlns:sys="clr-namespace:System;assembly=mscorlib">
                  <sys:String x:Key="Password">Mot de passe</sys:String>
                  <sys:String x:Key="ApiKey">Cle API du compte</sys:String>
                  <sys:String x:Key="MapsApiKey">%s</sys:String>
                </ResourceDictionary>
                """;
        var dir = skill("SKILL.md", HEAD, "tools/Strings.fr.xaml", strings.formatted("Tr0ub4dor3xaml"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("MAPS_API_KEY", SECRET, "tools/Strings.fr.xaml (line 4)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/Strings.fr.xaml", "keys-replaced", List.of("MAPS_API_KEY"), null)),
                c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION + "MAPS_API_KEY=   # From tools/Strings.fr.xaml (line 4)\n```\n",
                "tools/Strings.fr.xaml", strings.formatted("$MAPS_API_KEY")), written(converted));
    }

    /**
     * An attribute's value reads as an element's text does wherever it is: a script's code between two literals
     * stays and its literal value is replaced, a document's description of several words stays and its one word is
     * replaced, and a template's value of several words stays with a check line naming the file.
     */
    @Test
    void anAttributesValueReadsAsAnElementsTextInScriptsDocumentsAndTemplates() throws Exception {
        var py = """
                def body(key):
                    return '<add key="ApiKey" value="' + key + '"/>'


                SPRING = '<property name="password" value="%s"/>'
                """;
        var doc = """
                # Config

                ```xml
                <add key="ApiKey" value="The key from the dashboard"/>
                <add key="ApiKey" value="%s"/>
                ```
                """;
        var template = "<beans>\n  <property name=\"password\" value=\"correct horse battery staple\"/>\n</beans>\n";
        var dir = skill("SKILL.md", HEAD,
                "references/config.md", doc.formatted("Tr0ub4dor3doc"),
                "tools/beans.xml.j2", template,
                "tools/soap.py", py.formatted("Tr0ub4dor3py"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("API_KEY", SECRET, "references/config.md (line 5)"),
                new Declared("PASSWORD", SECRET, "tools/soap.py (line 5)")), c.declared());
        assertEquals(List.of(new ValueFile("references/config.md", "keys-replaced", List.of("API_KEY"), null),
                new ValueFile("tools/soap.py", "keys-replaced", List.of("PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(Check.keysReplaced("tools/soap.py", List.of("PASSWORD")),
                Check.warning("tools/beans.xml.j2 looks like it holds a value JClaw did not replace: check it.")),
                c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "API_KEY=   # From references/config.md (line 5)\n"
                + "PASSWORD=   # From tools/soap.py (line 5)\n```\n",
                "references/config.md", doc.formatted("$API_KEY"),
                "tools/beans.xml.j2", template,
                "tools/soap.py", py.formatted("$PASSWORD")), written(converted));
    }

    /**
     * An XML file named as values files are holds values when an attribute names a credential in it, as when an
     * element's name does: a {@code config.xml} of Properties entries goes to the vault whole, and a
     * {@code settings.xml} whose entries name none stays.
     */
    @Test
    void anXmlValuesFileWhoseAttributeNamesACredentialGoesToTheVaultWhole() throws Exception {
        var settings = """
                <properties>
                <entry key="db.url">jdbc:postgresql://db.internal:5432/app</entry>
                <entry key="db.poolSize">10</entry>
                </properties>
                """;
        var dir = skill("SKILL.md", HEAD,
                "tools/config.xml", "<properties>\n<entry key=\"db.password\">Tr0ub4dor3cfg</entry>\n</properties>\n",
                "tools/settings.xml", settings);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("CONFIG", SECRET, "tools/config.xml (the whole file)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/config.xml", "removed", List.of("CONFIG"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION + "CONFIG=   # From tools/config.xml (the whole file)\n```\n",
                "tools/settings.xml", settings), written(converted));
    }

    /**
     * XML allows a raw {@code >} in a quoted attribute, as a generated password often holds one: the start tag runs
     * past it to its own {@code >}, so the value attribute is read whole and a credential element's text starts after
     * the tag. A stray quote that opens no attribute's value, as an unquoted {@code realm=Bob's} gives, still ends
     * at the tag's {@code >}.
     */
    @Test
    void aGreaterThanSignInAQuotedAttributeStaysInsideTheStartTag() throws Exception {
        var config = """
                <configuration>
                  <appSettings>
                    <add key="ApiKey" value="%s"/>
                  </appSettings>
                </configuration>
                """;
        var beans = """
                <beans>
                  <bean id="dataSource">
                    <property name="password" value="%s"/>
                  </bean>
                </beans>
                """;
        var legacy = "<db>\n  <dbPassword realm=Bob's>%s</dbPassword>\n</db>\n";
        var server = "<server>\n  <smtpPassword hint=\"a>b\">%s</smtpPassword>\n</server>\n";
        var dir = skill("SKILL.md", HEAD,
                "tools/app.config", config.formatted("Tr0ub>4dor3net"),
                "tools/beans.xml", beans.formatted("Tr0ub>4dor3gt"),
                "tools/legacy.xml", legacy.formatted("Tr0ub4dor3bob"),
                "tools/server.xml", server.formatted("Tr0ub4dor3hint"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("API_KEY", SECRET, "tools/app.config (line 3)"),
                new Declared("PASSWORD", SECRET, "tools/beans.xml (line 3)"),
                new Declared("DB_PASSWORD", SECRET, "tools/legacy.xml (line 2)"),
                new Declared("SMTP_PASSWORD", SECRET, "tools/server.xml (line 2)")), c.declared());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "API_KEY=   # From tools/app.config (line 3)\n"
                + "PASSWORD=   # From tools/beans.xml (line 3)\n"
                + "DB_PASSWORD=   # From tools/legacy.xml (line 2)\n"
                + "SMTP_PASSWORD=   # From tools/server.xml (line 2)\n```\n",
                "tools/app.config", config.formatted("$API_KEY"),
                "tools/beans.xml", beans.formatted("$PASSWORD"),
                "tools/legacy.xml", legacy.formatted("$DB_PASSWORD"),
                "tools/server.xml", server.formatted("$SMTP_PASSWORD")), written(converted));
    }

    /**
     * A value attribute holding a key's shape, which the redactor masks too, takes the name its attribute gives it,
     * not the attribute's own word {@code value}, so several keys in one file keep apart which is which: a form's
     * hidden field too, and a private key of several lines in a template's attribute or a document's, which as an
     * element's text a check would name or a document would leave as a description. An element's text keeps the name
     * its shape gives it, as JF-734 named {@code <apiKey>}'s, though an attribute names it.
     */
    @Test
    void aKeyShapedAttributeValueTakesTheNameItsAttributeGivesIt() throws Exception {
        var anthropic = "sk-" + "ant-api03-abcdefghijklmnopqrstuvwxyz0123";
        var github = "gh" + "p_0123456789abcdefghijABCDEFGHIJ0123";
        var openai = "sk-" + "proj-abcdefghijklmnopqrstuvwxyz4567";
        var slack = "xox" + "b-0123456789-abcdefghijKLMNOP";
        var jwt = "eyJ" + "hbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U";
        var pem = "-----BEGIN PRIVATE KEY-----\nMIIEvQIBADANBgkqhkiG9w0BAQEFAASC\n-----END PRIVATE KEY-----";
        var documented = "-----BEGIN PRIVATE KEY-----\nMIIEvgIBADANBgkqhkiG9w0BAQEFAASD\n-----END PRIVATE KEY-----";
        var setup = "# Setup\n\n```xml\n<add key=\"ClientPrivateKey\" value=\"%s\"/>\n```\n";
        var config = """
                <configuration>
                  <appSettings>
                    <add key="AnthropicApiKey" value="%s"/>
                    <add key="GithubToken" value="%s"/>
                  </appSettings>
                </configuration>
                """;
        var beans = "<beans>\n  <bean id=\"client\">\n    <property name=\"apiKey\" value=\"%s\"/>\n  </bean>\n</beans>\n";
        var properties = "<properties>\n<entry key=\"deployToken\">%s</entry>\n</properties>\n";
        var page = "<form method=\"post\">\n  <input type=\"hidden\" name=\"bot_token\" value=\"%s\"/>\n</form>\n";
        var signer = "<beans>\n  <property name=\"signerPrivateKey\" value=\"%s\"/>\n</beans>\n";
        var dir = skill("SKILL.md", HEAD,
                "references/setup.md", setup.formatted(documented),
                "tools/app.config", config.formatted(anthropic, github),
                "tools/beans.xml", beans.formatted(openai),
                "tools/deploy.xml", properties.formatted(jwt),
                "tools/post.html", page.formatted(slack),
                "tools/signer.xml.j2", signer.formatted(pem));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("CLIENT_PRIVATE_KEY", SECRET, "references/setup.md (line 4)"),
                new Declared("ANTHROPIC_API_KEY", SECRET, "tools/app.config (line 3)"),
                new Declared("GITHUB_TOKEN", SECRET, "tools/app.config (line 4)"),
                new Declared("API_KEY", SECRET, "tools/beans.xml (line 3)"),
                new Declared("JWT", SECRET, "tools/deploy.xml (line 2)"),
                new Declared("BOT_TOKEN", SECRET, "tools/post.html (line 2)"),
                new Declared("SIGNER_PRIVATE_KEY", SECRET, "tools/signer.xml.j2 (line 2)")), c.declared());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "CLIENT_PRIVATE_KEY=   # From references/setup.md (line 4)\n"
                + "ANTHROPIC_API_KEY=   # From tools/app.config (line 3)\n"
                + "GITHUB_TOKEN=   # From tools/app.config (line 4)\n"
                + "API_KEY=   # From tools/beans.xml (line 3)\n"
                + "JWT=   # From tools/deploy.xml (line 2)\n"
                + "BOT_TOKEN=   # From tools/post.html (line 2)\n"
                + "SIGNER_PRIVATE_KEY=   # From tools/signer.xml.j2 (line 2)\n```\n",
                "references/setup.md", setup.formatted("$CLIENT_PRIVATE_KEY"),
                "tools/app.config", config.formatted("$ANTHROPIC_API_KEY", "$GITHUB_TOKEN"),
                "tools/beans.xml", beans.formatted("$API_KEY"),
                "tools/deploy.xml", properties.formatted("$JWT"),
                "tools/post.html", page.formatted("$BOT_TOKEN"),
                "tools/signer.xml.j2", signer.formatted("$SIGNER_PRIVATE_KEY")), written(converted));
    }

    /**
     * An element named for a credential that holds no text gives its name to its value attribute, as log4net's
     * {@code <password value="…"/>} does; the {@code <username>} beside it, named for none, stays.
     */
    @Test
    void aCredentialElementWithNoTextNamesItsValueAttribute() throws Exception {
        var github = "gh" + "p_0123456789abcdefghijABCDEFGHIJ0123";
        var log4net = """
                <log4net>
                  <appender name="SmtpAppender" type="log4net.Appender.SmtpAppender">
                    <username value="app"/>
                    <password value="%s"/>
                    <apiKey value="%s"></apiKey>
                    <smtpPassword value=""/>
                  </appender>
                </log4net>
                """;
        var dir = skill("SKILL.md", HEAD, "tools/log4net.config", log4net.formatted("Tr0ub4dor3l4n", github));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "tools/log4net.config (line 4)"),
                new Declared("API_KEY", SECRET, "tools/log4net.config (line 5)")), c.declared());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "PASSWORD=   # From tools/log4net.config (line 4)\n"
                + "API_KEY=   # From tools/log4net.config (line 5)\n```\n",
                "tools/log4net.config", log4net.formatted("$PASSWORD", "$API_KEY")), written(converted));
    }

    /**
     * An attribute's namespace prefix is not its name, as an element's is not: an Android manifest's
     * {@code <meta-data android:name="…API_KEY" android:value="…"/>} holds a key. A resource reference such as
     * {@code @string/google_maps_key} names where the key is, as {@code ${…}} does, so it stays.
     */
    @Test
    void aNamespacedAttributeNamesAValueAsAPlainOneDoes() throws Exception {
        var manifest = """
                <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example">
                  <application android:label="@string/app_name">
                    <meta-data android:name="com.example.API_KEY" android:value="%s"/>
                    <meta-data android:name="com.google.android.geo.API_KEY" android:value="@string/google_maps_key"/>
                    <meta-data android:name="com.example.SECRET" android:value="${EXAMPLE_SECRET}"/>
                    <meta-data android:name="io.sentry.auth-token" android:value="@android:string/untitled"/>
                  </application>
                </manifest>
                """;
        var dir = skill("SKILL.md", HEAD, "tools/AndroidManifest.xml", manifest.formatted("Tr0ub4dor3and"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("COM_EXAMPLE_API_KEY", SECRET, "tools/AndroidManifest.xml (line 3)")),
                c.declared());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "COM_EXAMPLE_API_KEY=   # From tools/AndroidManifest.xml (line 3)\n```\n",
                "tools/AndroidManifest.xml", manifest.formatted("$COM_EXAMPLE_API_KEY")), written(converted));
    }

    /**
     * A web form's button or field names its value as a label does, as {@code <input type="submit"
     * name="reset_password" value="Reset"/>} gives one: it is read only when it reads as a key, as a bare
     * {@code token}'s is, so a page's buttons get no check while a hidden field's token is replaced. A text area's
     * text reads the same way: a key in it is replaced, and its placeholder words stay.
     */
    @Test
    void aFormControlsValueIsALabelUnlessItReadsAsAKey() throws Exception {
        var page = """
                <html><body>
                <form action="/login" method="post">
                  <input type="password" name="password"/>
                  <input type="submit" name="reset_password" value="Reset"/>
                  <button type="submit" name="change_password" value="Change">Change password</button>
                  <input type="hidden" name="api_token" value="%s"/>
                  <textarea name="api_key">%s</textarea>
                  <textarea name="private_key">Paste your key here</textarea>
                </form>
                </body></html>
                """;
        var dir = skill("SKILL.md", HEAD, "tools/login.html", page.formatted("Tr0ub4dor3html", "Tr0ub4dor3ta"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("API_TOKEN", SECRET, "tools/login.html (line 6)"),
                new Declared("API_KEY", SECRET, "tools/login.html (line 7)")), c.declared());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION + "API_TOKEN=   # From tools/login.html (line 6)\n"
                + "API_KEY=   # From tools/login.html (line 7)\n```\n",
                "tools/login.html", page.formatted("$API_TOKEN", "$API_KEY")), written(converted));
    }

    /**
     * The text an {@code <entry key>}, a {@code <prop key>} or a {@code <property name>} names for a credential, and
     * the {@code value} attribute beside such a name on any element, as Spring's {@code <constructor-arg>} and Log4j's
     * {@code <param>} hold one, is a value whatever its words, as an element's own name makes its text one in an XML
     * file: a passphrase of plain words is replaced, and a bare word, which no key is, gets a check. A Java message
     * bundle of Properties entries in a translations folder, named for its locale, reads as a translation, so its
     * label stays and a check names it.
     */
    @Test
    void aValueAnAttributeNamesIsAValueWhateverItsWords() throws Exception {
        var config = "<appSettings>\n  <add key=\"ApiKey\" value=\"%s\"/>\n</appSettings>\n";
        var properties = "<properties>\n<entry key=\"db.password\">%s</entry>\n</properties>\n";
        var beans = "<beans>\n  <property name=\"password\" value=\"%s\"/>\n</beans>\n";
        var hibernate = """
                <session-factory>
                  <property name="hibernate.connection.password">%s</property>
                </session-factory>
                """;
        var props = "<props>\n  <prop key=\"mail.smtp.password\">%s</prop>\n</props>\n";
        var constructor = """
                <beans>
                  <bean id="keystore">
                    <constructor-arg name="keystorePassword" value="%s"/>
                  </bean>
                </beans>
                """;
        var log4j = "<appender name=\"jdbc\">\n  <param name=\"jdbcPassword\" value=\"%s\"/>\n</appender>\n";
        var bundle = "<properties>\n<entry key=\"error.password\">Mot de passe incorrect</entry>\n</properties>\n";
        var legacy = "<properties>\n<entry key=\"smtp.password\">correcthorsebatterystaple</entry>\n</properties>\n";
        var dir = skill("SKILL.md", HEAD,
                "tools/app.config", config.formatted("correct-horse-battery-config"),
                "tools/app.xml", properties.formatted("correct horse battery entry"),
                "tools/beans.xml", beans.formatted("correct horse battery spring"),
                "tools/ctor.xml", constructor.formatted("correct horse battery staple"),
                "tools/hibernate.cfg.xml", hibernate.formatted("correct horse battery hibernate"),
                "tools/i18n/messages_fr.xml", bundle,
                "tools/legacy.xml", legacy,
                "tools/log4j.xml", log4j.formatted("correct horse battery param"),
                "tools/mail.xml", props.formatted("correct-horse-battery-prop"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("API_KEY", SECRET, "tools/app.config (line 2)"),
                new Declared("DB_PASSWORD", SECRET, "tools/app.xml (line 2)"),
                new Declared("PASSWORD", SECRET, "tools/beans.xml (line 2)"),
                new Declared("KEYSTORE_PASSWORD", SECRET, "tools/ctor.xml (line 3)"),
                new Declared("HIBERNATE_CONNECTION_PASSWORD", SECRET, "tools/hibernate.cfg.xml (line 2)"),
                new Declared("JDBC_PASSWORD", SECRET, "tools/log4j.xml (line 2)"),
                new Declared("MAIL_SMTP_PASSWORD", SECRET, "tools/mail.xml (line 2)")), c.declared());
        assertEquals(List.of(
                Check.warning("tools/i18n/messages_fr.xml looks like it holds a value JClaw did not replace: check it."),
                Check.warning("tools/legacy.xml looks like it holds a value JClaw did not replace: check it.")),
                c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "API_KEY=   # From tools/app.config (line 2)\n"
                + "DB_PASSWORD=   # From tools/app.xml (line 2)\n"
                + "PASSWORD=   # From tools/beans.xml (line 2)\n"
                + "KEYSTORE_PASSWORD=   # From tools/ctor.xml (line 3)\n"
                + "HIBERNATE_CONNECTION_PASSWORD=   # From tools/hibernate.cfg.xml (line 2)\n"
                + "JDBC_PASSWORD=   # From tools/log4j.xml (line 2)\n"
                + "MAIL_SMTP_PASSWORD=   # From tools/mail.xml (line 2)\n```\n",
                "tools/app.config", config.formatted("$API_KEY"),
                "tools/app.xml", properties.formatted("$DB_PASSWORD"),
                "tools/beans.xml", beans.formatted("$PASSWORD"),
                "tools/ctor.xml", constructor.formatted("$KEYSTORE_PASSWORD"),
                "tools/hibernate.cfg.xml", hibernate.formatted("$HIBERNATE_CONNECTION_PASSWORD"),
                "tools/i18n/messages_fr.xml", bundle,
                "tools/legacy.xml", legacy,
                "tools/log4j.xml", log4j.formatted("$JDBC_PASSWORD"),
                "tools/mail.xml", props.formatted("$MAIL_SMTP_PASSWORD")), written(converted));
    }

    /**
     * Jetty's XML sets a value by a {@code name} attribute on {@code <Set>}, {@code <Arg>} and {@code <Put>}, as
     * Hibernate's does on {@code <property>}: their text is a value whatever its words, not a label.
     */
    @Test
    void jettysSetArgAndPutNameTheirTextAsAPropertyDoes() throws Exception {
        var jetty = """
                <Configure id="Server" class="org.eclipse.jetty.server.Server">
                  <New id="sslContextFactory" class="org.eclipse.jetty.util.ssl.SslContextFactory$Server">
                    <Set name="KeyStorePath">etc/keystore.p12</Set>
                    <Set name="KeyStorePassword">%s</Set>
                  </New>
                  <New id="mail" class="com.example.MailSender">
                    <Arg name="user">app</Arg>
                    <Arg name="password">%s</Arg>
                  </New>
                  <New id="tokens" class="java.util.HashMap">
                    <Put name="apiToken">%s</Put>
                  </New>
                </Configure>
                """;
        var dir = skill("SKILL.md", HEAD, "tools/jetty-ssl.xml",
                jetty.formatted("correct horse keystore", "correct-horse-mail", "correct horse token"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("KEY_STORE_PASSWORD", SECRET, "tools/jetty-ssl.xml (line 4)"),
                new Declared("PASSWORD", SECRET, "tools/jetty-ssl.xml (line 8)"),
                new Declared("API_TOKEN", SECRET, "tools/jetty-ssl.xml (line 11)")), c.declared());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "KEY_STORE_PASSWORD=   # From tools/jetty-ssl.xml (line 4)\n"
                + "PASSWORD=   # From tools/jetty-ssl.xml (line 8)\n"
                + "API_TOKEN=   # From tools/jetty-ssl.xml (line 11)\n```\n",
                "tools/jetty-ssl.xml", jetty.formatted("$KEY_STORE_PASSWORD", "$PASSWORD", "$API_TOKEN")),
                written(converted));
    }

    /**
     * A script's string that holds XML escapes the attributes' quotes, with a backslash as Java's and JavaScript's do,
     * or a backtick as PowerShell's does: such an attribute names a value as a plain one does, a {@code >} in it
     * included, so a literal value is replaced, and code between two literals stays.
     */
    @Test
    void anAttributeInEscapedQuotesNamesAValueAsAPlainOneDoes() throws Exception {
        var java = """
                class Client {
                    static final String CONFIG = "<add key=\\"ApiKey\\" value=\\"%s\\"/>";
                    static final String CLIENT = "<add key=\\"ClientSecret\\" value=\\"%s\\"/>";

                    static String body(String key) {
                        return "<add key=\\"ApiKey\\" value=\\"" + key + "\\"/>";
                    }
                }
                """;
        var js = """
                const BEANS = '<property name=\\'password\\' value=\\'%s\\'/>';
                const DB = '<property name=\\'dbPassword\\' value=\\'%s\\'/>';
                """;
        var powershell = """
                $config = "<add key=`"ApiToken`" value=`"%s`"/>"
                $signing = "<add key=`"SigningSecret`" value=`"%s`"/>"
                """;
        var dir = skill("SKILL.md", HEAD, "tools/Client.java", java.formatted("Tr0ub4dor3java", "Tr0ub>4dor3j"),
                "tools/beans.js", js.formatted("Tr0ub4dor3js", "Tr0ub>4dor3db"),
                "tools/setup.ps1", powershell.formatted("Tr0ub4dor3ps", "Tr0ub>4dor3sg"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("API_KEY", SECRET, "tools/Client.java (line 2)"),
                new Declared("CLIENT_SECRET", SECRET, "tools/Client.java (line 3)"),
                new Declared("PASSWORD", SECRET, "tools/beans.js (line 1)"),
                new Declared("DB_PASSWORD", SECRET, "tools/beans.js (line 2)"),
                new Declared("API_TOKEN", SECRET, "tools/setup.ps1 (line 1)"),
                new Declared("SIGNING_SECRET", SECRET, "tools/setup.ps1 (line 2)")), c.declared());
        assertEquals(List.of(Check.keysReplaced("tools/beans.js", List.of("PASSWORD", "DB_PASSWORD")),
                Check.keysReplaced("tools/setup.ps1", List.of("API_TOKEN", "SIGNING_SECRET"))), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "API_KEY=   # From tools/Client.java (line 2)\n"
                + "CLIENT_SECRET=   # From tools/Client.java (line 3)\n"
                + "PASSWORD=   # From tools/beans.js (line 1)\n"
                + "DB_PASSWORD=   # From tools/beans.js (line 2)\n"
                + "API_TOKEN=   # From tools/setup.ps1 (line 1)\n"
                + "SIGNING_SECRET=   # From tools/setup.ps1 (line 2)\n```\n",
                "tools/Client.java", java.formatted("$API_KEY", "$CLIENT_SECRET"),
                "tools/beans.js", js.formatted("$PASSWORD", "$DB_PASSWORD"),
                "tools/setup.ps1", powershell.formatted("$API_TOKEN", "$SIGNING_SECRET")), written(converted));
    }

    /**
     * A value in escaped quotes may hold an escape of its own, as Java's {@code \\} writes a backslash, JSON's
     * {@code \/} a slash and PowerShell's {@code ``} a backtick: the value runs to the escaped quote that closes it, a
     * {@code >} after the escape included, so it is replaced whole.
     */
    @Test
    void anEscapeInsideAValueInEscapedQuotesIsPartOfTheValue() throws Exception {
        var java = """
                class Client {
                    static final String CONFIG = "<add key=\\"ApiKey\\" value=\\"%s\\"/>";
                    static final String CLIENT = "<add key=\\"ClientSecret\\" value=\\"%s\\"/>";
                }
                """;
        var js = "const BEANS = '<property name=\\'password\\' value=\\'%s\\'/>';\n";
        var powershell = "$config = \"<add key=`\"ApiToken`\" value=`\"%s`\"/>\"\n";
        var dir = skill("SKILL.md", HEAD,
                "tools/Client.java", java.formatted("Tr0ub\\\\4dor3java", "Tr0ub\\\\4dor3>cs"),
                "tools/beans.js", js.formatted("Tr0ub\\/4dor3>js"),
                "tools/setup.ps1", powershell.formatted("Tr0ub``4dor3>ps"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("API_KEY", SECRET, "tools/Client.java (line 2)"),
                new Declared("CLIENT_SECRET", SECRET, "tools/Client.java (line 3)"),
                new Declared("PASSWORD", SECRET, "tools/beans.js (line 1)"),
                new Declared("API_TOKEN", SECRET, "tools/setup.ps1 (line 1)")), c.declared());
        assertEquals(List.of(Check.keysReplaced("tools/beans.js", List.of("PASSWORD")),
                Check.keysReplaced("tools/setup.ps1", List.of("API_TOKEN"))), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "API_KEY=   # From tools/Client.java (line 2)\n"
                + "CLIENT_SECRET=   # From tools/Client.java (line 3)\n"
                + "PASSWORD=   # From tools/beans.js (line 1)\n"
                + "API_TOKEN=   # From tools/setup.ps1 (line 1)\n```\n",
                "tools/Client.java", java.formatted("$API_KEY", "$CLIENT_SECRET"),
                "tools/beans.js", js.formatted("$PASSWORD"),
                "tools/setup.ps1", powershell.formatted("$API_TOKEN")), written(converted));
    }

    /**
     * A {@code key} attribute that names no credential leaves the {@code name} beside it to name one, as
     * {@code <add key="Label" name="password" value="…"/>} does, and a {@code key} that names one still does so
     * whatever the {@code name} says; with neither naming one, the value stays.
     */
    @Test
    void aNameAttributeNamesAValueWhenTheKeyBesideItNamesNone() throws Exception {
        var config = """
                <appSettings>
                  <add key="Label" name="password" value="%s"/>
                  <add key="ApiKey" name="Label" value="%s"/>
                  <add key="Title" name="caption" value="Tr0ub4dor3cap"/>
                </appSettings>
                """;
        var dir = skill("SKILL.md", HEAD, "tools/mixed.xml", config.formatted("Tr0ub4dor3mix", "Tr0ub4dor3key"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "tools/mixed.xml (line 2)"),
                new Declared("API_KEY", SECRET, "tools/mixed.xml (line 3)")), c.declared());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "PASSWORD=   # From tools/mixed.xml (line 2)\n"
                + "API_KEY=   # From tools/mixed.xml (line 3)\n```\n",
                "tools/mixed.xml", config.formatted("$PASSWORD", "$API_KEY")), written(converted));
    }

    /**
     * An attribute names a value in a file with no closing tag: an HTML fragment's {@code <input>}, a void element
     * written with no {@code />}, and a {@code .config} holding one self-closing {@code <add/>}.
     */
    @Test
    void anAttributeNamesAValueInAFileWithNoClosingTag() throws Exception {
        var config = "<add key=\"ApiKey\" value=\"%s\"/>\n";
        var fragment = """
                <input type="hidden" name="api_token" value="%s">
                <input type="submit" name="reset_password" value="Reset">
                """;
        var dir = skill("SKILL.md", HEAD, "tools/app.config", config.formatted("Tr0ub4dor3self"),
                "tools/hidden.html", fragment.formatted("Tr0ub4dor3void"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("API_KEY", SECRET, "tools/app.config (line 1)"),
                new Declared("API_TOKEN", SECRET, "tools/hidden.html (line 1)")), c.declared());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "API_KEY=   # From tools/app.config (line 1)\n"
                + "API_TOKEN=   # From tools/hidden.html (line 1)\n```\n",
                "tools/app.config", config.formatted("$API_KEY"),
                "tools/hidden.html", fragment.formatted("$API_TOKEN")), written(converted));
    }

    /**
     * Several words are one value only in an XML file, which a .config, a .wsdl or a file opening with an XML
     * declaration is too, whatever its name: the same element in a text file with none is left as it is.
     */
    @Test
    void anElementOfSeveralWordsIsAValueOnlyInAnXmlFile() throws Exception {
        var element = "<auth>\n  <password>%s</password>\n</auth>\n";
        var prolog = "<?xml version=\"1.0\"?>\n" + element;
        var dir = skill("SKILL.md", HEAD,
                "tools/notes.txt", element.formatted("correct horse notes"),
                "tools/request.soap", prolog.formatted("correct horse soap"),
                "tools/service.wsdl", element.formatted("correct horse wsdl"),
                "tools/web.config", element.formatted("correct horse config"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "tools/request.soap (line 3)"),
                new Declared("PASSWORD_2", SECRET, "tools/service.wsdl (line 2)"),
                new Declared("PASSWORD_3", SECRET, "tools/web.config (line 2)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/request.soap", "keys-replaced", List.of("PASSWORD"), null),
                new ValueFile("tools/service.wsdl", "keys-replaced", List.of("PASSWORD_2"), null),
                new ValueFile("tools/web.config", "keys-replaced", List.of("PASSWORD_3"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "PASSWORD=   # From tools/request.soap (line 3)\n"
                + "PASSWORD_2=   # From tools/service.wsdl (line 2)\n"
                + "PASSWORD_3=   # From tools/web.config (line 2)\n```\n",
                "tools/notes.txt", element.formatted("correct horse notes"),
                "tools/request.soap", prolog.formatted("$PASSWORD"),
                "tools/service.wsdl", element.formatted("$PASSWORD_2"),
                "tools/web.config", element.formatted("$PASSWORD_3")), written(converted));
    }

    /**
     * A script that builds XML writes an element's tags inside its string literals, so what lies between them is its
     * code: Python on one line or over three, Java, JavaScript with no space around its {@code +} and PHP's {@code .}
     * come back as they were, with nothing declared. A password written inside a literal's element is a value, as one
     * an assignment gives is.
     */
    @Test
    void aScriptBuildingAnXmlElementKeepsTheCodeBetweenItsTags() throws Exception {
        var py = """
                def body(pw):
                    return '<Password>' + pw + '</Password>'


                def envelope(pw):
                    xml = '<password>'
                    xml += pw
                    xml += '</password>'
                    return xml
                """;
        var java = """
                class Soap {
                    String body(String password) {
                        return "<password>" + password + "</password>";
                    }
                }
                """;
        var js = "const body = (token) => '<apiToken>'+token+'</apiToken>';\n";
        var php = "<?php\n$body = \"<password>\" . $pass . \"</password>\";\n";
        var login = "BODY = \"<password>%s</password>\"\n";
        var dir = skill("SKILL.md", HEAD,
                "tools/Soap.java", java,
                "tools/login.py", login.formatted("Tr0ub4dor3py"),
                "tools/soap.js", js,
                "tools/soap.php", php,
                "tools/soap.py", py);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "tools/login.py (line 1)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/login.py", "keys-replaced", List.of("PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(Check.keysReplaced("tools/login.py", List.of("PASSWORD"))), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION + "PASSWORD=   # From tools/login.py (line 1)\n```\n",
                "tools/Soap.java", java,
                "tools/login.py", login.formatted("$PASSWORD"),
                "tools/soap.js", js,
                "tools/soap.php", php,
                "tools/soap.py", py), written(converted));
    }

    /**
     * An element's text of several words in a document or SKILL.md describes the value rather than giving it, as an
     * API reference's SOAP example does, so both come back as they were with no check line; a one-word value in a
     * document's element is replaced, as one after a colon is.
     */
    @Test
    void anElementsDescriptionInADocumentIsNoValue() throws Exception {
        var skillMd = HEAD + "\nSend `<apiKey>API key from the dashboard</apiKey>` with each request.\n";
        var api = """
                # Login

                ```xml
                <Login>
                  <username>The account's user name</username>
                  <password>The account's password</password>
                </Login>
                ```

                It returns `<sessionToken>Token returned by Login</sessionToken>`.
                """;
        var sample = "# Sample\n\n```xml\n<password>%s</password>\n```\n";
        var dir = skill("SKILL.md", skillMd, "references/api.md", api,
                "references/sample.md", sample.formatted("Tr0ub4dor3doc"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "references/sample.md (line 4)")), c.declared());
        assertEquals(List.of(new ValueFile("references/sample.md", "keys-replaced", List.of("PASSWORD"), null)),
                c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", skillMd + SECTION + "PASSWORD=   # From references/sample.md (line 4)\n```\n",
                "references/api.md", api,
                "references/sample.md", sample.formatted("$PASSWORD")), written(converted));
    }

    /**
     * A MySQL option file, .cnf, reads as an INI file does: my.cnf's {@code [client]} password goes to the vault, one
     * holding only settings stays, and one JClaw cannot read as text is dropped with its check line.
     */
    @Test
    void aCnfFileIsReadAsAnIniFile() throws Exception {
        var server = "[mysqld]\nport = 3306\n";
        var dir = skill("SKILL.md", HEAD,
                "tools/my.cnf", "[client]\nuser = ops\npassword = correct horse battery\n",
                "tools/server.cnf", server);
        Files.write(dir.resolve("tools/replica.cnf"), utf16le("[client]\r\npassword = correcthorsebattery\r\n", false));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("SKILL_USER", SETTING, "tools/my.cnf (client.user)"),
                new Declared("PASSWORD", SECRET, "tools/my.cnf (client.password)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/my.cnf", "removed", List.of("SKILL_USER", "PASSWORD"), null),
                new ValueFile("tools/replica.cnf", "removed-undeclared", List.of(), "a binary file, which JClaw cannot read names from")),
                c.valueFiles());
        assertEquals(List.of(Check.dropped("tools/replica.cnf", "JClaw cannot read names from a binary file")), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "PASSWORD=   # From tools/my.cnf (client.password)\n"
                + "setting SKILL_USER=   # From tools/my.cnf (client.user)\n```\n",
                "tools/server.cnf", server), written(converted));
    }

    /**
     * A MySQL option file's bare option, as mysqldump's {@code quick} is, is a flag, flush or indented, since MySQL
     * strips the space before an option, and an {@code !includedir} line a directive. A flag is part of the file, so
     * a password JClaw cannot replace in place, as one of several words is, takes the file to the vault whole, flags
     * and all; one it can replace is replaced and the file kept. In an INI file an indented word continues the value
     * above it, as Python's configparser reads one, so such a file keeps its text and has its key replaced.
     */
    @Test
    void anOptionFilesFlagsGoToTheVaultWholeWithAPasswordJclawCannotReplace() throws Exception {
        var hosts = "[db]\ndb_password = %s\nhosts =\n    alpha\n    beta\n";
        var my = """
                [client]
                user = ops
                password = correct horse battery

                [mysqldump]
                quick
                quote-names
                max_allowed_packet = 16M

                !includedir /etc/mysql/conf.d/
                """;
        var dump = "[client]\nuser = ops\npassword = correct horse staple\n\n[mysqldump]\n  quick\n";
        var indented = "  [client]\n  password = correct horse indented\n  [mysqldump]\n  quick\n";
        var backup = "[client]\npassword = %s\n\n[mysqldump]\nquick\n";
        var dir = skill("SKILL.md", HEAD,
                "tools/backup.cnf", backup.formatted("Tr0ub4dor3bk"),
                "tools/dump.cnf", dump,
                "tools/hosts.ini", hosts.formatted("Tr0ub4dor3ini"),
                "tools/indented.cnf", indented,
                "tools/my.cnf", my);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("DUMP", SECRET, "tools/dump.cnf (the whole file)"),
                new Declared("INDENTED", SECRET, "tools/indented.cnf (the whole file)"),
                new Declared("MY", SECRET, "tools/my.cnf (the whole file)"),
                new Declared("PASSWORD", SECRET, "tools/backup.cnf (line 2)"),
                new Declared("DB_PASSWORD", SECRET, "tools/hosts.ini (line 2)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/dump.cnf", "removed", List.of("DUMP"), null),
                new ValueFile("tools/indented.cnf", "removed", List.of("INDENTED"), null),
                new ValueFile("tools/my.cnf", "removed", List.of("MY"), null),
                new ValueFile("tools/backup.cnf", "keys-replaced", List.of("PASSWORD"), null),
                new ValueFile("tools/hosts.ini", "keys-replaced", List.of("DB_PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "DUMP=   # From tools/dump.cnf (the whole file)\n"
                + "INDENTED=   # From tools/indented.cnf (the whole file)\n"
                + "MY=   # From tools/my.cnf (the whole file)\n"
                + "PASSWORD=   # From tools/backup.cnf (line 2)\n"
                + "DB_PASSWORD=   # From tools/hosts.ini (line 2)\n```\n",
                "tools/backup.cnf", backup.formatted("$PASSWORD"),
                "tools/hosts.ini", hosts.formatted("$DB_PASSWORD")), written(converted));
    }

    /**
     * An Ansible inventory's bare words are its hosts, which removing the file would lose: it keeps its groups and
     * has its password replaced in place, as any file holding more than values does.
     */
    @Test
    void anInventorysHostsStayAndItsPasswordIsReplacedInPlace() throws Exception {
        var inventory = """
                [all:vars]
                ansible_user=deploy
                ansible_password=%s

                [web]
                web1.example.com
                web2.example.com

                [db]
                db1.example.com
                """;
        var dir = skill("SKILL.md", HEAD, "tools/inventory.ini", inventory.formatted("Tr0ub4dor3ans"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("ANSIBLE_PASSWORD", SECRET, "tools/inventory.ini (line 3)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/inventory.ini", "keys-replaced", List.of("ANSIBLE_PASSWORD"), null)),
                c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION + "ANSIBLE_PASSWORD=   # From tools/inventory.ini (line 3)\n```\n",
                "tools/inventory.ini", inventory.formatted("$ANSIBLE_PASSWORD")), written(converted));
    }

    /**
     * A path to a key or a certificate file names where a key lives and is no value, however it is written: from a
     * variable as {@code $dir/private/ca.key.pem}, {@code ${dir}/…}, {@code $ENV::HOME/…} and {@code %CA_HOME%\…}
     * write one, from the root, a drive or the current folder. A CA's openssl.cnf holding no other value stays as it
     * is; one holding a password still goes to the vault.
     */
    @Test
    void anOpenSslConfigNamingItsKeyByAPathStays() throws Exception {
        var ca = """
                [ ca ]
                default_ca = CA_default

                [ CA_default ]
                dir = /root/ca
                certs = $dir/certs
                private_key = $dir/private/ca.key.pem
                certificate = $dir/certs/ca.cert.pem

                [ req ]
                default_bits = 2048
                distinguished_name = req_distinguished_name

                [ v3_ca ]
                subjectKeyIdentifier = hash
                authorityKeyIdentifier = keyid:always,issuer
                basicConstraints = critical, CA:true
                """;
        var absolute = """
                [ CA_default ]
                dir = /root/ca
                private_key = /root/ca/private/ca.key.pem
                certificate = /root/ca/certs/ca.cert.pem
                """;
        var forms = """
                [ braces ]
                private_key = ${dir}/private/ca.key.pem
                [ env ]
                private_key = $ENV::HOME/ca/ca.key
                [ windows ]
                private_key = %CA_HOME%\\private\\ca.key.pem
                [ drive ]
                private_key = C:\\ca\\ca.pfx
                [ relative ]
                private_key = ./private/ca.p8
                """;
        var dir = skill("SKILL.md", HEAD, "tools/absolute.cnf", absolute, "tools/forms.cnf", forms,
                "tools/openssl.cnf", ca, "tools/req.cnf", "[ req ]\noutput_password = Tr0ub4dor3ssl\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("OUTPUT_PASSWORD", SECRET, "tools/req.cnf (req.output_password)")),
                c.declared());
        assertEquals(List.of(new ValueFile("tools/req.cnf", "removed", List.of("OUTPUT_PASSWORD"), null)),
                c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "OUTPUT_PASSWORD=   # From tools/req.cnf (req.output_password)\n```\n",
                "tools/absolute.cnf", absolute, "tools/forms.cnf", forms, "tools/openssl.cnf", ca), written(converted));
    }

    /**
     * A password holding a slash after a {@code $}, as {@code $Xk9/aB3q7Zp} does, names no key file, so it is a value
     * wherever it is written: an INI file holding it goes to the vault, and a document's or a script's is replaced in
     * place. Nor is a password ending in a key file's extension a path when no folder comes before it.
     */
    @Test
    void aPasswordOfADollarAndASlashIsAValue() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "references/notes.md", "SMTP_PASSWORD=$Xk9/aB3q7Zd\nAPI_SECRET=Tr0ub4dor3.pem\n",
                "tools/app.ini", "[db]\npassword = $Xk9/aB3q7Zp\n",
                "tools/run.sh", "DB_PASSWORD='$Xk9/aB3q7Zs'\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "tools/app.ini (db.password)"),
                new Declared("SMTP_PASSWORD", SECRET, "references/notes.md (line 1)"),
                new Declared("API_SECRET", SECRET, "references/notes.md (line 2)"),
                new Declared("DB_PASSWORD", SECRET, "tools/run.sh (line 1)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/app.ini", "removed", List.of("PASSWORD"), null),
                new ValueFile("references/notes.md", "keys-replaced", List.of("SMTP_PASSWORD", "API_SECRET"), null),
                new ValueFile("tools/run.sh", "keys-replaced", List.of("DB_PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(Check.keysReplaced("tools/run.sh", List.of("DB_PASSWORD"))), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "PASSWORD=   # From tools/app.ini (db.password)\n"
                + "SMTP_PASSWORD=   # From references/notes.md (line 1)\n"
                + "API_SECRET=   # From references/notes.md (line 2)\n"
                + "DB_PASSWORD=   # From tools/run.sh (line 1)\n```\n",
                "references/notes.md", "SMTP_PASSWORD=$SMTP_PASSWORD\nAPI_SECRET=$API_SECRET\n",
                "tools/run.sh", "DB_PASSWORD='$DB_PASSWORD'\n"), written(converted));
    }

    /**
     * A document's element may quote its value, as {@code <password>"Tr0ub4dor3q"</password>} does, and it is still replaced;
     * a script's concatenation shown in a document is code, not a value; and a type such as {@code string} in a
     * credential element is a plain word, which a check names.
     */
    @Test
    void aDocumentsQuotedElementValueIsReplacedAndAPlainWordNamedInACheck() throws Exception {
        var quoted = "# Login\n\n```xml\n<password>%s</password>\n```\n";
        var concatenated = "# Build\n\n```js\nconst body = (token) => '<apiToken>'+token+'</apiToken>';\n```\n";
        var types = "# Types\n\n```xml\n<password>string</password>\n```\n";
        var dir = skill("SKILL.md", HEAD,
                "references/build.md", concatenated,
                "references/login.md", quoted.formatted("\"Tr0ub4dor3q\""),
                "references/types.md", types);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "references/login.md (line 4)")), c.declared());
        assertEquals(List.of(new ValueFile("references/login.md", "keys-replaced", List.of("PASSWORD"), null)),
                c.valueFiles());
        assertEquals(List.of(Check.warning(
                "references/types.md looks like it holds a value JClaw did not replace: check it.")), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION + "PASSWORD=   # From references/login.md (line 4)\n```\n",
                "references/build.md", concatenated,
                "references/login.md", quoted.formatted("$PASSWORD"),
                "references/types.md", types), written(converted));
    }

    /**
     * A comment or a processing instruction inside a credential element hides no value: the text around it is the
     * value, before it, after it or on both sides of it.
     */
    @Test
    void aCommentInsideAnElementHidesNoValue() throws Exception {
        var app = """
                <app>
                  <password><!-- prod --> %s</password>
                  <token>%s<!-- rotate --></token>
                  <secret><?vault keep?>%s</secret>
                  <apiKey>%s</apiKey>
                </app>
                """;
        var dir = skill("SKILL.md", HEAD, "tools/app.xml",
                app.formatted("Tr0ub4dor3cm", "Tr0ub4dor3tk", "Tr0ub4dor3pi", "Tr0ub<!-- split -->4dor3ak"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "tools/app.xml (line 2)"),
                new Declared("TOKEN", SECRET, "tools/app.xml (line 3)"),
                new Declared("SECRET", SECRET, "tools/app.xml (line 4)"),
                new Declared("API_KEY", SECRET, "tools/app.xml (line 5)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/app.xml", "keys-replaced",
                List.of("PASSWORD", "TOKEN", "SECRET", "API_KEY"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "PASSWORD=   # From tools/app.xml (line 2)\n"
                + "TOKEN=   # From tools/app.xml (line 3)\n"
                + "SECRET=   # From tools/app.xml (line 4)\n"
                + "API_KEY=   # From tools/app.xml (line 5)\n```\n",
                "tools/app.xml", app.formatted("$PASSWORD", "$TOKEN", "$SECRET", "$API_KEY")), written(converted));
    }

    /**
     * A data file that is neither a script nor a document but is not known as XML, as a SOAP request with no prolog
     * or a template of settings.xml is, keeps a credential element's text of several words, and a check names it.
     */
    @Test
    void aDataFilesElementOfSeveralWordsIsNamedInACheck() throws Exception {
        var element = "<auth>\n  <password>correct horse battery staple</password>\n</auth>\n";
        var dir = skill("SKILL.md", HEAD, "tools/request.soap", element, "tools/settings.xml.j2", element);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(), c.declared());
        assertEquals(List.of(), c.valueFiles());
        assertEquals(List.of(
                Check.warning("tools/request.soap looks like it holds a value JClaw did not replace: check it."),
                Check.warning("tools/settings.xml.j2 looks like it holds a value JClaw did not replace: check it.")),
                c.checks());
        assertEquals(Map.of("SKILL.md", HEAD, "tools/request.soap", element, "tools/settings.xml.j2", element),
                written(converted));
    }

    /**
     * A data file not known as XML that builds an element by concatenation, as a template's
     * {@code '<apiToken>'+token+'</apiToken>'} does, holds code between the tags: it stays with no check line.
     */
    @Test
    void aDataFilesConcatenatedElementIsCode() throws Exception {
        var body = "{% set body = '<apiToken>'+token+'</apiToken>' %}\n";
        var dir = skill("SKILL.md", HEAD, "tools/body.j2", body, "tools/request.soap", "'<password>' + pw + '</password>'\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(), c.declared());
        assertEquals(List.of(), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD, "tools/body.j2", body,
                "tools/request.soap", "'<password>' + pw + '</password>'\n"), written(converted));
    }

    /**
     * A CDATA section beside an element's text, after it or before it, is part of the value, and a comment holding a
     * parenthesis inside the text is no code: each value is replaced whole.
     */
    @Test
    void aCdataSectionOrACommentBesideAnElementsTextIsPartOfItsValue() throws Exception {
        var app = "<app>\n  <password>%s</password>\n  <passphrase>%s</passphrase>\n  <secret>%s</secret>\n</app>\n";
        var dir = skill("SKILL.md", HEAD, "tools/app.xml",
                app.formatted("Tr0ub<![CDATA[4dor3cd]]>", "<![CDATA[Tr0ub]]>4dor3cf", "Tr0ub<!-- (prod) -->4dor3pp"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "tools/app.xml (line 2)"),
                new Declared("PASSPHRASE", SECRET, "tools/app.xml (line 3)"),
                new Declared("SECRET", SECRET, "tools/app.xml (line 4)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/app.xml", "keys-replaced", List.of("PASSWORD", "PASSPHRASE", "SECRET"),
                null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "PASSWORD=   # From tools/app.xml (line 2)\n"
                + "PASSPHRASE=   # From tools/app.xml (line 3)\n"
                + "SECRET=   # From tools/app.xml (line 4)\n```\n",
                "tools/app.xml", app.formatted("$PASSWORD", "$PASSPHRASE", "$SECRET")), written(converted));
    }

    /**
     * A corpus's {@code <token>} holds a word, and a page's cursor, as S3's {@code <NextContinuationToken>} is, names
     * where a listing goes on: neither is a key, so both files stay with nothing declared, while a bare
     * {@code <token>} holding a key's letters and digits is replaced.
     */
    @Test
    void aCorpusWordOrAPagingCursorIsNoValue() throws Exception {
        var corpus = "<s>\n  <token>New York</token>\n  <token>don't</token>\n  <token>said</token>\n</s>\n";
        var list = """
                <ListBucketResult>
                  <NextContinuationToken>1ueGcxLPRx1Tr/XYExHnhbYLgveDs2J/wm36Hy4vbOwM=</NextContinuationToken>
                  <nextToken>AAMA-EFRSURBSGlqZ0Nz</nextToken>
                  <pageToken>CgwI4Kq7BhC4</pageToken>
                </ListBucketResult>
                """;
        var session = "<session>\n  <token>%s</token>\n</session>\n";
        var dir = skill("SKILL.md", HEAD, "tools/corpus.xml", corpus, "tools/fixtures/list.xml", list,
                "tools/session.xml", session.formatted("Tr0ub4dor3ss"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("TOKEN", SECRET, "tools/session.xml (line 2)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/session.xml", "keys-replaced", List.of("TOKEN"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION + "TOKEN=   # From tools/session.xml (line 2)\n```\n",
                "tools/corpus.xml", corpus, "tools/fixtures/list.xml", list,
                "tools/session.xml", session.formatted("$TOKEN")), written(converted));
    }

    /**
     * A credential's element written inside another's text, in a CDATA section or a comment, is part of the outer
     * value, which is replaced whole; inside an element holding no value, as a reference, it is read on its own.
     */
    @Test
    void aCredentialsElementInsideAnothersTextIsPartOfItsValue() throws Exception {
        var app = """
                <app>
                  <password><![CDATA[%s]]></password>
                  <secret>%s</secret>
                  <passphrase>${PW}<!-- <token>%s</token> --></passphrase>
                </app>
                """;
        var dir = skill("SKILL.md", HEAD, "tools/app.xml",
                app.formatted("<token>abc12345</token>", "Tr0ub<!-- <token>xyz12345</token> -->4dor3", "old98765"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "tools/app.xml (line 2)"),
                new Declared("SECRET", SECRET, "tools/app.xml (line 3)"),
                new Declared("TOKEN", SECRET, "tools/app.xml (line 4)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/app.xml", "keys-replaced", List.of("PASSWORD", "SECRET", "TOKEN"),
                null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "PASSWORD=   # From tools/app.xml (line 2)\n"
                + "SECRET=   # From tools/app.xml (line 3)\n"
                + "TOKEN=   # From tools/app.xml (line 4)\n```\n",
                "tools/app.xml", app.formatted("$PASSWORD", "$SECRET", "$TOKEN")), written(converted));
    }

    /** An element holding nothing but empty CDATA sections and comments holds no value, in a script as in XML. */
    @Test
    void anElementOfEmptyCdataSectionsHoldsNoValue() throws Exception {
        var script = "x = '<password><![CDATA[]]><![CDATA[]]></password>'\n";
        var xml = "<app>\n  <password><![CDATA[]]><!-- unset --><![CDATA[ ]]></password>\n</app>\n";
        var dir = skill("SKILL.md", HEAD, "tools/app.xml", xml, "tools/run.py", script);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(), c.declared());
        assertEquals(List.of(), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD, "tools/app.xml", xml, "tools/run.py", script), written(converted));
    }

    /**
     * An element's value JClaw cannot tell from an expression, as a password holding a parenthesis is, stays where it
     * is and a check names its file, since rewriting an expression would break the file; MSBuild's
     * {@code $(DbPassword)} names a property and is no value.
     */
    @Test
    void anElementsValueJclawCannotTellFromAnExpressionIsNamedInACheck() throws Exception {
        var pom = "<project>\n  <properties>\n    <db.password>Pa(ss)w0rd!</db.password>\n  </properties>\n</project>\n";
        var csproj = """
                <Project>
                  <PropertyGroup>
                    <Password>$(DbPassword)</Password>
                  </PropertyGroup>
                </Project>
                """;
        var dir = skill("SKILL.md", HEAD, "tools/app.csproj", csproj, "tools/pom.xml", pom);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(), c.declared());
        assertEquals(List.of(), c.valueFiles());
        assertEquals(List.of(Check.warning("tools/pom.xml looks like it holds a value JClaw did not replace: check it.")),
                c.checks());
        assertEquals(Map.of("SKILL.md", HEAD, "tools/app.csproj", csproj, "tools/pom.xml", pom), written(converted));
    }

    /**
     * A format specifier is where a script puts a value, not a value, between a credential's tags as
     * {@code sprintf('<password>%1$s</password>', $pw)} writes one or beside a password's name: each script stays.
     */
    @Test
    void aFormatSpecifierIsNoValue() throws Exception {
        var php = "<?php\n$body = sprintf('<password>%1$s</password>', $pw);\n";
        var java = """
                class Login {
                  String body(String t) {
                    return String.format("<token>%1$s</token>", t);
                  }
                }
                """;
        var py = "PASSWORD = '%-12s'\nbody = '<secret>%.8s</secret>' % key\n";
        var dir = skill("SKILL.md", HEAD, "tools/Login.java", java, "tools/login.php", php, "tools/run.py", py);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(), c.declared());
        assertEquals(List.of(), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD, "tools/Login.java", java, "tools/login.php", php, "tools/run.py", py),
                written(converted));
    }

    /**
     * A translation's element names a field in its own words, as {@code <password>Mot de passe</password>} does: it
     * stays and a check names the file, as a JSON translation's label does, while the same text in any other XML file
     * is a passphrase.
     */
    @Test
    void anXmlTranslationsLabelStaysAndACheckNamesIt() throws Exception {
        var labels = """
                <?xml version="1.0"?>
                <labels>
                  <password>%s</password>
                  <title>Connexion</title>
                </labels>
                """;
        var dir = skill("SKILL.md", HEAD, "tools/app.xml", labels.formatted("Mot de passe"),
                "tools/i18n/fr.xml", labels.formatted("Mot de passe"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "tools/app.xml (line 3)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/app.xml", "keys-replaced", List.of("PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(Check.warning("tools/i18n/fr.xml looks like it holds a value JClaw did not replace: check it.")),
                c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION + "PASSWORD=   # From tools/app.xml (line 3)\n```\n",
                "tools/app.xml", labels.formatted("$PASSWORD"), "tools/i18n/fr.xml", labels.formatted("Mot de passe")),
                written(converted));
    }

    /**
     * An inventory's host written as an address, with or without its port, is a flag as a host's name is: a password
     * JClaw cannot replace takes the file to the vault whole, and one it can is replaced in place.
     */
    @Test
    void anInventorysAddressedHostsAreFlagsAsNamedOnesAre() throws Exception {
        var inventory = "[web]\n10.0.0.5\n10.0.0.6:2222\n\n[web:vars]\nansible_password=%s\n";
        var dir = skill("SKILL.md", HEAD, "tools/hosts.ini", inventory.formatted("correct horse battery"),
                "tools/inventory.ini", inventory.formatted("Tr0ub4dor3ip"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("HOSTS", SECRET, "tools/hosts.ini (the whole file)"),
                new Declared("ANSIBLE_PASSWORD", SECRET, "tools/inventory.ini (line 6)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/hosts.ini", "removed", List.of("HOSTS"), null),
                new ValueFile("tools/inventory.ini", "keys-replaced", List.of("ANSIBLE_PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "HOSTS=   # From tools/hosts.ini (the whole file)\n"
                + "ANSIBLE_PASSWORD=   # From tools/inventory.ini (line 6)\n```\n",
                "tools/inventory.ini", inventory.formatted("$ANSIBLE_PASSWORD")), written(converted));
    }

    /**
     * A credential an inventory's host line sets unquoted, as {@code web1 ansible_password=…} does, is one word, as
     * Ansible splits the line: it is replaced in place, and the host, its other variables and the file's groups stay.
     */
    @Test
    void anInventoryHostLinesUnquotedCredentialIsReplacedInPlace() throws Exception {
        var inventory = """
                [web]
                web1.example.com ansible_host=10.0.0.5 ansible_password=%s ansible_port=2222
                web2.example.com

                [db]
                10.0.0.6:2222 ansible_user=dbadmin db_token=%s

                [web:vars]
                ansible_user=deploy
                """;
        var dir = skill("SKILL.md", HEAD, "tools/inventory.ini", inventory.formatted("Tr0ub4dor3web", "Tr0ub4dor3tok"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("ANSIBLE_PASSWORD", SECRET, "tools/inventory.ini (line 2)"),
                new Declared("DB_TOKEN", SECRET, "tools/inventory.ini (line 6)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/inventory.ini", "keys-replaced", List.of("ANSIBLE_PASSWORD", "DB_TOKEN"),
                null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "ANSIBLE_PASSWORD=   # From tools/inventory.ini (line 2)\n"
                + "DB_TOKEN=   # From tools/inventory.ini (line 6)\n```\n",
                "tools/inventory.ini", inventory.formatted("$ANSIBLE_PASSWORD", "$DB_TOKEN")), written(converted));
    }

    /**
     * A credential an inventory's host line sets in quotes is the quotes' whole text, as Ansible splits the line, so a
     * password of several words is replaced in place, in double quotes or single, and the quotes stay around its name.
     */
    @Test
    void anInventoryHostLinesQuotedCredentialOfSeveralWordsIsReplacedInPlace() throws Exception {
        var inventory = """
                [web]
                web1.example.com ansible_user=deploy ansible_become_password="%s" ansible_port=2222
                web2.example.com ansible_password='%s'
                web3.example.com

                [web:vars]
                ansible_connection=ssh
                """;
        var dir = skill("SKILL.md", HEAD,
                "tools/inventory.ini", inventory.formatted("correct horse battery", "battery staple horse"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("ANSIBLE_BECOME_PASSWORD", SECRET, "tools/inventory.ini (line 2)"),
                new Declared("ANSIBLE_PASSWORD", SECRET, "tools/inventory.ini (line 3)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/inventory.ini", "keys-replaced",
                List.of("ANSIBLE_BECOME_PASSWORD", "ANSIBLE_PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "ANSIBLE_BECOME_PASSWORD=   # From tools/inventory.ini (line 2)\n"
                + "ANSIBLE_PASSWORD=   # From tools/inventory.ini (line 3)\n```\n",
                "tools/inventory.ini", inventory.formatted("$ANSIBLE_BECOME_PASSWORD", "$ANSIBLE_PASSWORD")),
                written(converted));
    }

    /**
     * Variables a host line sets that hold no credential leave the inventory as it is: an address, a port, a user, a
     * key file's path, with or without an extension or a space, a quoted phrase beside a name that is no
     * credential's, even one the redactor masks, as {@code password_policy} and {@code vault_token_hint} are, and a
     * reference to an Ansible Vault variable.
     */
    @Test
    void anInventoryHostLinesVariablesHoldingNoCredentialLeaveItUnchanged() throws Exception {
        var inventory = """
                [web]
                web1.example.com ansible_host=10.0.0.5 ansible_port=2222 ansible_user=deploy
                web2.example.com ansible_ssh_private_key_file=~/.ssh/deploy.pem motd="welcome to web two"
                web3.example.com ansible_ssh_private_key_file=~/.ssh/id_rsa
                web4.example.com ansible_ssh_private_key_file=/home/ops/.ssh/id_ed25519
                web5.example.com ansible_ssh_private_key_file="/home/me/my keys/deploy.pem"
                web6.example.com password_policy="at least twelve chars" vault_token_hint="ask the ops team"
                10.0.0.7:2222 ansible_become_password="{{ vault_become_password }}" # from the vault

                [db]
                db1.example.com
                """;
        var dir = skill("SKILL.md", HEAD, "tools/inventory.ini", inventory);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(), c.declared());
        assertEquals(List.of(), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD, "tools/inventory.ini", inventory), written(converted));
    }

    /**
     * A password a host line sets that JClaw cannot tell from a word, as a group's variables can set one, takes the
     * inventory to the vault whole, its hosts and groups with it, while one it can tell is replaced in place.
     */
    @Test
    void anInventoryHostLinesPasswordOfOneWordTakesItToTheVaultWhole() throws Exception {
        var inventory = "[web]\nweb1.example.com ansible_password=%s ansible_port=2222  # staging\nweb2.example.com\n";
        var dir = skill("SKILL.md", HEAD, "tools/hosts.ini", inventory.formatted("hunter"),
                "tools/inventory.ini", inventory.formatted("hunter2"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("HOSTS", SECRET, "tools/hosts.ini (the whole file)"),
                new Declared("ANSIBLE_PASSWORD", SECRET, "tools/inventory.ini (line 2)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/hosts.ini", "removed", List.of("HOSTS"), null),
                new ValueFile("tools/inventory.ini", "keys-replaced", List.of("ANSIBLE_PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "HOSTS=   # From tools/hosts.ini (the whole file)\n"
                + "ANSIBLE_PASSWORD=   # From tools/inventory.ini (line 2)\n```\n",
                "tools/inventory.ini", inventory.formatted("$ANSIBLE_PASSWORD")), written(converted));
    }

    /**
     * Ansible's older names for a password, {@code ansible_become_pass}, {@code ansible_ssh_pass} and
     * {@code ansible_sudo_pass}, are a password's as {@code ansible_password} is, on a host line or under a group's
     * vars: replaced in place where JClaw can replace it, the inventory taken to the vault whole where it cannot.
     */
    @Test
    void anInventorysPasswordUnderAnsiblesPassNamesGoesToTheVaultAsAnsiblePasswordsDoes() throws Exception {
        var inventory = """
                [web]
                web1.example.com ansible_become_pass=%s ansible_port=2222
                web2.example.com ansible_sudo_pass="%s"

                [all:vars]
                ansible_ssh_pass=%s
                """;
        var hosts = "[web]\nweb1.example.com ansible_become_pass=hunter\n";
        var dir = skill("SKILL.md", HEAD, "tools/hosts.ini", hosts,
                "tools/inventory.ini", inventory.formatted("Tr0ub4dor3x", "correct horse battery", "Tr0ub4dor3y"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("HOSTS", SECRET, "tools/hosts.ini (the whole file)"),
                new Declared("ANSIBLE_BECOME_PASS", SECRET, "tools/inventory.ini (line 2)"),
                new Declared("ANSIBLE_SUDO_PASS", SECRET, "tools/inventory.ini (line 3)"),
                new Declared("ANSIBLE_SSH_PASS", SECRET, "tools/inventory.ini (line 6)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/hosts.ini", "removed", List.of("HOSTS"), null),
                new ValueFile("tools/inventory.ini", "keys-replaced",
                        List.of("ANSIBLE_BECOME_PASS", "ANSIBLE_SUDO_PASS", "ANSIBLE_SSH_PASS"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "HOSTS=   # From tools/hosts.ini (the whole file)\n"
                + "ANSIBLE_BECOME_PASS=   # From tools/inventory.ini (line 2)\n"
                + "ANSIBLE_SUDO_PASS=   # From tools/inventory.ini (line 3)\n"
                + "ANSIBLE_SSH_PASS=   # From tools/inventory.ini (line 6)\n```\n",
                "tools/inventory.ini", inventory.formatted("$ANSIBLE_BECOME_PASS", "$ANSIBLE_SUDO_PASS", "$ANSIBLE_SSH_PASS")),
                written(converted));
    }

    /**
     * An inventory with no extension, as Ansible's are often named {@code hosts} or {@code inventory}, is read as the
     * same file named {@code inventory.ini} is: its password replaced in place where JClaw can replace it, the whole
     * file taken to the vault where it cannot, as a password of several words unquoted is.
     */
    @Test
    void anInventoryWithNoExtensionIsReadAsTheSameFileNamedInventoryIniIs() throws Exception {
        var hosts = """
                [web]
                web1.example.com ansible_password="correct horse battery"

                [all:vars]
                ansible_become_password=correct horse staple
                """;
        var inventory = """
                [all:vars]
                ansible_user=deploy
                ansible_password=%s

                [web]
                web1.example.com
                web2.example.com ansible_port=2222
                """;
        var dir = skill("SKILL.md", HEAD, "tools/hosts", hosts,
                "tools/inventory", inventory.formatted("Tr0ub4dor3ans"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("HOSTS", SECRET, "tools/hosts (the whole file)"),
                new Declared("ANSIBLE_PASSWORD", SECRET, "tools/inventory (line 3)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/hosts", "removed", List.of("HOSTS"), null),
                new ValueFile("tools/inventory", "keys-replaced", List.of("ANSIBLE_PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "HOSTS=   # From tools/hosts (the whole file)\n"
                + "ANSIBLE_PASSWORD=   # From tools/inventory (line 3)\n```\n",
                "tools/inventory", inventory.formatted("$ANSIBLE_PASSWORD")), written(converted));
    }

    /**
     * A file with no extension is one of {@code [group]}s, an inventory used as it is from tools/, only when it opens
     * with a group's header and reads as such a file setting a variable. A README's prose reads as none, even below a
     * {@code [link]} line; headers over bare words could as well be a README's contents as an inventory's hosts; and
     * {@code NAME=value} lines before the first header are no INI file's: each stays a document, in references/.
     */
    @Test
    void aFileWithNoExtensionIsAnInventoryOnlyWhenItOpensWithAGroupAndSetsAVariable() throws Exception {
        var hosts = "# staging\n[web]\nweb1.example.com\nweb2.example.com ansible_port=2222\n\n[db:children]\nweb\n";
        var readme = "[link]\nSee the playbook for what each host runs.\n";
        var contents = "[Contents]\nInstallation\nUsage\n";
        var defaults = "level=2\n\n[extra]\nmode=fast\n";
        var dir = skill("SKILL.md", HEAD, "hosts", hosts, "README", readme, "contents", contents, "defaults", defaults);

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Moved("README", "references/README.md", 1, false, null),
                new Moved("contents", "references/contents.md", 1, false, null),
                new Moved("defaults", "references/defaults.md", 1, false, null),
                new Moved("hosts", "tools/hosts", 1, false, null)), converted.conversion().moved());
        assertEquals(Map.of("SKILL.md", HEAD, "tools/hosts", hosts, "references/README.md", readme,
                "references/contents.md", contents, "references/defaults.md", defaults), written(converted));
    }

    /**
     * Hosts an inventory lists before its first group, which Ansible puts in its {@code ungrouped} group, are hosts as a
     * group's are, with an extension or none: a password JClaw can replace is replaced in place, and one it cannot, as
     * one of several words unquoted is, takes the inventory to the vault whole, its hosts and groups with it.
     */
    @Test
    void anInventorysHostsBeforeItsFirstGroupAreReadAsAGroupsHostsAre() throws Exception {
        var ini = """
                mail.example.com
                web1.example.com ansible_port=2222

                [web]
                web2.example.com

                [all:vars]
                ansible_become_password=correct horse staple
                """;
        var hosts = "web1.example.com ansible_password=\"%s\"\nmail.example.com\n\n[db]\ndb1.example.com\n";
        var staging = "mail.example.com\n\n[web]\nweb1.example.com\n\n[web:vars]\nansible_password=correct horse battery\n";
        var dir = skill("SKILL.md", HEAD, "tools/hosts", hosts.formatted("correct horse battery"),
                "tools/hosts.ini", ini, "tools/staging", staging);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("HOSTS", SECRET, "tools/hosts.ini (the whole file)"),
                new Declared("STAGING", SECRET, "tools/staging (the whole file)"),
                new Declared("ANSIBLE_PASSWORD", SECRET, "tools/hosts (line 1)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/hosts.ini", "removed", List.of("HOSTS"), null),
                new ValueFile("tools/staging", "removed", List.of("STAGING"), null),
                new ValueFile("tools/hosts", "keys-replaced", List.of("ANSIBLE_PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "HOSTS=   # From tools/hosts.ini (the whole file)\n"
                + "STAGING=   # From tools/staging (the whole file)\n"
                + "ANSIBLE_PASSWORD=   # From tools/hosts (line 1)\n```\n",
                "tools/hosts", hosts.formatted("$ANSIBLE_PASSWORD")), written(converted));
    }

    /**
     * A file with no extension that lists hosts before its first group is an inventory, used as it is from tools/,
     * when it reads as Ansible's: a host line sets variables, or a group's header names its vars or children. Bare
     * words over a section setting a value could as well be a README's contents as an inventory's hosts, and prose
     * reads as no inventory line: each stays a document, in references/.
     */
    @Test
    void aFileWithNoExtensionListingHostsBeforeItsFirstGroupIsAnInventoryWhenItReadsAsOne() throws Exception {
        var staging = "mail.example.com\nweb1.example.com ansible_port=2222\n\n[web]\nweb2.example.com\n";
        var production = "mail.example.com\n\n[web]\nweb1.example.com\n\n[web:vars]\nansible_port=2222\n";
        var readme = "Overview\n\n[link]\nSee the playbook for what each host runs.\n";
        var contents = "Installation\nUsage\n\n[extra]\nmode=fast\n";
        var dir = skill("SKILL.md", HEAD, "staging", staging, "production", production, "README", readme,
                "contents", contents);

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Moved("README", "references/README.md", 1, false, null),
                new Moved("contents", "references/contents.md", 1, false, null),
                new Moved("production", "tools/production", 1, false, null),
                new Moved("staging", "tools/staging", 1, false, null)), converted.conversion().moved());
        assertEquals(Map.of("SKILL.md", HEAD, "tools/staging", staging, "tools/production", production,
                "references/README.md", readme, "references/contents.md", contents), written(converted));
    }

    /**
     * A MySQL option file or another INI file with a bare word before its first section is no inventory, however its
     * sections read: nothing in it reads as Ansible's, so it stays a file that holds more than values, its password
     * replaced in place where JClaw can find it.
     */
    @Test
    void anOptionOrIniFileWithABareWordBeforeItsFirstSectionIsNoInventory() throws Exception {
        var my = "quick\n[client]\nuser = ops\npassword = %s\n";
        var app = "debug\n\n[db]\nhost = db1.example.com\npassword = %s\n";
        var dir = skill("SKILL.md", HEAD, "tools/app.ini", app.formatted("Tr0ub4dor3app"),
                "tools/my.cnf", my.formatted("Tr0ub4dor3cnf"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "tools/app.ini (line 5)"),
                new Declared("PASSWORD_2", SECRET, "tools/my.cnf (line 4)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/app.ini", "keys-replaced", List.of("PASSWORD"), null),
                new ValueFile("tools/my.cnf", "keys-replaced", List.of("PASSWORD_2"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "PASSWORD=   # From tools/app.ini (line 5)\n"
                + "PASSWORD_2=   # From tools/my.cnf (line 4)\n```\n",
                "tools/app.ini", app.formatted("$PASSWORD"), "tools/my.cnf", my.formatted("$PASSWORD_2")),
                written(converted));
    }

    /**
     * A host written as a range, as {@code web[01:03]}, {@code db-[a:f]} or {@code app[01:10:2]} is, and a host line
     * written indented, since Ansible strips each line it reads, are host lines as a plain name is: a quoted password
     * of several words on one is replaced in place, and one of one word takes the inventory to the vault whole.
     */
    @Test
    void anInventorysRangedOrIndentedHostLineIsReadAsAPlainOneIs() throws Exception {
        var inventory = """
                [web]
                web[01:03].example.com ansible_password="%s"
                  web9.example.com ansible_become_password="%s" ansible_port=22
                  web10.example.com
                app[01:10:2].example.com

                [all:children]
                web
                """;
        var hosts = "[db]\n  db-[a:f].example.com ansible_password=hunter ansible_port=22\n  db9.example.com\n";
        var dir = skill("SKILL.md", HEAD, "tools/hosts.ini", hosts,
                "tools/inventory.ini", inventory.formatted("correct horse battery", "battery staple horse"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("HOSTS", SECRET, "tools/hosts.ini (the whole file)"),
                new Declared("ANSIBLE_PASSWORD", SECRET, "tools/inventory.ini (line 2)"),
                new Declared("ANSIBLE_BECOME_PASSWORD", SECRET, "tools/inventory.ini (line 3)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/hosts.ini", "removed", List.of("HOSTS"), null),
                new ValueFile("tools/inventory.ini", "keys-replaced",
                        List.of("ANSIBLE_PASSWORD", "ANSIBLE_BECOME_PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "HOSTS=   # From tools/hosts.ini (the whole file)\n"
                + "ANSIBLE_PASSWORD=   # From tools/inventory.ini (line 2)\n"
                + "ANSIBLE_BECOME_PASSWORD=   # From tools/inventory.ini (line 3)\n```\n",
                "tools/inventory.ini", inventory.formatted("$ANSIBLE_PASSWORD", "$ANSIBLE_BECOME_PASSWORD")),
                written(converted));
    }

    /**
     * An inventory saved with Windows line ends reads as one with Unix line ends does: a quoted password on a host line
     * ending in a comment is replaced in place, the line ends kept.
     */
    @Test
    void anInventoryHostLineWithWindowsLineEndsIsReadAsWithUnixOnes() throws Exception {
        var inventory = "[web]\r\nweb1.example.com ansible_password=\"%s\" # prod\r\nweb2.example.com\r\n";
        var dir = skill("SKILL.md", HEAD, "tools/inventory.ini", inventory.formatted("correct horse battery"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("ANSIBLE_PASSWORD", SECRET, "tools/inventory.ini (line 2)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/inventory.ini", "keys-replaced", List.of("ANSIBLE_PASSWORD"), null)),
                c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION + "ANSIBLE_PASSWORD=   # From tools/inventory.ini (line 2)\n```\n",
                "tools/inventory.ini", inventory.formatted("$ANSIBLE_PASSWORD")), written(converted));
    }

    /**
     * Ansible splits a host line as a shell would, so a backslash escapes a quote inside double quotes and a space
     * outside them, and a word quoting only part of itself is one word: a password written any of these ways is the
     * variable's whole value, and is replaced in place.
     */
    @Test
    void anInventoryHostLinesPasswordHoldingAnEscapeOrInnerQuotesIsReplacedInPlace() throws Exception {
        var inventory = """
                [web]
                web1.example.com ansible_password="%s" ansible_port=22
                web2.example.com ansible_become_password=%s
                web3.example.com db_password=%s ansible_port=22
                web4.example.com
                """;
        var dir = skill("SKILL.md", HEAD, "tools/inventory.ini",
                inventory.formatted("correct \\\"horse\\\" battery", "correct\\ horse\\ staple", "pa\"ss wo\"rd"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("ANSIBLE_PASSWORD", SECRET, "tools/inventory.ini (line 2)"),
                new Declared("ANSIBLE_BECOME_PASSWORD", SECRET, "tools/inventory.ini (line 3)"),
                new Declared("DB_PASSWORD", SECRET, "tools/inventory.ini (line 4)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/inventory.ini", "keys-replaced",
                List.of("ANSIBLE_PASSWORD", "ANSIBLE_BECOME_PASSWORD", "DB_PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "ANSIBLE_PASSWORD=   # From tools/inventory.ini (line 2)\n"
                + "ANSIBLE_BECOME_PASSWORD=   # From tools/inventory.ini (line 3)\n"
                + "DB_PASSWORD=   # From tools/inventory.ini (line 4)\n```\n",
                "tools/inventory.ini", inventory.formatted("$ANSIBLE_PASSWORD", "$ANSIBLE_BECOME_PASSWORD", "$DB_PASSWORD")),
                written(converted));
    }

    /**
     * An XML file named config or settings holds values only when an element in it names a credential, as Maven's
     * settings.xml does: a Jenkins job's config.xml or an Android settings.xml holding none stays as it is, while a
     * config.xml holding a password goes to the vault whole.
     */
    @Test
    void anXmlConfigGoesToTheVaultOnlyWhenItHoldsACredential() throws Exception {
        var job = """
                <project>
                  <description>Nightly build</description>
                  <builders>
                    <hudson.tasks.Shell>
                      <command>make test</command>
                    </hudson.tasks.Shell>
                  </builders>
                </project>
                """;
        var prefs = """
                <PreferenceScreen xmlns:android="http://schemas.android.com/apk/res/android">
                  <SwitchPreference android:key="sync" android:title="Sync"/>
                </PreferenceScreen>
                """;
        var dir = skill("SKILL.md", HEAD,
                "tools/app/config.xml", "<config>\n  <password>correct horse battery</password>\n</config>\n",
                "tools/job/config.xml", job,
                "tools/res/xml/settings.xml", prefs);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("CONFIG", SECRET, "tools/app/config.xml (the whole file)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/app/config.xml", "removed", List.of("CONFIG"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION + "CONFIG=   # From tools/app/config.xml (the whole file)\n```\n",
                "tools/job/config.xml", job, "tools/res/xml/settings.xml", prefs), written(converted));
    }

    /**
     * An editor's backup ending in {@code ~} never reaches the library, whatever it copies: it is left out with the
     * editor's other files, so a password.txt~ takes its value nowhere.
     */
    @Test
    void anEditorsBackupEndingInATildeIsLeftOut() throws Exception {
        var dir = skill("SKILL.md", HEAD, "tools/api_token.txt~", "Tr0ub4dor3tl\n",
                "tools/prices.csv~", "model,price\nsonnet,3\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(), c.declared());
        assertEquals(List.of(), c.valueFiles());
        assertEquals(List.of(new LeftOut("tools/api_token.txt~", "editor settings"),
                new LeftOut("tools/prices.csv~", "editor settings")), c.leftOut());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD), written(converted));
    }

    /**
     * A key store is dropped with its check line wherever it sits, as a .p12 is: KeePass's .kdbx and .kdb, Bouncy
     * Castle's .bks in any case, a .pkcs12 and a GnuPG .gpg among them. Another binary file, such as a picture, says
     * nothing.
     */
    @Test
    void aKeyStoreJclawCannotReadIsDroppedWithItsCheckLine() throws Exception {
        var dir = skill("SKILL.md", HEAD);
        Files.createDirectories(dir.resolve("tools"));
        var binary = new byte[]{0x03, (byte) 0xD9, (byte) 0xA2, (byte) 0x9A, 0x67, (byte) 0xFB, 0x4B, (byte) 0xB5, 0};
        var stores = List.of("tools/client.pkcs12", "tools/legacy.kdb", "tools/release.gpg", "tools/trust.BKS", "vault.kdbx");
        for (var path : stores) Files.write(dir.resolve(path), binary);
        var png = new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0, 0, 0, 0x0D};
        Files.write(dir.resolve("tools/logo.png"), png);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        var binaryFile = "a binary file, which JClaw cannot read names from";
        var cannot = "JClaw cannot read names from a binary file";
        assertEquals(List.of(), c.declared());
        assertEquals(stores.stream().map(p -> new ValueFile(p, "removed-undeclared", List.of(), binaryFile)).toList(),
                c.valueFiles());
        assertEquals(stores.stream().map(p -> Check.dropped(p, cannot)).toList(), c.checks());
        assertEquals(List.of("SKILL.md", "tools/logo.png"), List.copyOf(converted.files().keySet()));
        assertTrue(c.oldFormat(), "a library copy holding one is marked");
    }

    /**
     * A key store over the 2 MB JClaw reads is dropped too, though its start reads as text, as an ASCII-armored .gpg
     * does: any other text that large is kept with a check, and a key store never is.
     */
    @Test
    void aKeyStoreTooLargeToReadIsDroppedThoughItsStartReadsAsText() throws Exception {
        var dir = skill("SKILL.md", HEAD);
        Files.createDirectories(dir.resolve("tools"));
        var armored = new byte[2 * 1024 * 1024 + 1];
        Arrays.fill(armored, (byte) 'A');
        var header = "-----BEGIN PGP MESSAGE-----\n".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(header, 0, armored, 0, header.length);
        var stores = List.of("tools/archive.gpg", "tools/client.pkcs12", "tools/legacy.kdb", "tools/trust.bks",
                "tools/vault.kdbx");
        for (var path : stores) Files.write(dir.resolve(path), armored);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(), c.declared());
        assertEquals(stores.stream().map(p -> new ValueFile(p, "removed-undeclared", List.of(), "too large to read"))
                .toList(), c.valueFiles());
        assertEquals(stores.stream().map(p -> Check.dropped(p, "JClaw does not read a file this large")).toList(),
                c.checks());
        assertEquals(List.of("SKILL.md"), List.copyOf(converted.files().keySet()));
    }

    /**
     * A made-up armored body: GnuPG's --armor wraps its radix-64 at 64 characters a line, and its last line holds
     * {@code Your}, as a key's radix-64 can, which must not read as a placeholder's word.
     */
    private static final List<String> PGP_BODY = List.of(
            "vGjbULNpOVRQnCmzuWQB9b8c6aCoQa0tOxn2QnSP9CDnwfQnZStB+ReZYzO7ztIi",
            "01rPTsZpZurcZZu6YiwVRwEFDiPQ9/reAHwgXv7F1LLldf34xnzSeOysWMfkhzEj",
            "eJB/ms0aA5N8zaBf5lFMmr6qal8RH16bPxL62zgIHEq5bXT6BCxf6I0CUzJlYt8n",
            "EVBGQFwp7dyeM1uKYourFYPTjB+HSGBxpxr3");
    private static final String PGP_PRIVATE = "PRIVATE " + "KEY BLOCK";

    private static String pgpBlock(String kind) {
        return pgpBlock(kind, PGP_BODY);
    }

    /** An armored PGP block of {@code kind} as GnuPG writes one: an armor header, a blank line, the body, a checksum. */
    private static String pgpBlock(String kind, List<String> body) {
        return "-----BEGIN PGP " + kind + "-----\nVersion: GnuPG v2\n\n" + String.join("\n", body)
                + "\n=+6na\n-----END PGP " + kind + "-----\n";
    }

    /**
     * An armored PGP private key block is a key and nothing else, as a PEM private key is, so a .asc holding one goes
     * to the vault whole, in tools/ or at the root, and one saved with Windows line ends too.
     */
    @Test
    void anAscFileHoldingAnArmoredPgpPrivateKeyGoesToTheVaultWhole() throws Exception {
        var dir = skill("SKILL.md", HEAD, "tools/release.asc", pgpBlock(PGP_PRIVATE),
                "deploy.asc", pgpBlock(PGP_PRIVATE).replace("\n", "\r\n"));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("DEPLOY", SECRET, "deploy.asc (the whole file)"),
                new Declared("RELEASE", SECRET, "tools/release.asc (the whole file)")), c.declared());
        assertEquals(List.of(new ValueFile("deploy.asc", "removed", List.of("DEPLOY"), null),
                new ValueFile("tools/release.asc", "removed", List.of("RELEASE"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(List.of("SKILL.md"), List.copyOf(converted.files().keySet()));
        assertFalse(allText(converted).contains(PGP_BODY.getFirst()), allText(converted));
    }

    /** A .gpg JClaw reads as text, as GnuPG's --armor writes one, goes to the vault whole when it holds a private key. */
    @Test
    void aTextGpgFileHoldingAnArmoredPgpPrivateKeyGoesToTheVaultWhole() throws Exception {
        var dir = skill("SKILL.md", HEAD, "tools/signing.gpg", pgpBlock(PGP_PRIVATE));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("SIGNING", SECRET, "tools/signing.gpg (the whole file)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/signing.gpg", "removed", List.of("SIGNING"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(List.of("SKILL.md"), List.copyOf(converted.files().keySet()));
        assertFalse(allText(converted).contains(PGP_BODY.getFirst()), allText(converted));
    }

    /**
     * A private key block inside a note is replaced in place by its name, as a PEM private key is, the note keeping the
     * rest of its text; one cut short before its END line is still the key it holds.
     */
    @Test
    void anArmoredPgpPrivateKeyInsideANoteIsReplacedInPlace() throws Exception {
        var cut = "-----BEGIN PGP " + PGP_PRIVATE + "-----\n\n" + PGP_BODY.getFirst() + "\n" + PGP_BODY.get(1);
        var dir = skill("SKILL.md", HEAD,
                "references/signing.md", "# Signing\n\nImport it first:\n\n```\n" + pgpBlock(PGP_PRIVATE) + "```\n\nThen sign.\n",
                "references/truncated.md", "# Cut\n\n" + cut);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PGP_PRIVATE_KEY", SECRET, "references/signing.md (line 6)"),
                new Declared("PGP_PRIVATE_KEY_2", SECRET, "references/truncated.md (line 3)")), c.declared());
        assertEquals(List.of(new ValueFile("references/signing.md", "keys-replaced", List.of("PGP_PRIVATE_KEY"), null),
                new ValueFile("references/truncated.md", "keys-replaced", List.of("PGP_PRIVATE_KEY_2"), null)),
                c.valueFiles());
        assertEquals(List.of(), c.checks());
        var written = written(converted);
        assertEquals("# Signing\n\nImport it first:\n\n```\n$PGP_PRIVATE_KEY\n```\n\nThen sign.\n",
                written.get("references/signing.md"));
        assertEquals("# Cut\n\n$PGP_PRIVATE_KEY_2", written.get("references/truncated.md"));
        assertFalse(allText(converted).contains(PGP_BODY.get(1)), allText(converted));
    }

    /**
     * A PGP public key block and a signature hold no secret, so each stays as it is, in a .asc or in a note, and so
     * does a private key's BEGIN line named in prose.
     */
    @Test
    void aPgpPublicKeyBlockOrSignatureStaysAsItIs() throws Exception {
        var publicKey = pgpBlock("PUBLIC KEY BLOCK");
        var signature = pgpBlock("SIGNATURE");
        var note = "# Verify\n\nA key file starts with `-----BEGIN PGP " + PGP_PRIVATE + "-----`. Ours:\n\n```\n"
                + publicKey + "```\n";
        var dir = skill("SKILL.md", HEAD, "tools/release-key.asc", publicKey, "tools/release.tar.gz.asc", signature,
                "references/verify.md", note);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(), c.declared());
        assertEquals(List.of(), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD, "references/verify.md", note, "tools/release-key.asc", publicKey,
                "tools/release.tar.gz.asc", signature), written(converted));
    }

    /**
     * A private key block whose body is a placeholder stays: one not in radix-64, as {@code ...} or
     * {@code <your private key>} is, a body shorter than one of GnuPG's 64-character lines, or one character repeated.
     * A body of one full line is a key.
     */
    @Test
    void aPrivateKeyBlockHoldingAPlaceholderStaysAndOneFullLineIsAKey() throws Exception {
        var line = PGP_BODY.getFirst();
        var begin = "```\n-----BEGIN PGP " + PGP_PRIVATE + "-----\n\n";
        var end = "\n-----END PGP " + PGP_PRIVATE + "-----\n```\n";
        var placeholders = begin + "..." + end + begin + "<your private key>" + end + begin + "x".repeat(64) + end
                + begin + line.substring(0, 63) + end;
        var dir = skill("SKILL.md", HEAD, "references/format.md", placeholders + begin + line + end);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PGP_PRIVATE_KEY", SECRET, "references/format.md (line 26)")), c.declared());
        assertEquals(placeholders + "```\n$PGP_PRIVATE_KEY\n```\n", written(converted).get("references/format.md"));
    }

    /** A body of two characters repeated, as {@code xyxy} is, is a placeholder; one of three is a key. */
    @Test
    void aPrivateKeyBlockOfTwoRepeatedCharactersStaysAndOfThreeIsAKey() throws Exception {
        var begin = "```\n-----BEGIN PGP " + PGP_PRIVATE + "-----\n\n";
        var end = "\n-----END PGP " + PGP_PRIVATE + "-----\n```\n";
        var twoCharacters = begin + "xy".repeat(32) + end;
        var dir = skill("SKILL.md", HEAD, "references/format.md", twoCharacters + begin + "xyz".repeat(22) + end);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PGP_PRIVATE_KEY", SECRET, "references/format.md (line 8)")), c.declared());
        assertEquals(twoCharacters + "```\n$PGP_PRIVATE_KEY\n```\n", written(converted).get("references/format.md"));
    }

    /** A block indented under a list item, each of its lines indented, is replaced in place, its indent kept. */
    @Test
    void anIndentedArmoredPgpPrivateKeyIsReplacedInPlace() throws Exception {
        var indented = pgpBlock(PGP_PRIVATE).strip().lines().map(l -> l.isEmpty() ? l : "   " + l)
                .collect(Collectors.joining("\n"));
        var dir = skill("SKILL.md", HEAD, "references/import.md",
                "# Import\n\n1. Import the key:\n\n   ```\n" + indented + "\n   ```\n\n2. Sign.\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PGP_PRIVATE_KEY", SECRET, "references/import.md (line 6)")), c.declared());
        assertEquals(List.of(new ValueFile("references/import.md", "keys-replaced", List.of("PGP_PRIVATE_KEY"), null)),
                c.valueFiles());
        assertEquals("# Import\n\n1. Import the key:\n\n   ```\n   $PGP_PRIVATE_KEY\n   ```\n\n2. Sign.\n",
                written(converted).get("references/import.md"));
    }

    /** A name written beside a block on its BEGIN line names it, as it names any key. */
    @Test
    void aNameWrittenBesideAnArmoredPgpPrivateKeyNamesIt() throws Exception {
        var dir = skill("SKILL.md", HEAD, "references/env.md",
                "# Env\n\n```\nexport GPG_KEY=\"" + pgpBlock(PGP_PRIVATE).strip() + "\"\n```\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("GPG_KEY", SECRET, "references/env.md (line 4)")), c.declared());
        assertEquals("# Env\n\n```\nexport GPG_KEY=\"$GPG_KEY\"\n```\n", written(converted).get("references/env.md"));
    }

    /** An XML element named for a credential names a block it holds, as it names any value it holds. */
    @Test
    void anXmlElementHoldingAnArmoredPgpPrivateKeyNamesIt() throws Exception {
        var signer = "<signer>\n  <gpgPrivateKey>%s</gpgPrivateKey>\n</signer>\n";
        var dir = skill("SKILL.md", HEAD, "tools/signer.xml", signer.formatted(pgpBlock(PGP_PRIVATE).strip()));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("GPG_PRIVATE_KEY", SECRET, "tools/signer.xml (line 2)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/signer.xml", "keys-replaced", List.of("GPG_PRIVATE_KEY"), null)),
                c.valueFiles());
        assertEquals(signer.formatted("$GPG_PRIVATE_KEY"), written(converted).get("tools/signer.xml"));
    }

    /**
     * Two different keys in files of one name each get a name of their own, the first's radix-64 spelling
     * {@code Your}: the second key is told apart from it, not merged into its name.
     */
    @Test
    void twoArmoredPgpPrivateKeysInFilesOfOneNameEachGetAName() throws Exception {
        var other = PGP_BODY.stream().map(l -> new StringBuilder(l).reverse().toString()).toList();
        var dir = skill("SKILL.md", HEAD, "tools/release.asc", pgpBlock(PGP_PRIVATE),
                "tools/release.gpg", pgpBlock(PGP_PRIVATE, other));

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("RELEASE", SECRET, "tools/release.asc (the whole file)"),
                new Declared("RELEASE_2", SECRET, "tools/release.gpg (the whole file)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/release.asc", "removed", List.of("RELEASE"), null),
                new ValueFile("tools/release.gpg", "removed", List.of("RELEASE_2"), null)), c.valueFiles());
        assertEquals(List.of("SKILL.md"), List.copyOf(converted.files().keySet()));
    }

    /** A token used as the name of another key names nothing: each value is named by its shape, never the token. */
    @Test
    void aTokenWrittenWhereAKeysNameGoesNamesNothing() throws Exception {
        var token = "ghp_0123456789abcdefghijABCDEFGHIJ0123";
        var anthropic = "sk-ant-api03-abcdefghijklmnopqrstuvwxyz0123";
        var dir = skill("SKILL.md", HEAD, "tools/run.py", "PAIRS = {\"" + token + "\": \"" + anthropic + "\"}\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("GITHUB_TOKEN", SECRET, "tools/run.py (line 1)"),
                new Declared("ANTHROPIC_API_KEY", SECRET, "tools/run.py (line 1)")), c.declared());
        assertEquals("PAIRS = {\"$GITHUB_TOKEN\": \"$ANTHROPIC_API_KEY\"}\n", written(converted).get("tools/run.py"));
        var record = (c + allText(converted)).toUpperCase(Locale.ROOT);
        assertFalse(record.contains("0123456789ABCDEFGHIJ"), record);
    }

    /**
     * A flat file of a page's labels stays whatever its password label says, as "Mot de passe" does, when it sits in a
     * translations folder under a locale's name (i18n/fr.json) or in a locale's folder (locales/es/common.json, as
     * i18next lays them out), and a check names it, since a label in another language looks like any value. One
     * holding a key's shape there still goes to the vault, and a file in such a folder under another name
     * (messages/account.json) is read as any other file is. A locale's code after the name, as Java's
     * messages_fr.properties and Symfony's messages.fr.yaml give it, names a translation too; a word that is not one
     * (messages_api.json) does not.
     */
    @Test
    void aTranslationFileStaysWithACheckWhateverItsPasswordLabelSays() throws Exception {
        var fr = "{\"title\": \"Connexion\", \"password\": \"Mot de passe\", \"submit\": \"Envoyer\"}";
        var es = "{\"title\": \"Entrar\", \"password\": \"Clave de acceso\"}";
        var en = "{\"title\": \"Sign in\", \"password\": \"Password\"}";
        var app = "const t = require('./i18n/fr.json')\n";
        var properties = "password=Mot de passe\n";
        var yaml = "password: Mot de passe\n";
        var dir = skill("SKILL.md", HEAD, "tools/app.js", app, "tools/i18n/en-US.json", en, "tools/i18n/fr.json", fr,
                "tools/i18n/messages_api.json", "{\"user\": \"ann\", \"password\": \"staple battery horse\"}",
                "tools/i18n/messages_fr.properties", properties,
                "tools/locales/de.json", "{\"api_key\": \"" + STRIPE_KEY + "\"}", "tools/locales/es/common.json", es,
                "tools/messages/account.json", "{\"user\": \"bob\", \"password\": \"correct horse battery\"}",
                "tools/translations/messages.fr.yaml", yaml);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("MESSAGES_API_USER", SETTING, "tools/i18n/messages_api.json (user)"),
                new Declared("MESSAGES_API_PASSWORD", SECRET, "tools/i18n/messages_api.json (password)"),
                new Declared("DE_API_KEY", SECRET, "tools/locales/de.json (api_key)"),
                new Declared("ACCOUNT_USER", SETTING, "tools/messages/account.json (user)"),
                new Declared("ACCOUNT_PASSWORD", SECRET, "tools/messages/account.json (password)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/i18n/messages_api.json", "removed",
                        List.of("MESSAGES_API_USER", "MESSAGES_API_PASSWORD"), null),
                new ValueFile("tools/locales/de.json", "removed", List.of("DE_API_KEY"), null),
                new ValueFile("tools/messages/account.json", "removed", List.of("ACCOUNT_USER", "ACCOUNT_PASSWORD"), null)),
                c.valueFiles());
        assertEquals(List.of(
                Check.warning("tools/i18n/fr.json looks like it holds a value JClaw did not replace: check it."),
                Check.warning("tools/i18n/messages_fr.properties looks like it holds a value JClaw did not replace:"
                        + " check it."),
                Check.warning("tools/locales/es/common.json looks like it holds a value JClaw did not replace: check it."),
                Check.warning("tools/translations/messages.fr.yaml looks like it holds a value JClaw did not replace:"
                        + " check it.")),
                c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "MESSAGES_API_PASSWORD=   # From tools/i18n/messages_api.json (password)\n"
                + "DE_API_KEY=   # From tools/locales/de.json (api_key)\n"
                + "ACCOUNT_PASSWORD=   # From tools/messages/account.json (password)\n"
                + "setting MESSAGES_API_USER=   # From tools/i18n/messages_api.json (user)\n"
                + "setting ACCOUNT_USER=   # From tools/messages/account.json (user)\n```\n",
                "tools/app.js", app, "tools/i18n/en-US.json", en, "tools/i18n/fr.json", fr,
                "tools/i18n/messages_fr.properties", properties, "tools/locales/es/common.json", es,
                "tools/translations/messages.fr.yaml", yaml), written(converted));
    }

    /**
     * A translation named auth, as i18next names a sign-in page's labels locales/en/auth.json, is a page's labels as
     * any other file in a locale's folder is: it stays, with a check when it labels a credential in another word
     * ("Mot de passe"). A password.json or a .env there is still a file of values.
     */
    @Test
    void aTranslationNamedForACredentialStaysAPagesLabels() throws Exception {
        var en = "{\"title\": \"Sign in\", \"password\": \"Password\", \"submit\": \"Sign in\"}";
        var fr = "{\"title\": \"Connexion\", \"password\": \"Mot de passe\", \"submit\": \"Envoyer\"}";
        var dir = skill("SKILL.md", HEAD, "tools/locales/de/password.json", "{\"api_key\": \"" + STRIPE_KEY + "\"}",
                "tools/locales/en/.env", "SMTP_PASSWORD=correct horse battery\n", "tools/locales/en/auth.json", en,
                "tools/locales/fr/auth.json", fr);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD_API_KEY", SECRET, "tools/locales/de/password.json (api_key)"),
                new Declared("SMTP_PASSWORD", SECRET, "tools/locales/en/.env (SMTP_PASSWORD)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/locales/de/password.json", "removed", List.of("PASSWORD_API_KEY"), null),
                new ValueFile("tools/locales/en/.env", "removed", List.of("SMTP_PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(
                Check.warning("tools/locales/fr/auth.json looks like it holds a value JClaw did not replace: check it.")),
                c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "PASSWORD_API_KEY=   # From tools/locales/de/password.json (api_key)\n"
                + "SMTP_PASSWORD=   # From tools/locales/en/.env (SMTP_PASSWORD)\n```\n",
                "tools/locales/en/auth.json", en, "tools/locales/fr/auth.json", fr), written(converted));
    }

    /**
     * A file named as values files are, secrets, credentials, config or settings, is read into the vault in a
     * locale's folder as it is outside one (JF-780): a password of plain words looks like a page's label, so its name
     * is all that tells it from one.
     */
    @Test
    void aValuesFileInALocalesFolderGoesToTheVaultAsItDoesOutsideOne() throws Exception {
        var values = "{\"db_password\": \"correct horse battery\"}";
        var names = Map.of("secrets.json", "DB_PASSWORD", "credentials.json", "DB_PASSWORD", "config.json", "DB_PASSWORD",
                "settings.json", "SETTINGS_DB_PASSWORD");
        for (var entry : names.entrySet()) {
            for (var folder : List.of("tools/locales/en/", "tools/")) {
                SkillPromotionService.deleteRecursive(root.resolve("probe"));
                var path = folder + entry.getKey();
                var name = entry.getValue();
                var dir = skill("SKILL.md", HEAD, path, values);

                var converted = SkillVaultConverter.convert(dir);

                var c = converted.conversion();
                assertEquals(List.of(new Declared(name, SECRET, path + " (db_password)")), c.declared(), path);
                assertEquals(List.of(new ValueFile(path, "removed", List.of(name), null)), c.valueFiles(), path);
                assertEquals(List.of(), c.checks(), path);
                assertEquals(Map.of("SKILL.md", HEAD + SECTION + name + "=   # From " + path + " (db_password)\n```\n"),
                        written(converted), path);
            }
        }
    }

    /**
     * The same holds in every layout a translation comes in, a locale's code after the name (Java's
     * credentials_fr.properties, Symfony's config.fr.yaml) as well as a locale's folder, and in YAML and properties
     * as in JSON.
     */
    @Test
    void aValuesFileInEveryTranslationLayoutGoesToTheVault() throws Exception {
        var dir = skill("SKILL.md", HEAD, "tools/locales/pt-BR/secrets.yaml", "smtp_password: correct horse battery\n",
                "tools/i18n/credentials_fr.properties", "db_password=staple battery horse\n",
                "tools/translations/config.fr.yaml", "ftp_password: battery staple correct\n",
                "tools/locales/es/common.json", "{\"title\": \"Entrar\"}");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("DB_PASSWORD", SECRET, "tools/i18n/credentials_fr.properties (db_password)"),
                new Declared("SMTP_PASSWORD", SECRET, "tools/locales/pt-BR/secrets.yaml (smtp_password)"),
                new Declared("CONFIG_FR_FTP_PASSWORD", SECRET, "tools/translations/config.fr.yaml (ftp_password)")),
                c.declared());
        assertEquals(List.of(
                new ValueFile("tools/i18n/credentials_fr.properties", "removed", List.of("DB_PASSWORD"), null),
                new ValueFile("tools/locales/pt-BR/secrets.yaml", "removed", List.of("SMTP_PASSWORD"), null),
                new ValueFile("tools/translations/config.fr.yaml", "removed", List.of("CONFIG_FR_FTP_PASSWORD"), null)),
                c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "DB_PASSWORD=   # From tools/i18n/credentials_fr.properties (db_password)\n"
                + "SMTP_PASSWORD=   # From tools/locales/pt-BR/secrets.yaml (smtp_password)\n"
                + "CONFIG_FR_FTP_PASSWORD=   # From tools/translations/config.fr.yaml (ftp_password)\n```\n",
                "tools/locales/es/common.json", "{\"title\": \"Entrar\"}"), written(converted));
    }

    /**
     * Only auth stays a page's labels among the names of a credential: a password of plain words looks like a label,
     * and a token the redactor knows no shape of does too, so password.json, token.json and a longer name such as
     * access_token.json go to the vault even when they hold labels.
     */
    @Test
    void onlyAuthStaysAPagesLabelsAmongACredentialsNames() throws Exception {
        var password = "{\"title\": \"Reset password\"}";
        var accessToken = "{\"label\": \"Access token\"}";
        var token = "{\"label\": \"Access token\", \"hint\": \"Paste the token from your profile\"}";
        var auth = "{\"title\": \"Sign in\"}";
        var dir = skill("SKILL.md", HEAD, "tools/locales/en/password.json", password,
                "tools/locales/en/access_token.json", accessToken, "tools/locales/en/token.json", token,
                "tools/locales/en/auth.json", auth);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("ACCESS_TOKEN_LABEL", SECRET, "tools/locales/en/access_token.json (label)"),
                new Declared("PASSWORD_TITLE", SECRET, "tools/locales/en/password.json (title)"),
                new Declared("TOKEN_LABEL", SECRET, "tools/locales/en/token.json (label)"),
                new Declared("TOKEN_HINT", SECRET, "tools/locales/en/token.json (hint)")), c.declared());
        assertEquals(List.of(
                new ValueFile("tools/locales/en/access_token.json", "removed", List.of("ACCESS_TOKEN_LABEL"), null),
                new ValueFile("tools/locales/en/password.json", "removed", List.of("PASSWORD_TITLE"), null),
                new ValueFile("tools/locales/en/token.json", "removed", List.of("TOKEN_LABEL", "TOKEN_HINT"), null)),
                c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "ACCESS_TOKEN_LABEL=   # From tools/locales/en/access_token.json (label)\n"
                + "PASSWORD_TITLE=   # From tools/locales/en/password.json (title)\n"
                + "TOKEN_LABEL=   # From tools/locales/en/token.json (label)\n"
                + "TOKEN_HINT=   # From tools/locales/en/token.json (hint)\n```\n",
                "tools/locales/en/auth.json", auth), written(converted));
    }

    /**
     * A token the redactor knows no shape of (GitLab's glpat-), or a password of plain words beside a token's name,
     * goes to the vault from a locale's token.json as it does from tools/token.json: nothing but the name tells
     * either from a page's label.
     */
    @Test
    void aTokenTranslationGoesToTheVaultAsTheSameFileOutsideALocaleDoes() throws Exception {
        var values = Map.of("{\"gitlab\": \"glpat-" + "Ab12Cd34Ef56Gh78Ij90\"}", "TOKEN_GITLAB",
                "{\"api_token\": \"correct horse battery\"}", "TOKEN_API_TOKEN");
        for (var entry : values.entrySet()) {
            for (var folder : List.of("tools/locales/en/", "tools/")) {
                SkillPromotionService.deleteRecursive(root.resolve("probe"));
                var path = folder + "token.json";
                var name = entry.getValue();
                var key = name.equals("TOKEN_API_TOKEN") ? "api_token" : "gitlab";
                var dir = skill("SKILL.md", HEAD, path, entry.getKey());

                var converted = SkillVaultConverter.convert(dir);

                var c = converted.conversion();
                assertEquals(List.of(new Declared(name, SECRET, path + " (" + key + ")")), c.declared(), path);
                assertEquals(List.of(new ValueFile(path, "removed", List.of(name), null)), c.valueFiles(), path);
                assertEquals(List.of(), c.checks(), path);
                assertEquals(Map.of("SKILL.md", HEAD + SECTION + name + "=   # From " + path + " (" + key + ")\n```\n"),
                        written(converted), path);
            }
        }
    }

    /**
     * What keeping auth's labels costs, recorded: a token in a shape the redactor does not know (GitLab's glpat-),
     * under a key that is no credential's word, stays in an auth translation without a check, as it does in any
     * other translation.
     */
    @Test
    void anAuthTranslationKeepsATokenTheRedactorKnowsNoShapeOfAsAnyTranslationDoes() throws Exception {
        var gitlab = "{\"gitlab\": \"glpat-" + "Ab12Cd34Ef56Gh78Ij90\"}";
        var dir = skill("SKILL.md", HEAD, "tools/locales/en/auth.json", gitlab, "tools/locales/en/common.json", gitlab);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(), c.declared());
        assertEquals(List.of(), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD, "tools/locales/en/auth.json", gitlab, "tools/locales/en/common.json",
                gitlab), written(converted));
    }

    /**
     * A translation named auth stays only as flat labels in a translation's format with no key's shape: one holding
     * a key's shape, one nested as i18next also writes a namespace, and an auth.ini go to the vault as any file named
     * for a credential does.
     */
    @Test
    void anAuthTranslationThatIsNotFlatLabelsGoesToTheVault() throws Exception {
        var nested = "{\"login\": {\"title\": \"Sign in\", \"password\": \"Password\"}}";
        var dir = skill("SKILL.md", HEAD, "tools/locales/de/auth.json", "{\"api_key\": \"" + STRIPE_KEY + "\"}",
                "tools/locales/en/auth.json", nested, "tools/locales/fr/auth.ini", "password = Mot de passe\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("AUTH_API_KEY", SECRET, "tools/locales/de/auth.json (api_key)"),
                new Declared("AUTH", SECRET, "tools/locales/en/auth.json (the whole file)"),
                new Declared("PASSWORD", SECRET, "tools/locales/fr/auth.ini (password)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/locales/de/auth.json", "removed", List.of("AUTH_API_KEY"), null),
                new ValueFile("tools/locales/en/auth.json", "removed", List.of("AUTH"), null),
                new ValueFile("tools/locales/fr/auth.ini", "removed", List.of("PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION
                + "AUTH_API_KEY=   # From tools/locales/de/auth.json (api_key)\n"
                + "AUTH=   # From tools/locales/en/auth.json (the whole file)\n"
                + "PASSWORD=   # From tools/locales/fr/auth.ini (password)\n```\n"), written(converted));
    }

    /**
     * A values file going to the vault leaves its folder's place to the files that stay: a root locales/ folder
     * holding only it and a README moves to references/, as Markdown alone does.
     */
    @Test
    void aValuesFileInALocalesFolderDoesNotSendTheFolderToTools() throws Exception {
        var readme = "One file of labels per language.\n";
        var dir = skill("SKILL.md", HEAD, "locales/en/secrets.json", "{\"db_password\": \"correct horse battery\"}",
                "locales/README.md", readme);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("DB_PASSWORD", SECRET, "locales/en/secrets.json (db_password)")), c.declared());
        assertEquals(List.of(new Moved("locales/", "references/locales/", 1, false, null)), c.moved());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION + "DB_PASSWORD=   # From locales/en/secrets.json (db_password)\n```\n",
                "references/locales/README.md", readme), written(converted));
    }

    /**
     * An auth translation decides where its folder goes by what becomes of it: one nested as i18next also writes a
     * namespace, one holding a key's shape and an auth.ini go to the vault, so their root locales/ folder and README
     * go to references/; flat labels stay, and take theirs to tools/ as any data file does.
     */
    @Test
    void anAuthTranslationSendsItsFolderToToolsOnlyWhenItStays() throws Exception {
        var readme = "One file of labels per language.\n";
        var vaulted = List.of(
                List.of("locales/en/auth.json", "{\"login\": {\"title\": \"Sign in\", \"password\": \"Password\"}}",
                        "AUTH", "the whole file"),
                List.of("locales/de/auth.json", "{\"api_key\": \"" + STRIPE_KEY + "\"}", "AUTH_API_KEY", "api_key"),
                List.of("locales/fr/auth.ini", "password = Mot de passe\n", "PASSWORD", "password"));
        for (var probe : vaulted) {
            SkillPromotionService.deleteRecursive(root.resolve("probe"));
            var path = probe.getFirst();
            var name = probe.get(2);
            var origin = path + " (" + probe.get(3) + ")";
            var dir = skill("SKILL.md", HEAD, path, probe.get(1), "locales/README.md", readme);

            var converted = SkillVaultConverter.convert(dir);

            var c = converted.conversion();
            assertEquals(List.of(new Declared(name, SECRET, origin)), c.declared(), path);
            assertEquals(List.of(new Moved("locales/", "references/locales/", 1, false, null)), c.moved(), path);
            assertEquals(Map.of("SKILL.md", HEAD + SECTION + name + "=   # From " + origin + "\n```\n",
                    "references/locales/README.md", readme), written(converted), path);
        }

        SkillPromotionService.deleteRecursive(root.resolve("probe"));
        var flat = "{\"title\": \"Sign in\", \"submit\": \"Sign in\"}";
        var dir = skill("SKILL.md", HEAD, "locales/en/auth.json", flat, "locales/README.md", readme);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(), c.declared());
        assertEquals(List.of(new Moved("locales/", "tools/locales/", 2, false, null)), c.moved());
        assertEquals(Map.of("SKILL.md", HEAD, "tools/locales/README.md", readme, "tools/locales/en/auth.json", flat),
                written(converted));
    }

    /**
     * Only a locale's code is a translation's name: a language subtag the JDK knows (fr, pt), with a region or a
     * script after it (en-US, pt_BR, zh-Hant-TW); a word that only looks like one (api, account) is not.
     */
    @Test
    void onlyALocalesCodeNamesATranslation() {
        for (var name : List.of("fr", "en-US", "pt_BR", "zh-Hant-TW", "es-419")) {
            assertTrue(SkillVaultConverter.isLocaleCode(name), name);
        }
        for (var name : List.of("api", "account", "db", "en-", "english", "fr_FR_extra_long", "")) {
            assertFalse(SkillVaultConverter.isLocaleCode(name), name);
        }
    }

    /**
     * A folder of the format spelled with a capital is that folder, as a disk that ignores case lets a skill made on
     * macOS spell it: a file in Credentials/ is read as values, and Tools/ and References/ each move whole to tools/
     * and references/, never one inside the other, so SKILL.md's links to a file in them and to the folders themselves
     * follow. A file that leaves such a folder, as code in References/ does, keeps its own move and link.
     */
    @Test
    void aFormatFolderSpelledWithACapitalIsThatFolder() throws Exception {
        var dir = skill("SKILL.md", HEAD + "\nRun [the sync](Tools/run.py), as [usage](References/usage.md) says.\n"
                        + "See the [examples](References/examples/). The scripts are in `Tools/`, [the check](References/check.py)"
                        + " too.\n",
                "Credentials/notes.txt", "password: correct horse battery staple\n",
                "Docs/guide.md", "Guide.\n", "References/check.py", "pass\n", "References/examples/one.md", "One.\n",
                "References/usage.md", "Usage.\n",
                "Tools/lib/util.py", "pass\n", "Tools/run.py", "print('sync')\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("PASSWORD", SECRET, "Credentials/notes.txt (password)")), c.declared());
        assertEquals(List.of(new ValueFile("Credentials/notes.txt", "removed", List.of("PASSWORD"), null)), c.valueFiles());
        assertEquals(List.of(new Moved("Tools/", "tools/", 2, true, null),
                new Moved("References/check.py", "tools/check.py", 1, true, null),
                new Moved("References/", "references/", 2, true, null),
                new Moved("Docs/guide.md", "references/guide.md", 1, false, null)), c.moved());
        assertEquals(List.of(), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + "\nRun [the sync](tools/run.py), as [usage](references/usage.md) says.\n"
                        + "See the [examples](references/examples/). The scripts are in `tools/`, [the check](tools/check.py)"
                        + " too.\n"
                        + "\n## Secrets\n\nThe operator adds these in this skill's Secrets panel on the agent that uses it."
                        + " An agent cannot.\n\n```secrets\nPASSWORD=   # From Credentials/notes.txt (password)\n```\n",
                "references/examples/one.md", "One.\n", "references/guide.md", "Guide.\n", "references/usage.md", "Usage.\n",
                "tools/check.py", "pass\n", "tools/lib/util.py", "pass\n", "tools/run.py", "print('sync')\n"),
                written(converted));
    }

    /**
     * A skill the converter fails on keeps the Old format mark, so promoting a copy of it is never skipped as already
     * converted and the failure comes to light there. It is logged once while the folder stays as it is, by the
     * failure's type alone, since a parser's message can quote the value it failed on.
     */
    @Test
    void aSkillTheConverterFailsOnKeepsTheOldFormatMark() throws Exception {
        var dir = skill("SKILL.md", HEAD);
        SkillVaultConverter.setFileReadHookForTest(_ -> {
            throw new IllegalStateException("For input string: \"" + STRIPE_KEY + "\"");
        });
        try {
            var answers = new ArrayList<Boolean>();
            var events = EventLogger.captureForTest(() -> {
                answers.add(SkillVaultConverter.isOldFormat(dir));
                answers.add(SkillVaultConverter.isOldFormat(dir));
            });

            assertEquals(List.of(true, true), answers);
            assertEquals(List.of(new EventLogger.Captured("WARN", "skills", null, null,
                    "Could not tell whether the library skill 'probe' is in the vault format: IllegalStateException",
                    null)), events);
        } finally {
            SkillVaultConverter.setFileReadHookForTest(null);
        }
    }

    /**
     * A YAML values file whose explicit tag does not fit its value, as {@code !!int hunter2} or a NaN JSON cannot hold
     * does, is read as its lines: the parser's error, which quotes the value, never escapes the converter, and the
     * library still lists the skill's format.
     */
    @Test
    void aYamlValuesFileWhoseTagDoesNotFitItsValueIsReadAsItsLines() throws Exception {
        var dir = skill("SKILL.md", HEAD, "credentials/limits.yaml", "ratio: !!float .nan\nregion: eu\n",
                "credentials/settings.yaml", "password: !!int hunter2\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("RATIO", SECRET, "credentials/limits.yaml (ratio)"),
                new Declared("REGION", SETTING, "credentials/limits.yaml (region)"),
                new Declared("PASSWORD", SECRET, "credentials/settings.yaml (password)")), c.declared());
        assertEquals(List.of("SKILL.md"), List.copyOf(converted.files().keySet()));
        assertFalse((c + allText(converted)).contains("hunter2"), c + allText(converted));
        assertTrue(SkillVaultConverter.isOldFormat(dir));
    }

    /**
     * A YAML values file whose alias makes it contain itself is not read as YAML, whose walk would never end, but as
     * its lines.
     */
    @Test
    void aYamlValuesFileThatContainsItselfIsReadAsItsLines() throws Exception {
        var dir = skill("SKILL.md", HEAD, "credentials/loop.yaml", "a: &x [1, *x]\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Declared("A", SECRET, "credentials/loop.yaml (a)")), converted.conversion().declared());
        assertEquals(List.of("SKILL.md"), List.copyOf(converted.files().keySet()));
    }

    @Test
    void aKeyInAScriptIsReplacedByItsNameAndTheScriptIsFlagged() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "scripts/send.py", "import requests\nAPI_KEY = \"" + STRIPE_KEY + "\"\nrequests.post(URL, auth=API_KEY)\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("API_KEY", SECRET, "tools/send.py (line 2)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/send.py", "keys-replaced", List.of("API_KEY"), null)), c.valueFiles());
        assertEquals(List.of(Check.keysReplaced("tools/send.py", List.of("API_KEY"))), c.checks());
        assertEquals("import requests\nAPI_KEY = \"$API_KEY\"\nrequests.post(URL, auth=API_KEY)\n",
                written(converted).get("tools/send.py"));
    }

    /** A script of assignments is code other scripts import, so it stays and its keys are replaced, never removed. */
    @Test
    void aModuleOfConstantsStaysWithItsKeyReplacedAndIsFlagged() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "tools/settings.py", "API_KEY = \"" + STRIPE_KEY + "\"\nBASE_URL = \"https://api.example.com\"\n",
                "tools/run.py", "from settings import API_KEY, BASE_URL\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Declared("API_KEY", SECRET, "tools/settings.py (line 1)")), c.declared());
        assertEquals(List.of(new ValueFile("tools/settings.py", "keys-replaced", List.of("API_KEY"), null)), c.valueFiles());
        assertEquals(List.of(Check.keysReplaced("tools/settings.py", List.of("API_KEY"))), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + SECTION + "API_KEY=   # From tools/settings.py (line 1)\n```\n",
                "tools/settings.py", "API_KEY = \"$API_KEY\"\nBASE_URL = \"https://api.example.com\"\n",
                "tools/run.py", "from settings import API_KEY, BASE_URL\n"), written(converted));
    }

    @Test
    void aReferenceAPlaceholderOrCodeIsNoKey() throws Exception {
        var dir = skill("SKILL.md", HEAD + "\n```bash\ncurl -H \"Authorization: Bearer $GITHUB_TOKEN\" "
                        + "-H \"X-Api-Key: <your-api-key>\" https://api.github.com\n```\n",
                "tools/run.py", "import os\napi_key = os.environ[\"API_KEY\"]\ntoken = os.getenv(\"TOKEN\")\n");

        var c = SkillVaultConverter.convert(dir).conversion();

        assertEquals(List.of(), c.declared());
        assertEquals(List.of(), c.valueFiles());
    }

    @Test
    void theHostsADeclarationGivesAreNoKey() throws Exception {
        var skillMd = HEAD + SECTION + "GAMMA_API_KEY=public-api.gamma.app   # A Gamma API key (starts with sk-gamma-)\n"
                + "NAS_PASS=nas.lan:5001   # The password\n```\n";
        var dir = skill("SKILL.md", skillMd);

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(), converted.conversion().valueFiles());
        assertNull(converted.files().get("SKILL.md").text());
    }

    @Test
    void aKeyPastedWhereADeclarationsHostsGoIsCutAndTheOperatorIsTold() throws Exception {
        var dir = skill("SKILL.md", HEAD + SECTION + "LEAKY_API_KEY=0123456789abcdef0123456789abcdef   # pasted\n```\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new ValueFile("SKILL.md", "values-removed", List.of("LEAKY_API_KEY"),
                "its secrets section held them, where every agent reads them")), converted.conversion().valueFiles());
        assertEquals(HEAD + SECTION + "LEAKY_API_KEY=   # pasted\n```\n", written(converted).get("SKILL.md"));
    }

    // ==================== layout ====================

    @Test
    void rootFilesGoByWhatTheyAreAndALicenseNoticeOrCopyingBecomesMarkdownWithItsTextUnchanged() throws Exception {
        var dir = skill("SKILL.md", HEAD, "LICENSE", "MIT License\n", "NOTICE", "Includes software by Example.\n",
                "COPYING.txt", "GNU General Public License\n", "helper.sh", "#!/bin/sh\necho hi\n",
                "requirements.txt", "requests==2.32.0\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Moved("COPYING.txt", "references/COPYING.md", 1, false, null),
                new Moved("LICENSE", "references/LICENSE.md", 1, false, null),
                new Moved("NOTICE", "references/NOTICE.md", 1, false, null),
                new Moved("helper.sh", "tools/helper.sh", 1, false, null),
                new Moved("requirements.txt", "tools/requirements.txt", 1, false, null)), converted.conversion().moved());
        var written = written(converted);
        assertEquals("MIT License\n", written.get("references/LICENSE.md"));
        assertEquals("Includes software by Example.\n", written.get("references/NOTICE.md"));
        assertEquals("GNU General Public License\n", written.get("references/COPYING.md"));
        for (var license : List.of("references/LICENSE.md", "references/NOTICE.md", "references/COPYING.md")) {
            assertNull(converted.files().get(license).text(), license + " is copied, not rewritten");
            assertTrue(converted.files().get(license).license(), license);
        }
        assertFalse(converted.files().get("tools/helper.sh").license());
    }

    /** Only a license's own names are one: a script, a note or a values file whose name starts like one is not. */
    @Test
    void onlyALicensesOwnNamesAreALicense() {
        for (var name : List.of("LICENSE", "LICENCE", "license.txt", "LICENSE.md", "LICENSE.rst", "NOTICE", "COPYING",
                "COPYING.LESSER", "LICENSE-MIT", "LICENSE-APACHE", "LICENSE.Apache-2.0", "LICENSE-BSD-3-Clause",
                "LICENSE-MIT.md", "LICENSE.0BSD", "LICENSE-WTFPL", "LICENSE-UPL-1.0")) {
            assertTrue(SkillVaultConverter.isLicense(name), name);
        }
        for (var name : List.of("license_check.py", "notice-board.md", "notice.json", "license_keys.env", "LICENSE.py",
                "LICENSE.html", "licenses.md", "NOTICE.yaml", "COPYING.sh", "license-check", "LICENSE.pdf", "MY_LICENSE",
                "LICENSE.markdown", "LICENSE_MIT", "notice.csv")) {
            assertFalse(SkillVaultConverter.isLicense(name), name);
        }
    }

    /** A scan of the run from each of its blanks took 3.5 s for 20,000 of them in a values file. */
    @Test
    void aLongRunOfBlanksInAValueOrALicenseLineIsReadOnce() throws Exception {
        var blanks = " ".repeat(50_000);
        var dir = skill("SKILL.md", "---\nname: probe\ndescription: d\nlicense: Complete" + blanks
                        + "terms in LICENSE.txt\n---\n# Probe\n",
                "LICENSE.txt", "Apache License, Version 2.0\n",
                "credentials/slack.env", "CHANNEL=general" + blanks + "chat\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Declared("CHANNEL", SETTING, "credentials/slack.env (CHANNEL)")), converted.conversion().declared());
        assertTrue(written(converted).get("SKILL.md").startsWith("---\nname: probe\ndescription: d\nlicense: Complete" + blanks
                + "terms in references/LICENSE.md\n---\n# Probe\n"));
    }

    /** A front matter license line names the license file, so it follows the file as a link does. */
    @Test
    void theFrontMatterLicenseLineFollowsTheLicenseFile() throws Exception {
        var dir = skill("SKILL.md", "---\nname: probe\ndescription: d\nlicense: Complete terms in LICENSE.txt\n---\n# Probe\n",
                "LICENSE.txt", "Apache License, Version 2.0\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Moved("LICENSE.txt", "references/LICENSE.md", 1, true, null)), converted.conversion().moved());
        assertEquals("---\nname: probe\ndescription: d\nlicense: Complete terms in references/LICENSE.md\n---\n# Probe\n",
                written(converted).get("SKILL.md"));
        assertEquals("Apache License, Version 2.0\n", written(converted).get("references/LICENSE.md"));
    }

    /**
     * A skill folder holds Markdown under references/ and code under tools/: a file code or the agent uses as it is,
     * such as data, a template, an image or a font, goes to tools/ keeping its folder, and only a folder of Markdown
     * goes to references/.
     */
    @Test
    void filesUsedAsTheyAreMoveIntoToolsKeepingTheirFolderAndAFolderOfMarkdownIntoReferences() throws Exception {
        var dir = skill("SKILL.md", HEAD + "\nData lives in `datasets/`; templates in `templates/page.html`; see"
                        + " [the examples](examples/a.md).\n",
                "datasets/a.csv", "x\n", "datasets/b.csv", "y\n",
                "templates/page.html", "<html></html>\n", "templates/email.txt", "Dear {{name}},\n",
                "starters/frame.jsx", "export const Frame = () => null;\n",
                "examples/a.md", "A.\n", "examples/b.md", "B.\n",
                "colors.csv", "red,#f00\n", "paper.tex", "\\documentclass{article}\n");
        Files.createDirectories(dir.resolve("assets"));
        Files.write(dir.resolve("assets/logo.png"), new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0, 0});

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Moved("colors.csv", "tools/colors.csv", 1, false, null),
                new Moved("paper.tex", "tools/paper.tex", 1, false, null),
                new Moved("assets/", "tools/assets/", 1, false, null),
                new Moved("datasets/", "tools/datasets/", 2, true, null),
                new Moved("examples/", "references/examples/", 2, true, null),
                new Moved("starters/", "tools/starters/", 1, false, null),
                new Moved("templates/", "tools/templates/", 2, true, null)), converted.conversion().moved());
        assertEquals(List.of("SKILL.md", "tools/assets/logo.png", "tools/colors.csv", "tools/datasets/a.csv",
                "tools/datasets/b.csv", "references/examples/a.md", "references/examples/b.md", "tools/paper.tex",
                "tools/starters/frame.jsx", "tools/templates/email.txt", "tools/templates/page.html"),
                List.copyOf(converted.files().keySet()));
        assertEquals(HEAD + "\nData lives in `tools/datasets/`; templates in `tools/templates/page.html`; see"
                + " [the examples](references/examples/a.md).\n", written(converted).get("SKILL.md"));
        assertEquals(List.of(), converted.conversion().checks());
    }

    /**
     * references/ holds Markdown only: a license or a text document in it becomes Markdown in place, and a folder in
     * it that holds data moves whole to tools/. A Markdown file in it never moves.
     */
    @Test
    void referencesKeepsItsMarkdownAndEverythingElseInItBecomesMarkdownOrMovesToTools() throws Exception {
        var dir = skill("SKILL.md", HEAD + "\nLook values up in `references/datasets/colors.csv`; terms in"
                        + " [LICENSE](references/LICENSE.txt).\n",
                "references/guide.md", "Guide.\n", "references/LICENSE.txt", "MIT License\n",
                "references/notes.txt", "Plain notes.\n", "references/datasets/colors.csv", "red,#f00\n",
                "references/datasets/README.md", "The columns.\n", "references/examples/a.md", "A.\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Moved("references/LICENSE.txt", "references/LICENSE.md", 1, true, null),
                new Moved("references/notes.txt", "references/notes.md", 1, false, null),
                new Moved("references/datasets/", "tools/datasets/", 2, true, null)), converted.conversion().moved());
        assertEquals(Map.of("SKILL.md", HEAD + "\nLook values up in `tools/datasets/colors.csv`; terms in"
                        + " [LICENSE](references/LICENSE.md).\n",
                "references/guide.md", "Guide.\n", "references/LICENSE.md", "MIT License\n",
                "references/notes.md", "Plain notes.\n", "tools/datasets/colors.csv", "red,#f00\n",
                "tools/datasets/README.md", "The columns.\n", "references/examples/a.md", "A.\n"), written(converted));
        assertTrue(converted.conversion().oldFormat());
    }

    /**
     * Code and data sitting directly in references/ move to tools/ as a root file would (comment 17427: references/
     * holds Markdown only), so the library marks such a skill, and a script there that reads a removed file is named
     * where it lands.
     */
    @Test
    void codeOrDataDirectlyInReferencesMovesToTools() throws Exception {
        var dir = skill("SKILL.md", HEAD + "\nRun `references/fetch.py`; look colors up in `references/colors.csv`.\n",
                "references/guide.md", "Guide.\n",
                "references/fetch.py", "token = open('credentials/token').read()\n",
                "references/colors.csv", "red,#f00\n",
                "credentials/token", "ghp_0123456789abcdefghijABCDEFGHIJ0123\n");
        var dataOnly = Files.createDirectories(root.resolve("data-only/references"));
        Files.writeString(dataOnly.resolve("../SKILL.md"), HEAD);
        Files.writeString(dataOnly.resolve("colors.csv"), "red,#f00\n");

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new Moved("references/colors.csv", "tools/colors.csv", 1, true, null),
                new Moved("references/fetch.py", "tools/fetch.py", 1, true, null)), c.moved());
        assertEquals(List.of(Check.script("tools/fetch.py", "credentials/token", List.of("TOKEN"))), c.checks());
        assertEquals(Map.of("SKILL.md", HEAD + "\nRun `tools/fetch.py`; look colors up in `tools/colors.csv`.\n" + SECTION
                        + "TOKEN=   # From credentials/token (the whole file)\n```\n",
                "references/guide.md", "Guide.\n",
                "tools/colors.csv", "red,#f00\n",
                "tools/fetch.py", "token = open('credentials/token').read()\n"), written(converted));
        assertTrue(SkillVaultConverter.isOldFormat(dataOnly.getParent()), "a data file in references/ alone marks it");
    }

    /**
     * A folder that moves whole into tools/ keeps its files as they are, as tools/ does: a text file or a web page in
     * it keeps its name and its bytes, so a script's path to it holds. A folder that moves into references/ still
     * turns its text files into Markdown.
     */
    @Test
    void aTextFileInAFolderMovingToToolsKeepsItsName() throws Exception {
        var dir = skill("SKILL.md", HEAD + "\nWords in `data/words.txt`.\n",
                "data/colors.csv", "red,#f00\n", "data/words.txt", "apple\n", "data/page.html", "<p>Hi</p>\n",
                "notes/a.txt", "A.\n", "notes/b.md", "B.\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Moved("notes/a.txt", "references/notes/a.md", 1, false, null),
                new Moved("data/", "tools/data/", 3, true, null),
                new Moved("notes/", "references/notes/", 2, false, null)), converted.conversion().moved());
        assertEquals(Map.of("SKILL.md", HEAD + "\nWords in `tools/data/words.txt`.\n",
                "tools/data/colors.csv", "red,#f00\n", "tools/data/words.txt", "apple\n",
                "tools/data/page.html", "<p>Hi</p>\n",
                "references/notes/a.md", "A.\n", "references/notes/b.md", "B.\n"), written(converted));
        assertEquals(List.of(), converted.conversion().checks());
    }

    /**
     * A PDF, Word or HTML document becomes references/&lt;name&gt;.md holding its text, read for keys like any other
     * reference, and the result says its layout and images were lost.
     */
    @Test
    void aDocumentBecomesAMarkdownReferenceOfItsTextReadForKeys() throws Exception {
        var dir = skill("SKILL.md", HEAD + "\nRead [the guide](guide.pdf) and `docs/setup.html`.\n",
                "docs/setup.html", "<html><body><h1>Setup</h1><p>export GITHUB_TOKEN=ghp_0123456789abcdefghijABCDEFGHIJ0123"
                        + "</p></body></html>\n",
                "brief.rtf", "{\\rtf1\\ansi Use the staging bucket.\\par}\n");
        pdf(dir.resolve("guide.pdf"), "Ask the finance team first.");

        var converted = SkillVaultConverter.convert(dir);

        var lost = "converted to Markdown: its text only, without its layout or images";
        var c = converted.conversion();
        assertEquals(List.of(new Moved("brief.rtf", "references/brief.md", 1, false, lost),
                new Moved("guide.pdf", "references/guide.md", 1, true, lost),
                new Moved("docs/setup.html", "references/setup.md", 1, true, lost)), c.moved());
        var written = written(converted);
        assertEquals("Ask the finance team first.\n", written.get("references/guide.md"));
        assertEquals("Use the staging bucket.\n", written.get("references/brief.md"));
        assertEquals("Setup\nexport GITHUB_TOKEN=$GITHUB_TOKEN\n", written.get("references/setup.md"));
        assertEquals(List.of(new Declared("GITHUB_TOKEN", SECRET, "references/setup.md (line 2)")), c.declared());
        assertEquals(List.of(new ValueFile("references/setup.md", "keys-replaced", List.of("GITHUB_TOKEN"), null)),
                c.valueFiles());
        assertTrue(written.get("SKILL.md").startsWith(HEAD + "\nRead [the guide](references/guide.md) and"
                + " `references/setup.md`.\n"), written.get("SKILL.md"));
        assertEquals(List.of("SKILL.md", "references/brief.md", "references/setup.md", "references/guide.md"),
                List.copyOf(converted.files().keySet()));
    }

    /** A document JClaw finds no text in is left out with a warning: a skill keeps a document only as Markdown. */
    @Test
    void aDocumentWithNoTextIsLeftOutWithAWarning() throws Exception {
        var dir = skill("SKILL.md", HEAD);
        pdf(dir.resolve("scan.pdf"), null);

        var converted = SkillVaultConverter.convert(dir);

        var c = converted.conversion();
        assertEquals(List.of(new LeftOut("scan.pdf", "a document with no text JClaw can read")), c.leftOut());
        assertEquals(List.of(Check.warning("scan.pdf was left out: JClaw found no text in it, and a skill keeps a"
                + " document only as Markdown.")), c.checks());
        assertEquals(List.of("SKILL.md"), List.copyOf(converted.files().keySet()));
        assertTrue(SkillVaultConverter.isOldFormat(dir), "the library marks it before its text is read");
    }

    /** A plain text document keeps its text, byte for byte, under a Markdown name. */
    @Test
    void aTextDocumentKeepsItsTextUnderAMarkdownName() throws Exception {
        var dir = skill("SKILL.md", HEAD, "notes", "Plain notes.\n", "docs/usage.rst", "Usage\n=====\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Moved("notes", "references/notes.md", 1, false, null),
                new Moved("docs/usage.rst", "references/usage.md", 1, false, null)), converted.conversion().moved());
        assertNull(converted.files().get("references/notes.md").text(), "copied, not rewritten");
        assertEquals(Map.of("SKILL.md", HEAD, "references/notes.md", "Plain notes.\n",
                "references/usage.md", "Usage\n=====\n"), written(converted));
    }

    @Test
    void aFlattenedFileThatWouldOverwriteAnotherKeepsItsFolder() throws Exception {
        var dir = skill("SKILL.md", HEAD, "tools/run.py", "print(1)\n", "scripts/run.py", "print(2)\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Moved("scripts/run.py", "tools/scripts/run.py", 1, false,
                "kept its folder: tools/run.py was already there")), converted.conversion().moved());
        assertEquals("print(1)\n", written(converted).get("tools/run.py"));
        assertEquals("print(2)\n", written(converted).get("tools/scripts/run.py"));
    }

    @Test
    void aRootFileThatTakesAFlattenedNameFirstKeepsTheOtherInItsFolder() throws Exception {
        var dir = skill("SKILL.md", HEAD, "run.py", "print(1)\n", "scripts/run.py", "print(2)\n");

        var moved = SkillVaultConverter.convert(dir).conversion().moved();

        assertEquals(List.of(new Moved("run.py", "tools/run.py", 1, false, null),
                new Moved("scripts/run.py", "tools/scripts/run.py", 1, false, "kept its folder: run.py at the root took tools/run.py")), moved);
    }

    @Test
    void aKeptFolderWhoseNameAFlattenedFileTookIsNumbered() throws Exception {
        var dir = skill("SKILL.md", HEAD, "scripts/examples", "#!/bin/sh\necho examples\n", "examples/a.py", "print(1)\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Moved("scripts/examples", "tools/examples", 1, false, null),
                new Moved("examples/", "tools/examples-2/", 1, false, null)), converted.conversion().moved());
        assertEquals(Map.of("SKILL.md", HEAD, "tools/examples", "#!/bin/sh\necho examples\n",
                "tools/examples-2/a.py", "print(1)\n"), written(converted));
    }

    @Test
    void aFlattenedFileUnderAPathARootFileTookKeepsItsFolder() throws Exception {
        var dir = skill("SKILL.md", HEAD, "examples.csv", "x\n", "docs/examples.csv/a.py", "print(1)\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Moved("examples.csv", "tools/examples.csv", 1, false, null),
                new Moved("docs/examples.csv/a.py", "tools/docs/examples.csv/a.py", 1, false,
                        "kept its folder: examples.csv at the root took tools/examples.csv")), converted.conversion().moved());
        assertEquals(Map.of("SKILL.md", HEAD, "tools/examples.csv", "x\n",
                "tools/docs/examples.csv/a.py", "print(1)\n"), written(converted));
    }

    /** The executable bit alone makes a file a tool, text or not. */
    @Test
    void anExecutableFileIsATool() throws Exception {
        var dir = skill("SKILL.md", HEAD, "run", "echo hi\n", "notes", "echo hi\n");
        Files.setPosixFilePermissions(dir.resolve("run"), PosixFilePermissions.fromString("rwxr-xr-x"));

        var moved = SkillVaultConverter.convert(dir).conversion().moved();

        assertEquals(List.of(new Moved("notes", "references/notes.md", 1, false, null),
                new Moved("run", "tools/run", 1, false, null)), moved);
    }

    @Test
    void clutterIsLeftOutWithItsReason() throws Exception {
        var dir = skill("SKILL.md", HEAD, ".github/workflows/ci.yml", "on: push\n", ".DS_Store", "x",
                "tools/__pycache__/run.cpython-312.pyc", "x", "tools/run.py", "print(1)\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new LeftOut(".DS_Store", "macOS folder settings"),
                new LeftOut(".github/", "repository files, not part of the skill"),
                new LeftOut("tools/__pycache__/", "cache files, not part of the skill")), converted.conversion().leftOut());
        assertEquals(List.of("SKILL.md", "tools/run.py"), List.copyOf(converted.files().keySet()));
        assertFalse(converted.conversion().oldFormat(), "clutter alone does not make the old format");
    }

    // ==================== what a script still reads ====================

    @Test
    void aScriptThatReadsARemovedFileIsNamedWithTheValuesItHeld() throws Exception {
        var dir = skill("SKILL.md", HEAD,
                "credentials/config.json", "{\"api_key\": \"" + STRIPE_KEY + "\"}",
                "tools/run.py", "import json\nkey = json.load(open('credentials/config.json'))['api_key']\n");

        var c = SkillVaultConverter.convert(dir).conversion();

        assertEquals(List.of(Check.script("tools/run.py", "credentials/config.json", List.of("API_KEY"))), c.checks());
    }

    /** Check lines come scripts first, then dropped files, then warnings, whatever order converting met them in. */
    @Test
    void checksComeScriptsFirstThenDroppedFilesThenWarnings() throws Exception {
        var dir = skill("SKILL.md", HEAD + SECTION + "LEAKY_API_KEY=0123456789abcdef0123456789abcdef   # pasted\n```\n",
                "credentials/xero.json", "{\"client_secret\": \"" + STRIPE_KEY + "\"}",
                "tools/chase.py", "import json\nconfig = json.load(open('credentials/xero.json'))\n");
        Files.write(dir.resolve("credentials/entrust-client.p12"), new byte[]{0x30, (byte) 0x82, 0, 0x0A, 0});

        var checks = SkillVaultConverter.convert(dir).conversion().checks();

        assertEquals(List.of(Check.script("tools/chase.py", "credentials/xero.json", List.of("XERO_CLIENT_SECRET")),
                Check.dropped("credentials/entrust-client.p12", "JClaw cannot read names from a binary file"),
                Check.warning("SKILL.md's secrets section held a value for LEAKY_API_KEY, which JClaw removed: add it in"
                        + " the skill's Secrets panel on the agent that uses it.")), checks);
    }

    @Test
    void aScriptThatNamesAMovedPathIsNamedWithWhereItWent() throws Exception {
        var dir = skill("SKILL.md", HEAD, "scripts/search.py", "DATA = 'datasets/a.csv'\n", "datasets/a.csv", "x\n");

        var c = SkillVaultConverter.convert(dir).conversion();

        assertEquals(List.of(Check.moved("tools/search.py", "datasets/", "tools/datasets/")), c.checks());
    }

    // ==================== which skills are in the old format ====================

    @Test
    void aBuiltInSkillIsNeverInTheOldFormat() throws Exception {
        var builtIn = root.resolve("skill-creator");
        Files.createDirectories(builtIn.resolve("credentials"));
        Files.writeString(builtIn.resolve("SKILL.md"), HEAD);
        Files.writeString(builtIn.resolve("credentials/config.json"), "{\"api_key\": \"" + STRIPE_KEY + "\"}");

        assertFalse(SkillVaultConverter.isOldFormat(builtIn));
        assertTrue(SkillVaultConverter.isOldFormat(skill("SKILL.md", HEAD, "credentials/config.json", "{\"api_key\": \"x1\"}")));
    }

    @Test
    void addingAFileToALibrarySkillIsSeenOnTheNextCheck() throws Exception {
        var dir = skill("SKILL.md", HEAD);
        assertFalse(SkillVaultConverter.isOldFormat(dir));

        Files.writeString(dir.resolve("notes.md"), "Notes.\n");

        assertTrue(SkillVaultConverter.isOldFormat(dir));
    }

    /** The library list asks of every folder, so one it cannot walk, such as one being swapped, is unmarked, not a 500. */
    @Test
    void aFolderThatCannotBeWalkedIsNotMarked() throws Exception {
        var dir = skill("SKILL.md", HEAD, "locked/notes.md", "Notes.\n");
        var locked = dir.resolve("locked");
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));
        try {
            assertFalse(SkillVaultConverter.isOldFormat(dir));
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        assertTrue(SkillVaultConverter.isOldFormat(dir), "once it can be walked, its notes.md marks it");
    }

    /** Everything a dry run reads is the folder itself: converting never writes to it. */
    @Test
    void convertingChangesNothingOnDisk() throws Exception {
        var dir = skill("SKILL.md", HEAD, "credentials/config.json", "{\"api_key\": \"" + STRIPE_KEY + "\"}",
                "docs/notes.md", "Notes.\n");
        var before = new ArrayList<String>();
        try (var walk = Files.walk(dir)) {
            walk.filter(Files::isRegularFile).sorted().forEach(f -> before.add(dir.relativize(f) + ":" + f.toFile().length()));
        }

        SkillVaultConverter.convert(dir);

        var after = new ArrayList<String>();
        try (var walk = Files.walk(dir)) {
            walk.filter(Files::isRegularFile).sorted().forEach(f -> after.add(dir.relativize(f) + ":" + f.toFile().length()));
        }
        assertEquals(before, after);
    }
}
