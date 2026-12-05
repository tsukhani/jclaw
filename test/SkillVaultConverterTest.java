import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.SkillPromotionService;
import services.SkillSecrets;
import services.SkillVaultConverter;
import services.SkillVaultConverter.Check;
import services.SkillVaultConverter.Declared;
import services.SkillVaultConverter.LeftOut;
import services.SkillVaultConverter.Moved;
import services.SkillVaultConverter.ValueFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static services.SkillVaultConverter.SECRET;
import static services.SkillVaultConverter.SETTING;

/**
 * What converting a skill to the vault format does (JF-410): its values declared and their files removed, its files
 * laid out in tools/ and references/, SKILL.md's paths following them, and the record of it holding no value.
 */
class SkillVaultConverterTest extends UnitTest {

    private static final String HEAD = "---\nname: probe\ndescription: d\n---\n# Probe\n";
    private static final String SECTION = "\n## Secrets\n\nThe operator adds these in this skill's Secrets panel on the"
            + " agent that uses it. An agent cannot.\n\n```secrets\n";
    private static final String STRIPE_KEY = "sk_live_51HxQk2eZvKYlo2C0aBcDeFgH";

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

        var json = utils.GsonHolder.GSON.toJson(SkillVaultConverter.convert(dir).conversion());

        assertFalse(json.contains(STRIPE_KEY), json);
        assertFalse(json.contains("ops@example.com"), json);
        assertFalse(json.contains("ghp_0123456789"), json);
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
                "credentials/slack-webhook.txt", "https://hooks.slack.com/services/T0001/B0001/abcdefghijklmnopqrstuvwx\n");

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
        for (int i = 1; i <= 33; i++) env.append("TOKEN_%02d=%s%02d\n".formatted(i, "9f8e7d6c5b4a392817", i));
        var exactly = skill("SKILL.md", HEAD, "credentials/many.env", env.toString().lines().limit(32)
                .map(l -> l + "\n").reduce("", String::concat));
        var thirtyTwo = SkillVaultConverter.convert(exactly).conversion();
        assertEquals(32, thirtyTwo.declared().size());
        assertEquals(List.of(), thirtyTwo.checks());

        Files.writeString(exactly.resolve("credentials/many.env"), env.toString());
        var thirtyThree = SkillVaultConverter.convert(exactly).conversion();

        assertEquals(32, thirtyThree.declared().size());
        assertEquals("TOKEN_32", thirtyThree.declared().getLast().name());
        assertEquals(List.of(Check.warning("SKILL.md's secrets section declares at most 32 values, so 1 more were not"
                + " declared: TOKEN_33. Declare them in another skill the agent has.")), thirtyThree.checks());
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
        assertEquals(Map.of("SKILL.md", HEAD,
                "references/.env.example", "DB_PASSWORD=password\nAPI_KEY=correcthorsebatterystaple\n",
                "references/defaults.json", "{\"timeout\": 30, \"units\": \"metric\"}"), written(converted));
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
        assertEquals(List.of(new Declared("GITHUB_TOKEN", SECRET, "references/notes.txt (line 2)"),
                new Declared("SLACK_BOT_TOKEN", SECRET, "references/setup.md (line 3)")), c.declared());
        assertEquals(List.of(new ValueFile("references/notes.txt", "keys-replaced", List.of("GITHUB_TOKEN"), null),
                new ValueFile("references/setup.md", "keys-replaced", List.of("SLACK_BOT_TOKEN"), null)), c.valueFiles());
        var written = written(converted);
        assertEquals("# Setup\n\nexport SLACK_BOT_TOKEN=$SLACK_BOT_TOKEN\n", written.get("references/setup.md"));
        assertEquals("Run:\nexport GITHUB_TOKEN=$GITHUB_TOKEN\n", written.get("references/notes.txt"));
        assertTrue(written.get("SKILL.md").startsWith(HEAD + "\nSee [setup](references/setup.md) and `references/notes.txt`.\n"),
                written.get("SKILL.md"));
    }

    /** Only YAML and properties files take {@code NAME: value} lines, so a note of labelled lines is read as a note. */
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

        assertEquals(List.of(Check.warning("JClaw did not read references/over-limit.csv for keys, since it is larger"
                + " than 2 MB: check that it holds none.")), converted.conversion().checks());
        assertEquals(List.of("SKILL.md", "references/at-limit.csv", "references/over-limit.csv"),
                List.copyOf(converted.files().keySet()));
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
    void rootFilesGoByWhatTheyAreAndALicenseStaysUnchanged() throws Exception {
        var dir = skill("SKILL.md", HEAD, "LICENSE", "MIT License\n", "helper.sh", "#!/bin/sh\necho hi\n",
                "requirements.txt", "requests==2.32.0\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Moved("LICENSE", "references/LICENSE", 1, false, null),
                new Moved("helper.sh", "tools/helper.sh", 1, false, null),
                new Moved("requirements.txt", "tools/requirements.txt", 1, false, null)), converted.conversion().moved());
        assertEquals("MIT License\n", written(converted).get("references/LICENSE"));
        assertNull(converted.files().get("references/LICENSE").text(), "copied, not rewritten");
    }

    /** A front matter license line names the license file, so it follows the file as a link does. */
    @Test
    void theFrontMatterLicenseLineFollowsTheLicenseFile() throws Exception {
        var dir = skill("SKILL.md", "---\nname: probe\ndescription: d\nlicense: Complete terms in LICENSE.txt\n---\n# Probe\n",
                "LICENSE.txt", "Apache License, Version 2.0\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Moved("LICENSE.txt", "references/LICENSE.txt", 1, true, null)), converted.conversion().moved());
        assertEquals("---\nname: probe\ndescription: d\nlicense: Complete terms in references/LICENSE.txt\n---\n# Probe\n",
                written(converted).get("SKILL.md"));
    }

    @Test
    void aFolderOfDataMovesWholeUnderReferencesAndOneWithAScriptUnderTools() throws Exception {
        var dir = skill("SKILL.md", HEAD + "\nData lives in `datasets/`; templates in `templates/page.html`.\n",
                "datasets/a.csv", "x\n", "datasets/b.csv", "y\n",
                "templates/page.html", "<html></html>\n", "templates/build.js", "console.log(1)\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Moved("datasets/", "references/datasets/", 2, true, null),
                new Moved("templates/", "tools/templates/", 2, true, null)), converted.conversion().moved());
        assertEquals(HEAD + "\nData lives in `references/datasets/`; templates in `tools/templates/page.html`.\n",
                written(converted).get("SKILL.md"));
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
        var dir = skill("SKILL.md", HEAD, "docs/examples", "A file named examples.\n", "examples/a.md", "A.\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Moved("docs/examples", "references/examples", 1, false, null),
                new Moved("examples/", "references/examples-2/", 1, false, null)), converted.conversion().moved());
        assertEquals(Map.of("SKILL.md", HEAD, "references/examples", "A file named examples.\n",
                "references/examples-2/a.md", "A.\n"), written(converted));
    }

    @Test
    void aFlattenedFileUnderAPathARootFileTookKeepsItsFolder() throws Exception {
        var dir = skill("SKILL.md", HEAD, "examples", "A file named examples.\n", "docs/examples/a.md", "A.\n");

        var converted = SkillVaultConverter.convert(dir);

        assertEquals(List.of(new Moved("examples", "references/examples", 1, false, null),
                new Moved("docs/examples/a.md", "references/docs/examples/a.md", 1, false,
                        "kept its folder: examples at the root took references/examples")), converted.conversion().moved());
        assertEquals(Map.of("SKILL.md", HEAD, "references/examples", "A file named examples.\n",
                "references/docs/examples/a.md", "A.\n"), written(converted));
    }

    /** The executable bit alone makes a file a tool, text or not. */
    @Test
    void anExecutableFileIsATool() throws Exception {
        var dir = skill("SKILL.md", HEAD, "run", "echo hi\n", "notes", "echo hi\n");
        Files.setPosixFilePermissions(dir.resolve("run"), java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));

        var moved = SkillVaultConverter.convert(dir).conversion().moved();

        assertEquals(List.of(new Moved("notes", "references/notes", 1, false, null),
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

        assertEquals(List.of(Check.moved("tools/search.py", "datasets/", "references/datasets/")), c.checks());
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
        Files.setPosixFilePermissions(locked, java.nio.file.attribute.PosixFilePermissions.fromString("---------"));
        try {
            assertFalse(SkillVaultConverter.isOldFormat(dir));
        } finally {
            Files.setPosixFilePermissions(locked, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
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
