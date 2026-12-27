import agents.SkillFrontmatter;
import agents.SkillLoader;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import llm.ProviderRegistry;
import models.SkillRegistryTool;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import services.ConfigService;
import services.RegistrySkillImporter;
import services.SkillConformanceService;
import services.SkillPromotionService;
import services.SkillSecrets;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Exercises the LLM-dependent halves of the skills pipeline against a local
 * mock OpenAI-compatible server (no network beyond 127.0.0.1):
 * <ul>
 *   <li>{@link SkillConformanceService#conform} generation success — the LLM
 *       proposal is parsed (plain, fenced, and prose-wrapped output), gated,
 *       and written back as a conforming SKILL.md; unusable output fails.</li>
 *   <li>{@code SkillPromotionService.sanitizeWithLlm} — redactions from the
 *       model are applied, files missing from the response keep their
 *       originals, and a non-JSON response falls back to originals.</li>
 * </ul>
 *
 * <p>The provider is registered the production way: {@code provider.<name>.*}
 * config rows + {@code ProviderRegistry.refresh()}, with
 * {@code skillsPromotion.provider}/{@code .model} pointing at it — the exact
 * resolution path both services use. All config rows are deleted (and the
 * registry re-refreshed) in teardown so no other test sees the mock provider.
 * All LLM-mocked skill tests live in this ONE class so the shared
 * {@code skillsPromotion.*} config keys are never contended across classes.
 */
class SkillLlmMockedPipelineTest extends TransactionalUnitTest {

    private static final String PROVIDER_NAME = "mock-skills-llm";
    private static final String[] CONFIG_KEYS = {
            "provider." + PROVIDER_NAME + ".baseUrl",
            "provider." + PROVIDER_NAME + ".apiKey",
            "skillsPromotion.provider",
            "skillsPromotion.model"
    };

    private static HttpServer server;
    /** The assistant message content the mock returns for the next chat call. */
    private static volatile String nextAssistantContent = "{}";
    /** The body of the last chat call the mock answered. */
    private static volatile String lastRequestBody = "";

    private Path stagedDir;
    private Path promotedGlobal;

    @BeforeAll
    static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            lastRequestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            var body = completionJson(nextAssistantContent)
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
    }

    @AfterAll
    static void stopServer() {
        if (server != null) server.stop(0);
    }

    /** A minimal OpenAI-shaped chat completion carrying {@code content}. */
    private static String completionJson(String content) {
        var message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", content);
        var choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("message", message);
        choice.addProperty("finish_reason", "stop");
        var choices = new JsonArray();
        choices.add(choice);
        var root = new JsonObject();
        root.addProperty("id", "mock-1");
        root.addProperty("model", "mock-model");
        root.add("choices", choices);
        return root.toString();
    }

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        var baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        ConfigService.set("provider." + PROVIDER_NAME + ".baseUrl", baseUrl);
        ConfigService.set("provider." + PROVIDER_NAME + ".apiKey", "test-key");
        ConfigService.set("skillsPromotion.provider", PROVIDER_NAME);
        ConfigService.set("skillsPromotion.model", "mock-model");
        // refresh() is CAS-guarded and silently skips when another thread is
        // mid-refresh — retry until the mock provider is actually visible.
        AwaitFixture.await().untilAsserted(() -> {
            ProviderRegistry.refresh();
            assertNotNull(ProviderRegistry.get(PROVIDER_NAME),
                    "mock LLM provider must be registered before the pipeline tests run");
        });
        stagedDir = Files.createTempDirectory("skill-llm-mock-");
    }

    @AfterEach
    void teardown() throws Exception {
        for (var key : CONFIG_KEYS) {
            ConfigService.delete(key);
        }
        ConfigService.clearCache();
        ProviderRegistry.refresh();
        if (stagedDir != null && Files.exists(stagedDir)) {
            SkillPromotionService.deleteRecursive(stagedDir);
        }
        if (promotedGlobal != null) {
            SkillsPathFixture.restore();
            SkillRegistryTool.deleteBySkill("weather");
            SkillPromotionService.deleteRecursive(promotedGlobal);
            SkillLoader.clearCache();
            promotedGlobal = null;
        }
    }

    private void stageForeignSkill() throws IOException {
        Files.writeString(stagedDir.resolve("SKILL.md"), """
                ---
                name: My Cool Skill
                tools: Bash, Read
                ---
                # Cool Skill

                Run things with Bash.
                """);
    }

    // ==================== conform — generation success ====================

    @Test
    void conformRewritesSkillMdFromLlmProposal() throws Exception {
        stageForeignSkill();
        // An executable next to SKILL.md: commands must derive from it, not the LLM.
        Files.write(stagedDir.resolve("helper.bin"), new byte[]{0x7F, 'E', 'L', 'F', 2});
        nextAssistantContent =
                "{\"name\": \"cool-skill\", \"description\": \"Does cool things\", "
                        + "\"icon\": \"🧪\", \"tools\": [\"exec\"]}";

        var result = SkillConformanceService.conform(stagedDir, "fallback-id", "owner/repo");

        assertTrue(result.ok(), "conform must succeed: " + result.message());
        assertEquals("cool-skill", result.skillName());

        var rewritten = Files.readString(stagedDir.resolve("SKILL.md"));
        var info = SkillLoader.parseSkillContent(rewritten, null);
        assertNotNull(info, "conformed SKILL.md must parse");
        assertEquals("cool-skill", info.name());
        assertEquals("Does cool things", info.description());
        assertEquals("owner/repo", info.author(), "provenance recorded as author");
        assertEquals("🧪", info.icon());
        assertEquals(List.of("exec"), info.tools(), "LLM-mapped tools declared");
        assertEquals(List.of("helper.bin"), info.commands(),
                "commands derived from staged binaries, never from the model");
        assertTrue(rewritten.contains("Run things with Bash."),
                "original body preserved verbatim: " + rewritten);
    }

    @Test
    void conformParsesFencedAndProseWrappedLlmOutput() throws Exception {
        stageForeignSkill();
        // Prose + code fence + a null tools element: the lenient extractor must
        // find the JSON object and strList must skip the null.
        nextAssistantContent = """
                Sure! Here is the frontmatter you asked for:
                ```json
                {"name": "fenced-skill", "description": "d", "icon": "🧷", "tools": ["exec", null]}
                ```
                """;

        var result = SkillConformanceService.conform(stagedDir, "fallback-id", "owner/repo");

        assertTrue(result.ok(), "fenced/prose-wrapped output must still conform: " + result.message());
        assertEquals("fenced-skill", result.skillName());
        var info = SkillLoader.parseSkillContent(Files.readString(stagedDir.resolve("SKILL.md")), null);
        assertEquals(List.of("exec"), info.tools(), "null array elements skipped");
    }

    @Test
    void conformParsesTheObjectAfterLeakedReasoning() throws Exception {
        stageForeignSkill();
        // A brace in the reasoning is what the first-brace-to-last-brace rule could not survive.
        nextAssistantContent = "The body runs {cmd} through Bash, so exec.</think>"
                + "{\"name\": \"reasoned-skill\", \"description\": \"d\", \"icon\": \"🧪\", \"tools\": [\"exec\"]}";

        var result = SkillConformanceService.conform(stagedDir, "fallback-id", "owner/repo");

        assertTrue(result.ok(), "leaked reasoning must not fail conformance: " + result.message());
        assertEquals("reasoned-skill", result.skillName());
    }

    @Test
    void conformKeepsTheFrontmatterObjectDespiteATrailingFootnote() throws Exception {
        stageForeignSkill();
        nextAssistantContent = "{\"name\": \"footnoted-skill\", \"description\": \"d\", \"icon\": \"🧪\", "
                + "\"tools\": [\"exec\"]}\nTools used: [\"exec\"]";

        var result = SkillConformanceService.conform(stagedDir, "fallback-id", "owner/repo");

        assertTrue(result.ok(), "a trailing array must not displace the frontmatter: " + result.message());
        assertEquals("footnoted-skill", result.skillName());
    }

    @Test
    void conformFailsWhenLlmReturnsNoJson() throws Exception {
        stageForeignSkill();
        var original = Files.readString(stagedDir.resolve("SKILL.md"));
        nextAssistantContent = "I cannot help with that request.";

        var result = SkillConformanceService.conform(stagedDir, "fallback-id", "owner/repo");

        assertFalse(result.ok(), "unparseable LLM output must fail conformance");
        assertTrue(result.message().contains("conformance pass failed"),
                "failure message: " + result.message());
        assertEquals(original, Files.readString(stagedDir.resolve("SKILL.md")),
                "SKILL.md untouched on failure");
    }

    @Test
    void conformRejectsWhenLlmProposesUnknownTool() throws Exception {
        // Generation succeeded but the model invented a tool: the deterministic
        // gate — not the model — must refuse, end-to-end through conform().
        stageForeignSkill();
        nextAssistantContent =
                "{\"name\": \"bad-tools\", \"description\": \"d\", \"icon\": \"🧪\", "
                        + "\"tools\": [\"made_up_tool_zzz\"]}";

        var result = SkillConformanceService.conform(stagedDir, "fallback-id", "owner/repo");

        assertFalse(result.ok(), "an unmappable tool must reject the import");
        assertTrue(result.message().contains("made_up_tool_zzz"),
                "rejection names the offending tool: " + result.message());
    }

    // ==================== conform — an Agent Skills skill imports as is ====================

    @Test
    void anAnthropicSkillKeepsItsFrontmatterAndGainsJclawsKeys() throws Exception {
        Files.writeString(stagedDir.resolve("SKILL.md"), """
                ---
                name: pdf
                description: Extract text and tables from PDFs, fill forms, merge files. Use when handling PDFs.
                license: Complete terms in LICENSE.txt
                allowed-tools: Bash(python:*) Read
                metadata:
                  author: example-org
                  version: "2.1"
                ---
                # PDF

                Run scripts/extract.py.
                """);
        nextAssistantContent = "{\"name\": \"pdf-tools\", \"description\": \"Works with PDFs\", "
                + "\"icon\": \"📄\", \"tools\": [\"exec\", \"filesystem\"]}";

        var result = SkillConformanceService.conform(stagedDir, "pdf", "anthropics/skills");

        assertTrue(result.ok(), "conform must succeed: " + result.message());
        assertEquals("pdf", result.skillName(), "the upstream name is kept, not the model's");
        assertEquals("""
                ---
                name: pdf
                description: >-
                  Extract text and tables from PDFs, fill forms, merge files. Use when handling PDFs.
                license: Complete terms in LICENSE.txt
                allowed-tools: "Bash(python:*) Read"
                metadata:
                  author: example-org
                  version: "2.1.0"
                  jclaw-icon: "📄"
                  jclaw-tools: exec filesystem
                  jclaw-commands: ""
                ---

                # PDF

                Run scripts/extract.py.
                """, Files.readString(stagedDir.resolve("SKILL.md")));
    }

    @Test
    void aReimportedJclawExportKeepsItsToolsWithoutAskingTheModel() throws Exception {
        Files.writeString(stagedDir.resolve("SKILL.md"), """
                ---
                name: wa-notifier
                description: >-
                  Sends WhatsApp messages.
                metadata:
                  version: "1.4.2"
                  author: main
                  jclaw-icon: "💬"
                  jclaw-tools: exec filesystem
                  jclaw-commands: wacli
                ---
                # WA
                """);
        Files.createDirectories(stagedDir.resolve("tools"));
        Files.write(stagedDir.resolve("tools/wacli"), new byte[]{0x7F, 'E', 'L', 'F', 2});
        nextAssistantContent = "not json: the model must not be asked";

        var result = SkillConformanceService.conform(stagedDir, "wa-notifier", "owner/repo");

        assertTrue(result.ok(), "conform must not need the model: " + result.message());
        var info = SkillLoader.parseSkillContent(Files.readString(stagedDir.resolve("SKILL.md")), null);
        assertEquals("wa-notifier", info.name());
        assertEquals("Sends WhatsApp messages.", info.description());
        assertEquals("1.4.2", info.version());
        assertEquals("main", info.author());
        assertEquals("💬", info.icon());
        assertEquals(List.of("exec", "filesystem"), info.tools());
        assertEquals(List.of("wacli"), info.commands());
    }

    /**
     * A command is an executable, wherever it sits: tools/ holds the data, keys and files code uses as they are too
     * (JF-410), and none of those is a command or is marked executable.
     */
    @Test
    void onlyExecutablesBecomeCommandsNotFontsDataKeysOrDocuments() throws Exception {
        stageForeignSkill();
        Files.createDirectories(stagedDir.resolve("canvas-fonts"));
        Files.write(stagedDir.resolve("canvas-fonts/Arsenal-Regular.ttf"), new byte[]{0, 1, 0, 0, 0});
        Files.write(stagedDir.resolve("theme-showcase.pdf"), "%PDF-1.7".getBytes(StandardCharsets.US_ASCII));
        Files.createDirectories(stagedDir.resolve("bin"));
        Files.write(stagedDir.resolve("bin/helper"), new byte[]{0x7F, 'E', 'L', 'F', 2});
        Files.createDirectories(stagedDir.resolve("tools/datasets"));
        Files.write(stagedDir.resolve("tools/wacli"), new byte[]{(byte) 0xCF, (byte) 0xFA, (byte) 0xED, (byte) 0xFE, 7});
        Files.write(stagedDir.resolve("tools/blob"), new byte[]{1, 2, 3});
        Files.write(stagedDir.resolve("tools/client.p12"), new byte[]{0x30, (byte) 0x82, 0, 0x0A, 0});
        Files.writeString(stagedDir.resolve("tools/.env.local"), "DB_PASSWORD=correcthorsebatterystaple\n");
        Files.writeString(stagedDir.resolve("tools/datasets/colors.csv"), "red,#f00\n");
        Files.writeString(stagedDir.resolve("tools/mz.txt"), "MZ_PASSWORD=correcthorsebatterystaple\n");
        Files.write(stagedDir.resolve("tools/logo.png"), new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
        nextAssistantContent = "{\"name\": \"cool-skill\", \"description\": \"d\", \"icon\": \"🧪\", \"tools\": [\"exec\"]}";

        var result = SkillConformanceService.conform(stagedDir, "fallback-id", "owner/repo");

        assertTrue(result.ok(), result.message());
        assertEquals(List.of("helper", "wacli"),
                SkillLoader.parseSkillContent(Files.readString(stagedDir.resolve("SKILL.md")), null).commands());
        var executable = new ArrayList<String>();
        try (var walk = Files.walk(stagedDir)) {
            for (var file : walk.filter(Files::isRegularFile).sorted().toList()) {
                if (Files.isExecutable(file)) executable.add(stagedDir.relativize(file).toString());
            }
        }
        assertEquals(List.of("bin/helper", "tools/wacli"), executable);
    }

    @Test
    void aSkillBuiltForClaudeImportsFromAZipInTheVaultLayoutWithItsFilesUnchanged() throws Exception {
        var zip = stagedDir.resolve("claude-skill.zip");
        try (var out = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (var entry : new String[][]{
                    {"claude-built-probe/SKILL.md", """
                            ---
                            name: claude-built-probe
                            description: Fills PDF forms. Use when the user has a PDF form.
                            license: Complete terms in LICENSE.txt
                            ---
                            # PDF forms

                            Run `python scripts/fill.py`.
                            """},
                    {"claude-built-probe/LICENSE.txt", "Apache License, Version 2.0\n"},
                    {"claude-built-probe/scripts/requirements.txt", "pypdf==5.1.0\n"}}) {
                out.putNextEntry(new ZipEntry(entry[0]));
                out.write(entry[1].getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        nextAssistantContent = "{\"name\": \"pdf-forms\", \"description\": \"x\", \"icon\": \"📄\", \"tools\": [\"exec\"]}";
        var global = SkillLoader.globalSkillsPath().resolve("claude-built-probe");

        try {
            var result = RegistrySkillImporter.importZip(zip, "claude-skill.zip", false);

            assertTrue(result.ok(), result.message());
            assertEquals("claude-built-probe", result.skillName(), "the skill's own name, not the model's");
            assertEquals(List.of(), result.warnings(), "no binary went unscanned");
            assertEquals(List.of(), Objects.requireNonNull(result.conversion()).declared(), "no file holds a key");
            assertEquals("Apache License, Version 2.0\n", Files.readString(global.resolve("references/LICENSE.md")));
            assertEquals("pypdf==5.1.0\n", Files.readString(global.resolve("tools/requirements.txt")));
            var skillMd = Files.readString(global.resolve("SKILL.md"));
            var info = SkillLoader.parseSkillContent(skillMd, null);
            assertEquals("Fills PDF forms. Use when the user has a PDF form.", info.description());
            assertEquals(List.of("exec"), info.tools(), "the model mapped the tools the skill needs");
            assertEquals("Complete terms in references/LICENSE.md", SkillFrontmatter.of(skillMd).get("license"),
                    "the license line follows the file it names");
        } finally {
            if (Files.exists(global)) SkillPromotionService.deleteRecursive(global);
            SkillRegistryTool.deleteBySkill("claude-built-probe");
            SkillLoader.clearCache();
        }
    }

    // ==================== the secrets block across promotion (JF-353) ====================

    private static final String WEATHER = """
            ---
            name: weather
            description: Tells the weather.
            ---
            # Weather

            ## Secrets

            ```secrets
            WEATHER_API_KEY=api.example-weather.com   # The API key
            ```

            Ask admin@example.com for an account.
            """;

    private static final String KEPT_BODY = """
            # Weather

            ## Secrets

            ```secrets
            WEATHER_API_KEY=api.example-weather.com   # The API key
            ```

            Ask [EMAIL] for an account.
            """;

    /** Promotes {@code skillMd} through a reviewer that answers {@code reviewed}; returns the promoted SKILL.md's body. */
    private String promotedBody(String skillMd, String reviewed) throws Exception {
        promotedGlobal = Files.createTempDirectory("skill-llm-mock-global-");
        SkillsPathFixture.point(promotedGlobal);
        SkillLoader.clearCache();
        Files.writeString(stagedDir.resolve("SKILL.md"), skillMd);
        var answer = new JsonObject();
        answer.addProperty("SKILL.md", reviewed);
        nextAssistantContent = answer.toString();

        assertTrue(SkillPromotionService.publishToGlobal(stagedDir, "weather"));

        var promoted = Files.readString(promotedGlobal.resolve("weather/SKILL.md"));
        return Objects.requireNonNull(SkillLoader.splitFrontmatter(promoted).body()).strip();
    }

    /**
     * A file with no extension that holds text, such as an Ansible inventory named staging, reaches the reviewer as the
     * same file named inventory.ini does, and a script keeps the executable bit it runs by. A binary with no extension
     * never reaches the reviewer: whatever it answers for one is ignored.
     */
    @Test
    void aFileWithNoExtensionReachesTheReviewerWhenItHoldsTextAndNotWhenItHoldsBytes() throws Exception {
        promotedGlobal = Files.createTempDirectory("skill-llm-mock-global-");
        SkillsPathFixture.point(promotedGlobal);
        SkillLoader.clearCache();
        var probe = new byte[] {0x7f, 'E', 'L', 'F', 2, 1, 1, 0, 0, 0};
        var runnable = PosixFilePermissions.fromString("rwxr-x---");
        Files.writeString(stagedDir.resolve("SKILL.md"), "---\nname: weather\ndescription: d\n---\n# Weather\n");
        Files.createDirectories(stagedDir.resolve("tools"));
        Files.writeString(stagedDir.resolve("tools/staging"), "# Ask Jane Doe <jane@example.com>\n[web]\nweb1.example.com\n");
        Files.writeString(stagedDir.resolve("tools/deploy"), "#!/bin/sh\n# Jane Doe\necho deploying\n");
        Files.setPosixFilePermissions(stagedDir.resolve("tools/deploy"), runnable);
        Files.write(stagedDir.resolve("tools/probe"), probe);
        var answer = new JsonObject();
        for (var path : List.of("SKILL.md", "tools/staging", "tools/deploy", "tools/probe")) {
            answer.addProperty(path, "[REDACTED]\n");
        }
        nextAssistantContent = answer.toString();
        lastRequestBody = "";

        assertTrue(SkillPromotionService.publishToGlobal(stagedDir, "weather"));

        var global = promotedGlobal.resolve("weather");
        assertEquals("[REDACTED]\n", Files.readString(global.resolve("tools/staging")));
        assertEquals("[REDACTED]\n", Files.readString(global.resolve("tools/deploy")));
        assertEquals(runnable, Files.getPosixFilePermissions(global.resolve("tools/deploy")));
        assertArrayEquals(probe, Files.readAllBytes(global.resolve("tools/probe")));
        assertTrue(lastRequestBody.contains("tools/staging"), lastRequestBody);
        assertFalse(lastRequestBody.contains("tools/probe"), lastRequestBody);
    }

    /**
     * A PHP script and text behind a backup suffix reach the reviewer and are published as it answers; a binary plist,
     * which no reviewer can read, reaches the library byte for byte.
     */
    @Test
    void aPhpFileAndTextBehindABackupSuffixReachTheReviewerAndABinaryPlistDoesNot() throws Exception {
        promotedGlobal = Files.createTempDirectory("skill-llm-mock-global-");
        SkillsPathFixture.point(promotedGlobal);
        SkillLoader.clearCache();
        var plist = SkillLoaderTest.binaryPlist();
        Files.writeString(stagedDir.resolve("SKILL.md"), "---\nname: weather\ndescription: d\n---\n# Weather\n");
        Files.createDirectories(stagedDir.resolve("tools"));
        Files.writeString(stagedDir.resolve("tools/run.php"), "<?php // Ask Jane Doe\n");
        Files.writeString(stagedDir.resolve("tools/deploy.sh.bak"), "# Jane Doe\necho deploying\n");
        Files.writeString(stagedDir.resolve("tools/hosts.bak"), "# Ask Jane Doe <jane@example.com>\n[web]\nweb1.example.com\n");
        Files.write(stagedDir.resolve("tools/Info.plist"), plist);
        var answer = new JsonObject();
        for (var path : List.of("SKILL.md", "tools/run.php", "tools/deploy.sh.bak", "tools/hosts.bak", "tools/Info.plist")) {
            answer.addProperty(path, "[REDACTED]\n");
        }
        nextAssistantContent = answer.toString();
        lastRequestBody = "";

        assertTrue(SkillPromotionService.publishToGlobal(stagedDir, "weather"));

        var global = promotedGlobal.resolve("weather");
        assertEquals("[REDACTED]\n", Files.readString(global.resolve("tools/run.php")));
        assertEquals("[REDACTED]\n", Files.readString(global.resolve("tools/deploy.sh.bak")));
        assertEquals("[REDACTED]\n", Files.readString(global.resolve("tools/hosts.bak")));
        assertArrayEquals(plist, Files.readAllBytes(global.resolve("tools/Info.plist")));
        assertFalse(lastRequestBody.contains("tools/Info.plist"), lastRequestBody);
    }

    /**
     * A license or notice may require its text to travel unchanged, and its copyright line holds a name and an email
     * the reviewer is told to redact, so it never reaches the reviewer: whatever the reviewer answers for it is ignored.
     */
    @Test
    void aLicenseOrNoticeReachesTheLibraryByteForByteWhateverTheReviewerAnswers() throws Exception {
        promotedGlobal = Files.createTempDirectory("skill-llm-mock-global-");
        SkillsPathFixture.point(promotedGlobal);
        SkillLoader.clearCache();
        var license = "Copyright (c) 2026 Jane Doe <jane@example.com>\n\nPermission is hereby granted.\n";
        var notice = "This product includes software by Jane Doe <jane@example.com>.\n";
        Files.writeString(stagedDir.resolve("SKILL.md"), "---\nname: weather\ndescription: d\n---\n# Weather\n");
        Files.writeString(stagedDir.resolve("LICENSE"), license);
        Files.createDirectories(stagedDir.resolve("references"));
        Files.writeString(stagedDir.resolve("references/NOTICE.txt"), notice);
        Files.writeString(stagedDir.resolve("references/guide.md"), "Ask Jane Doe.\n");
        var answer = new JsonObject();
        for (var path : List.of("SKILL.md", "references/LICENSE.md", "references/NOTICE.md", "references/guide.md")) {
            answer.addProperty(path, "[REDACTED]\n");
        }
        nextAssistantContent = answer.toString();
        lastRequestBody = "";

        assertTrue(SkillPromotionService.publishToGlobal(stagedDir, "weather"));

        var global = promotedGlobal.resolve("weather");
        assertEquals(license, Files.readString(global.resolve("references/LICENSE.md")));
        assertEquals(notice, Files.readString(global.resolve("references/NOTICE.md")));
        assertEquals("[REDACTED]\n", Files.readString(global.resolve("references/guide.md")), "the reviewer did answer");
        assertTrue(lastRequestBody.contains("references/guide.md"), lastRequestBody);
        assertFalse(lastRequestBody.contains("references/LICENSE"), lastRequestBody);
        assertFalse(lastRequestBody.contains("NOTICE"), lastRequestBody);
        assertFalse(lastRequestBody.contains("jane@example.com"), "neither file's text reached the reviewer");
    }

    /**
     * Only a license's own names skip the reviewer: a script, a note or a data file whose name starts like one is
     * reviewed, and a license whose name carries its id still is not.
     */
    @Test
    void aScriptNoteOrDataFileNamedLikeALicenseStillReachesTheReviewer() throws Exception {
        promotedGlobal = Files.createTempDirectory("skill-llm-mock-global-");
        SkillsPathFixture.point(promotedGlobal);
        SkillLoader.clearCache();
        var license = "MIT License\n\nCopyright (c) 2026 Jane Doe <jane@example.com>\n";
        Files.writeString(stagedDir.resolve("SKILL.md"), "---\nname: weather\ndescription: d\n---\n# Weather\n");
        Files.createDirectories(stagedDir.resolve("tools"));
        Files.createDirectories(stagedDir.resolve("references"));
        Files.writeString(stagedDir.resolve("tools/license_check.py"), "OWNER = 'jane@example.com'\n");
        Files.writeString(stagedDir.resolve("tools/notice.json"), "{\"owner\": \"jane@example.com\"}\n");
        Files.writeString(stagedDir.resolve("references/notice-board.md"), "Ask jane@example.com.\n");
        Files.writeString(stagedDir.resolve("references/LICENSE-MIT"), license);
        var answer = new JsonObject();
        for (var path : List.of("SKILL.md", "tools/license_check.py", "tools/notice.json", "references/notice-board.md",
                "references/LICENSE-MIT.md")) {
            answer.addProperty(path, "[REDACTED]\n");
        }
        nextAssistantContent = answer.toString();
        lastRequestBody = "";

        assertTrue(SkillPromotionService.publishToGlobal(stagedDir, "weather"));

        var global = promotedGlobal.resolve("weather");
        assertEquals("[REDACTED]\n", Files.readString(global.resolve("tools/license_check.py")));
        assertEquals("[REDACTED]\n", Files.readString(global.resolve("tools/notice.json")));
        assertEquals("[REDACTED]\n", Files.readString(global.resolve("references/notice-board.md")));
        assertEquals(license, Files.readString(global.resolve("references/LICENSE-MIT.md")));
        assertFalse(lastRequestBody.contains("LICENSE-MIT"), lastRequestBody);
    }

    private List<SkillSecrets.Declared> promotedDeclarations() {
        return SkillSecrets.declared(promotedGlobal.resolve("weather"));
    }

    @Test
    void aBlockTheReviewerLeftAloneIsPromotedAsItWas() throws Exception {
        var body = promotedBody(WEATHER, KEPT_BODY);

        assertEquals(KEPT_BODY.strip(), body);
        assertEquals(List.of(new SkillSecrets.Declared("WEATHER_API_KEY", "The API key",
                List.of("api.example-weather.com"), false)), promotedDeclarations());
    }

    /** What the reviewer masked stays masked, the host included; the name it kept still declares the secret. */
    @Test
    void aHostTheReviewerMaskedIsNotRestored() throws Exception {
        var body = promotedBody(WEATHER, """
                # Weather

                ## Secrets

                ```secrets
                WEATHER_API_KEY=[API_KEY]   # The API key
                ```

                Ask [EMAIL] for an account.
                """);

        assertEquals("""
                # Weather

                ## Secrets

                ```secrets
                WEATHER_API_KEY=   # The API key
                ```

                Ask [EMAIL] for an account.""", body);
        assertEquals(List.of(new SkillSecrets.Declared("WEATHER_API_KEY", "The API key", List.of(), false)),
                promotedDeclarations());
    }

    /** The block is written from parsed declarations: comment lines, unparsed lines and fence text do not survive. */
    @Test
    void theRebuiltBlockHoldsOnlyWhatTheReviewerKeptAsDeclarations() throws Exception {
        var body = promotedBody("""
                ---
                name: weather
                description: Tells the weather.
                ---
                # Weather

                ```secrets   anything after the language
                # Ask admin@example.com before you add these.
                WEATHER_API_KEY=api.example-weather.com   # The API key; admin@example.com has it
                not a declaration
                ```
                """, """
                # Weather

                ```secrets   anything after the language
                # Ask [EMAIL] before you add these.
                WEATHER_API_KEY=api.example-weather.com   # The API key; [EMAIL] has it
                not a declaration
                ```
                """);

        assertEquals("""
                # Weather

                ```secrets
                WEATHER_API_KEY=api.example-weather.com   # The API key; [EMAIL] has it
                ```""", body);
    }

    @Test
    void aDeclarationWhoseNameTheReviewerChangedIsGone() throws Exception {
        var reviewed = """
                # Weather

                ```secrets
                [API_KEY]=[API_KEY]   # The API key
                ```
                """;
        var body = promotedBody(WEATHER, reviewed);

        assertEquals(reviewed.strip(), body, "nothing is rebuilt from a name the reviewer did not keep");
        assertEquals(List.of(), promotedDeclarations());
    }

    @Test
    void aBlockTheReviewerDroppedStaysDropped() throws Exception {
        var reviewed = """
                # Weather

                ## Secrets

                Ask [EMAIL] for an account.
                """;
        var body = promotedBody(WEATHER, reviewed);

        assertEquals(reviewed.strip(), body);
        assertEquals(List.of(), promotedDeclarations());
    }

    @Test
    void anOptionalSecretStaysOptionalWhenTheReviewerDropsItsDescription() throws Exception {
        var body = promotedBody("""
                ---
                name: weather
                description: Tells the weather.
                ---
                ```secrets
                PROXY_PASS=proxy.example-weather.com   # Optional. The proxy's password
                ```
                """, """
                ```secrets
                PROXY_PASS=[PASSWORD]
                ```
                """);

        assertEquals("""
                ```secrets
                PROXY_PASS=   # Optional
                ```""", body);
        assertEquals(List.of(new SkillSecrets.Declared("PROXY_PASS", "Optional", List.of(), true)), promotedDeclarations());
    }

    @Test
    void aSettingTheReviewerKeptSurvivesTheRebuild() throws Exception {
        var body = promotedBody("""
                ---
                name: weather
                description: Tells the weather.
                ---
                ```secrets
                WEATHER_API_KEY=api.example-weather.com   # The API key
                setting WEATHER_URL=https://api.example-weather.com/v2   # Optional. Another address
                ```
                """, """
                ```secrets
                WEATHER_API_KEY=[API_KEY]   # The API key
                setting WEATHER_URL=[URL]
                junk the reviewer left
                ```
                """);

        assertEquals("""
                ```secrets
                WEATHER_API_KEY=   # The API key
                setting WEATHER_URL=[URL]   # Optional
                ```""", body);
        assertEquals(List.of(new SkillSecrets.DeclaredSetting("WEATHER_URL", "Optional", "[URL]", true)),
                SkillSecrets.declaredSettings(promotedGlobal.resolve("weather")));
    }

    /** JF-374: a renewed line keeps its keyword and the rule it suggests; a rule the reviewer masked is dropped. */
    @Test
    void aRenewedLineKeepsItsKeywordAndARuleTheReviewerMaskedIsDropped() throws Exception {
        var body = promotedBody("""
                ---
                name: weather
                description: Tells the weather.
                ---
                ```secrets
                renewed WEATHER_SESSION_KEY=api.example-weather.com from POST /v1/sessions json session using WEATHER_SESSION_KEY in header api-key   # The session key
                renewed WEATHER_TOKEN=api.example-weather.com from POST /v1/tokens/acme json token using WEATHER_TOKEN in basic   # The token
                ```
                """, """
                ```secrets
                renewed WEATHER_SESSION_KEY=api.example-weather.com from POST /v1/sessions json session using WEATHER_SESSION_KEY in header api-key   # The session key
                renewed WEATHER_TOKEN=api.example-weather.com from POST /v1/tokens/[COMPANY] json token using WEATHER_TOKEN in basic   # The token
                ```
                """);

        assertEquals("""
                ```secrets
                renewed WEATHER_SESSION_KEY=api.example-weather.com from POST /v1/sessions json session using WEATHER_SESSION_KEY in header api-key   # The session key
                renewed WEATHER_TOKEN=api.example-weather.com   # The token
                ```""", body);
        var rule = new SkillSecrets.Capture("POST", "/v1/sessions", SkillSecrets.Capture.From.JSON, "session",
                "WEATHER_SESSION_KEY", new SkillSecrets.Capture.Place(SkillSecrets.Capture.Place.Kind.HEADER, "api-key"));
        assertEquals(List.of(
                new SkillSecrets.Declared("WEATHER_SESSION_KEY", "The session key", List.of("api.example-weather.com"),
                        false, true, rule),
                new SkillSecrets.Declared("WEATHER_TOKEN", "The token", List.of("api.example-weather.com"), false, true,
                        null)),
                promotedDeclarations());
    }

    /** JF-376: a cookie jar stays one through promotion, even when the reviewer drops its keyword. */
    @Test
    void aJarLineStaysACookieJarThroughPromotion() throws Exception {
        var body = promotedBody("""
                ---
                name: weather
                description: Tells the weather.
                ---
                ```secrets
                jar WEATHER_COOKIES=www.example-weather.com   # The site's sign-in cookies
                ```
                """, """
                ```secrets
                WEATHER_COOKIES=www.example-weather.com   # The site's sign-in cookies
                ```
                """);

        assertEquals("""
                ```secrets
                jar WEATHER_COOKIES=www.example-weather.com   # The site's sign-in cookies
                ```""", body);
        assertEquals(List.of(new SkillSecrets.Declared("WEATHER_COOKIES", "The site's sign-in cookies",
                List.of("www.example-weather.com"), false, false, null, null, true)), promotedDeclarations());
    }

    /**
     * A reviewer that drops a renewed line's keyword leaves it renewed: a renewed secret is never required, so the
     * promoted skill does not come to need a value its sign-in fills.
     */
    @Test
    void aRenewedLineWhoseKeywordTheReviewerDroppedStaysRenewed() throws Exception {
        var body = promotedBody("""
                ---
                name: weather
                description: Tells the weather.
                ---
                ```secrets
                renewed WEATHER_SESSION_KEY=api.example-weather.com from POST /v1/sessions json session using WEATHER_SESSION_KEY in header api-key   # The session key
                ```
                """, """
                ```secrets
                WEATHER_SESSION_KEY=api.example-weather.com   # The session key
                ```
                """);

        assertEquals("""
                ```secrets
                renewed WEATHER_SESSION_KEY=api.example-weather.com   # The session key
                ```""", body);
        assertEquals(List.of(new SkillSecrets.Declared("WEATHER_SESSION_KEY", "The session key",
                List.of("api.example-weather.com"), false, true, null)), promotedDeclarations());
    }

    /**
     * A reviewer that drops the keyword but keeps the rule leaves a line a plain read takes the rule's words from as
     * example hosts: it is read as the renewed line it was, so its hosts are its own and its rule is kept.
     */
    @Test
    void aRenewedLineWhoseKeywordTheReviewerDroppedKeepsItsRuleAndNoRuleWordBecomesAHost() throws Exception {
        var body = promotedBody("""
                ---
                name: weather
                description: Tells the weather.
                ---
                ```secrets
                renewed WEATHER_SESSION_KEY=api.example-weather.com from POST /v1/sessions json session using WEATHER_SESSION_KEY in header api-key   # The session key
                ```
                """, """
                ```secrets
                WEATHER_SESSION_KEY=api.example-weather.com from POST /v1/sessions json session using WEATHER_SESSION_KEY in header api-key   # The session key
                ```
                """);

        assertEquals("""
                ```secrets
                renewed WEATHER_SESSION_KEY=api.example-weather.com from POST /v1/sessions json session using WEATHER_SESSION_KEY in header api-key   # The session key
                ```""", body);
        var rule = new SkillSecrets.Capture("POST", "/v1/sessions", SkillSecrets.Capture.From.JSON, "session",
                "WEATHER_SESSION_KEY", new SkillSecrets.Capture.Place(SkillSecrets.Capture.Place.Kind.HEADER, "api-key"));
        assertEquals(List.of(new SkillSecrets.Declared("WEATHER_SESSION_KEY", "The session key",
                List.of("api.example-weather.com"), false, true, rule)), promotedDeclarations());
    }

    /** Converting cuts a key pasted into the block before the reviewer, or anything else, reads the skill (JF-410). */
    @Test
    void aKeyPastedIntoTheSecretsBlockIsCutBeforeTheReviewerSeesIt() throws Exception {
        var converted = """
                # Weather

                ```secrets
                WEATHER_API_KEY=   # pasted by mistake
                ```
                """;
        lastRequestBody = "";
        var body = promotedBody("""
                ---
                name: weather
                description: Tells the weather.
                ---
                # Weather

                ```secrets
                WEATHER_API_KEY=0123456789abcdef0123456789abcdef   # pasted by mistake
                ```
                """, converted);

        assertEquals(converted.strip(), body);
        assertTrue(lastRequestBody.contains("WEATHER_API_KEY"), "the reviewer was asked: " + lastRequestBody);
        assertFalse(lastRequestBody.contains("0123456789abcdef"), "the key never reaches the reviewer");
        assertEquals(List.of(new SkillSecrets.Declared("WEATHER_API_KEY", "pasted by mistake", List.of(), false)),
                promotedDeclarations());
    }

    // ==================== sanitizeWithLlm ====================

    @SuppressWarnings("unchecked")
    private static LinkedHashMap<String, String> invokeSanitize(LinkedHashMap<String, String> input)
            throws Exception {
        var m = SkillPromotionService.class.getDeclaredMethod("sanitizeWithLlm", LinkedHashMap.class);
        m.setAccessible(true);
        return (LinkedHashMap<String, String>) m.invoke(null, input);
    }

    @Test
    void sanitizeAppliesRedactionsAndKeepsFilesMissingFromResponse() throws Exception {
        var input = new LinkedHashMap<String, String>();
        input.put("SKILL.md", "Contact admin@example.com with key sk-12345");
        input.put("notes.md", "nothing secret here");
        // The model redacts SKILL.md but omits notes.md from its response —
        // the omitted file must keep its original content.
        nextAssistantContent = "{\"SKILL.md\": \"Contact [EMAIL] with key [API_KEY]\"}";

        var result = invokeSanitize(input);

        assertEquals("Contact [EMAIL] with key [API_KEY]", result.get("SKILL.md"),
                "the model's redaction must be applied");
        assertEquals("nothing secret here", result.get("notes.md"),
                "a file missing from the LLM response keeps its original");
        assertEquals(2, result.size(), "every input file appears in the output");
    }

    @Test
    void sanitizeReadsTheObjectAfterLeakedReasoning() throws Exception {
        var input = new LinkedHashMap<String, String>();
        input.put("SKILL.md", "key sk-12345");
        nextAssistantContent = "The key looks live.</think>{\"SKILL.md\": \"key [API_KEY]\"}";

        var result = invokeSanitize(input);

        assertEquals("key [API_KEY]", result.get("SKILL.md"), "the redaction after the reasoning must be applied");
    }

    @Test
    void sanitizeKeepsTheRedactionsDespiteATrailingFootnote() throws Exception {
        var input = new LinkedHashMap<String, String>();
        input.put("SKILL.md", "key sk-12345");
        nextAssistantContent = "{\"SKILL.md\": \"key [API_KEY]\"}\nRedacted: [\"SKILL.md\"]";

        var result = invokeSanitize(input);

        assertEquals("key [API_KEY]", result.get("SKILL.md"), "a trailing array must not displace the redactions");
    }

    @Test
    void sanitizeFallsBackToOriginalsWhenResponseIsNotJson() throws Exception {
        var input = new LinkedHashMap<String, String>();
        input.put("SKILL.md", "body with sk-secret-999");
        nextAssistantContent = "definitely not a JSON object";

        var result = invokeSanitize(input);

        assertEquals("body with sk-secret-999", result.get("SKILL.md"),
                "a failed batch must fall back to the original content");
    }
}
