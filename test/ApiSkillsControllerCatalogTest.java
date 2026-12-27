import agents.SkillLoader;
import com.google.gson.JsonParser;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.Play;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.KeptSkillFiles;
import services.SkillPromotionService;
import services.SkillSecrets;
import services.catalog.CatalogRegistry;
import services.search.MessageSearch;

import java.nio.file.Files;
import java.util.List;

/**
 * Functional HTTP tests for the importable-skills catalog surface of
 * {@code ApiSkillsController}: the catalog selector list ({@code catalogs}),
 * per-catalog browse/search ({@code catalogSearch}), the refresh endpoint
 * ({@code catalogRefresh}), and the validation/failure paths of the import
 * endpoint ({@code catalogImport}).
 *
 * <p>No network: the static (mastra) catalog is seeded through
 * {@code MASTRA.loadForTest} from an inline fixture, so {@code catalogSearch}
 * never triggers the lazy dump download. Refresh is exercised only against the
 * dynamic clawhub catalog (a no-op that reports {@code refreshed=false}) so the
 * real mastra disk cache is never touched. Import is exercised through its
 * fail-fast validations ({@code invalid source} / {@code missing skill id}), and
 * once end to end against a MockWebServer standing in for GitHub, through the
 * {@code jclaw.skills.catalog.github.{api,raw}.url} seam.
 *
 * <p>{@code loadForTest} indexes into the JVM-global Lucene index, which each test
 * opens clean and closes through {@link LuceneTestIndex} (JCLAW-428), as
 * {@code StaticDumpCatalogTest} does.
 */
class ApiSkillsControllerCatalogTest extends FunctionalTest {

    // 3 skills, installs descending so browse order is deterministic.
    private static final String FIXTURE = """
            {
              "scrapedAt": "2026-01-30T04:51:07.907Z",
              "skills": [
                {"skillId":"git-commit-helper","displayName":"Git Commit Helper","source":"a/tools","installs":100,"owner":"a","repo":"tools","githubUrl":"https://github.com/a/tools"},
                {"skillId":"react-dashboard","displayName":"React Dashboard","source":"b/web","installs":90,"owner":"b","repo":"web","githubUrl":"https://github.com/b/web"},
                {"skillId":"docker-deploy","displayName":"Docker Deploy","source":"c/ops","installs":80,"owner":"c","repo":"ops","githubUrl":"https://github.com/c/ops"}
              ]
            }
            """;

    @BeforeEach
    void setup() throws Exception {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
        LuceneTestIndex.openForTest();
        MessageSearch.init();
        CatalogRegistry.MASTRA.loadForTest(FIXTURE);
    }

    @AfterEach
    void teardown() {
        CatalogRegistry.MASTRA.resetForTest();
        LuceneTestIndex.release();
    }

    private void login() {
        var response = POST("/api/auth/login", "application/json",
                "{\"username\": \"admin\", \"password\": \"changeme\"}");
        assertIsOk(response);
    }

    // ==================== Auth gate ====================

    @Test
    void catalogsRequiresAuth() {
        assertEquals(401, GET("/api/skills/catalogs").status.intValue());
    }

    @Test
    void catalogSearchRequiresAuth() {
        assertEquals(401, GET("/api/skills/catalog/search?catalog=mastra").status.intValue());
    }

    @Test
    void catalogRefreshRequiresAuth() {
        var resp = POST("/api/skills/catalog/refresh", "application/json",
                "{\"catalog\": \"clawhub\"}");
        assertEquals(401, resp.status.intValue());
    }

    @Test
    void catalogImportRequiresAuth() {
        var resp = POST("/api/skills/catalog/import", "application/json",
                "{\"source\": \"a/b\", \"skillId\": \"x\"}");
        assertEquals(401, resp.status.intValue());
    }

    // ==================== GET /api/skills/catalogs ====================

    @Test
    void catalogsListsStaticAndDynamicSources() {
        login();
        var resp = GET("/api/skills/catalogs");
        assertIsOk(resp);
        assertContentType("application/json", resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"id\":\"mastra\""), "mastra catalog listed: " + body);
        assertTrue(body.contains("\"type\":\"static\""), "mastra is static: " + body);
        assertTrue(body.contains("\"id\":\"clawhub\""), "clawhub catalog listed: " + body);
        assertTrue(body.contains("\"type\":\"dynamic\""), "clawhub is dynamic: " + body);
        assertTrue(body.contains("\"displayName\""), "selector needs display names: " + body);
    }

    // ==================== GET /api/skills/catalog/search ====================

    @Test
    void catalogSearchBrowsesStaticDumpByInstalls() {
        login();
        var resp = GET("/api/skills/catalog/search?catalog=mastra&pageSize=50");
        assertIsOk(resp);
        assertContentType("application/json", resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"total\":3"), "all fixture skills counted: " + body);
        assertTrue(body.contains("git-commit-helper"), "most-installed present: " + body);
        assertTrue(body.contains("docker-deploy"), "least-installed present: " + body);
        // Blank-query browse orders by installs descending.
        assertTrue(body.indexOf("git-commit-helper") < body.indexOf("react-dashboard"),
                "browse must be installs-descending: " + body);
    }

    @Test
    void catalogSearchHonorsPageSizeAndPage() {
        login();
        var page0 = getContent(GET("/api/skills/catalog/search?catalog=mastra&page=0&pageSize=1"));
        assertTrue(page0.contains("git-commit-helper"), "page 0 carries the top skill: " + page0);
        assertFalse(page0.contains("react-dashboard"), "pageSize=1 must slice: " + page0);

        var page1 = getContent(GET("/api/skills/catalog/search?catalog=mastra&page=1&pageSize=1"));
        assertTrue(page1.contains("react-dashboard"), "page 1 carries the second skill: " + page1);
        assertFalse(page1.contains("git-commit-helper"), "page 1 must not repeat page 0: " + page1);
    }

    @Test
    void catalogSearchTermQueryFiltersViaLucene() {
        login();
        var resp = GET("/api/skills/catalog/search?catalog=mastra&q=react&pageSize=50");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("react-dashboard"), "term match returned: " + body);
        assertFalse(body.contains("docker-deploy"), "non-matching skill filtered out: " + body);
    }

    // ==================== POST /api/skills/catalog/refresh ====================

    @Test
    void catalogRefreshOnDynamicCatalogReportsNotApplicable() {
        login();
        var resp = POST("/api/skills/catalog/refresh", "application/json",
                "{\"catalog\": \"clawhub\"}");
        assertIsOk(resp);
        assertContentType("application/json", resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"catalog\":\"clawhub\""), "echoes the catalog id: " + body);
        assertTrue(body.contains("\"type\":\"dynamic\""), "reports the catalog type: " + body);
        assertTrue(body.contains("\"refreshed\":false"),
                "a live registry has nothing to snapshot-refresh: " + body);
    }

    // ==================== POST /api/skills/catalog/import — validation/failure ====================

    @Test
    void catalogImportRejectsMissingFields() {
        login();
        assertEquals(400,
                POST("/api/skills/catalog/import", "application/json", "{}").status.intValue());
    }

    @Test
    void catalogImportRejectsBodyMissingSkillId() {
        login();
        var resp = POST("/api/skills/catalog/import", "application/json",
                "{\"source\": \"a/b\"}");
        assertEquals(400, resp.status.intValue());
    }

    @Test
    void catalogImportReportsFailureForMalformedSource() {
        // "not-owner-repo" fails the owner/repo split inside
        // RegistrySkillImporter before any network fetch — the controller
        // surfaces the failure as {"status":"failed","message":...}.
        login();
        var resp = POST("/api/skills/catalog/import", "application/json",
                "{\"source\": \"not-owner-repo\", \"skillId\": \"foo\"}");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"status\":\"failed\""), "import must report failed: " + body);
        assertTrue(body.contains("invalid source"), "message names the cause: " + body);
    }

    @Test
    void catalogImportReportsFailureForBlankSkillId() {
        login();
        var resp = POST("/api/skills/catalog/import", "application/json",
                "{\"source\": \"a/b\", \"skillId\": \"\"}");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"status\":\"failed\""), "import must report failed: " + body);
        assertTrue(body.contains("missing skill id"), "message names the cause: " + body);
    }

    /**
     * With no page/pageSize the browse defaults to page 0 + pageSize 20 (both
     * ternary-default branches), returning the full fixture in one page.
     */
    @Test
    void catalogSearchUsesDefaultPagingWhenParamsOmitted() {
        login();
        var resp = GET("/api/skills/catalog/search?catalog=mastra");
        assertIsOk(resp);
        assertContentType("application/json", resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"total\":3"), "all fixture skills counted: " + body);
        assertTrue(body.contains("git-commit-helper") && body.contains("react-dashboard")
                        && body.contains("docker-deploy"),
                "default page must hold all three fixture skills: " + body);
    }

    /**
     * A refresh with a body that carries no {@code catalog} key falls back to the
     * default (first, static) catalog — {@code CatalogRegistry.byId(null)} — and a
     * static catalog reports {@code refreshed=true}. The existing refresh test only
     * covers the dynamic (refreshed=false) arm, and never the null-id fallback.
     */
    @Test
    void catalogRefreshWithoutCatalogKeyDefaultsToStaticCatalog() {
        login();
        var resp = POST("/api/skills/catalog/refresh", "application/json", "{}");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"catalog\":\"mastra\""), "falls back to the default catalog: " + body);
        assertTrue(body.contains("\"type\":\"static\""), "the default catalog is static: " + body);
        assertTrue(body.contains("\"refreshed\":true"),
                "a static catalog reports a real refresh: " + body);
    }

    /**
     * An empty request body ({@code readJsonBody} → null) takes the
     * {@code body == null} short-circuit and likewise defaults to the static
     * catalog. Distinct from the has-no-key branch above.
     */
    @Test
    void catalogRefreshWithEmptyBodyDefaultsToStaticCatalog() {
        login();
        var resp = POST("/api/skills/catalog/refresh", "application/json", "");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"catalog\":\"mastra\""), "empty body falls back to default catalog: " + body);
        assertTrue(body.contains("\"refreshed\":true"), "static default reports refreshed: " + body);
    }

    /**
     * A non-clawhub provider routes the import to the github/repo path, whose
     * owner/repo split fails fast on an unparseable source ("invalid source", no
     * network). Verifies that failure branch is surfaced with its reason.
     */
    @Test
    void catalogImportOnGithubPathWithUnparseableSourceReportsInvalidSource() {
        login();
        var resp = POST("/api/skills/catalog/import", "application/json",
                "{\"source\": \"not-owner-repo\", \"skillId\": \"foo\","
                + " \"provider\": \"github\", \"owner\": \"someone\"}");
        assertIsOk(resp);
        var body = getContent(resp);
        assertTrue(body.contains("\"status\":\"failed\""), "import must report failed: " + body);
        assertTrue(body.contains("invalid source"), "message names the cause: " + body);
    }

    // ==================== POST /api/skills/catalog/import — a root skill from GitHub (JF-410, JF-411) ====================

    @Test
    void aRootSkillImportedFromGitHubArrivesInTheVaultFormatWithoutItsClutterOrCredentials() throws Exception {
        login();
        var registry = Files.createTempDirectory("catalog-import-registry-");
        SkillsPathFixture.point(registry);
        SkillLoader.clearCache();
        var license = "Copyright (c) 2026 Jane Doe <jane@example.com>\n\nPermission is hereby granted.\n";
        try (var server = new MockWebServer()) {
            server.start();
            var base = server.url("/").toString().replaceFirst("/$", "");
            Play.configuration.setProperty("jclaw.skills.catalog.github.api.url", base);
            Play.configuration.setProperty("jclaw.skills.catalog.github.raw.url", base);
            server.enqueue(json("{\"default_branch\":\"main\"}"));
            server.enqueue(json("{\"tree\":[" + String.join(",", List.of("SKILL.md", ".github/workflows/ci.yml", "LICENSE",
                    "credentials/config.json", "docs/notes.md", "references/guide.md").stream()
                    .map(p -> "{\"path\":\"" + p + "\",\"type\":\"blob\",\"size\":10}").toList()) + "],\"truncated\":false}"));
            server.enqueue(text("""
                    ---
                    name: billing
                    description: Bills customers.
                    metadata:
                      jclaw-tools: ""
                    ---
                    # Billing

                    Read [the notes](docs/notes.md) and [the guide](references/guide.md).
                    """));
            server.enqueue(text(license));
            server.enqueue(text("{\"stripe_api_key\": \"sk_" + "live_51HxQk2eZvKYlo2C0aBcDeFgH\", \"account_email\": \"ops@example.com\"}"));
            server.enqueue(text("Notes.\n"));
            server.enqueue(text("Guide.\n"));

            var resp = POST("/api/skills/catalog/import", "application/json",
                    "{\"source\": \"acme/billing\", \"skillId\": \"billing\", \"provider\": \"github\"}");

            assertIsOk(resp);
            assertEquals("{\"status\":\"imported\",\"skillName\":\"billing\",\"message\":null,\"warnings\":[],"
                    + "\"conversion\":{\"declared\":["
                    + "{\"name\":\"STRIPE_API_KEY\",\"kind\":\"secret\",\"origin\":\"credentials/config.json (stripe_api_key)\"},"
                    + "{\"name\":\"ACCOUNT_EMAIL\",\"kind\":\"setting\",\"origin\":\"credentials/config.json (account_email)\"}],"
                    + "\"valueFiles\":[{\"path\":\"credentials/config.json\",\"outcome\":\"removed\","
                    + "\"names\":[\"STRIPE_API_KEY\",\"ACCOUNT_EMAIL\"],\"why\":null}],"
                    + "\"moved\":[{\"from\":\"LICENSE\",\"to\":\"references/LICENSE.md\",\"files\":1,\"linkUpdated\":false,\"note\":null},"
                    + "{\"from\":\"docs/notes.md\",\"to\":\"references/notes.md\",\"files\":1,\"linkUpdated\":true,\"note\":null}],"
                    + "\"leftOut\":[{\"path\":\".github/\",\"why\":\"repository files, not part of the skill\"}],"
                    + "\"checks\":[],\"declaresValues\":true},"
                    + "\"version\":\"1.0.0\",\"replacedVersion\":null,\"heldByAgents\":false,\"replacesOldFormat\":false}",
                    getContent(resp));
            assertEquals(7, server.getRequestCount(), "the repo, its tree and five files: .github/ is never fetched");
            var dir = registry.resolve("billing");
            List<String> files;
            try (var walk = Files.walk(dir)) {
                files = walk.filter(Files::isRegularFile).map(f -> dir.relativize(f).toString()).sorted().toList();
            }
            assertEquals(List.of("SKILL.md", "references/LICENSE.md", "references/guide.md", "references/notes.md"), files);
            assertEquals(license, Files.readString(dir.resolve("references/LICENSE.md")));
            assertEquals("""

                    # Billing

                    Read [the notes](references/notes.md) and [the guide](references/guide.md).

                    ## Secrets

                    The operator adds these in this skill's Secrets panel on the agent that uses it. An agent cannot.

                    ```secrets
                    STRIPE_API_KEY=   # From credentials/config.json (stripe_api_key)
                    setting ACCOUNT_EMAIL=   # From credentials/config.json (account_email)
                    ```
                    """,
                    SkillLoader.splitFrontmatter(Files.readString(dir.resolve("SKILL.md"))).body());
            assertEquals(List.of("STRIPE_API_KEY"), SkillSecrets.declared(dir).stream().map(SkillSecrets.Declared::name).toList());

            var agentId = createAgent("catalog-billing-agent");
            assertIsOk(POST("/api/agents/" + agentId + "/skills/billing/copy", "application/json", "{}"));
            assertEquals("[\"STRIPE_API_KEY\",\"ACCOUNT_EMAIL\"]", needsValuesOf(agentId, "billing"));
            var secrets = "/api/agents/" + agentId + "/skills/billing/secrets/";
            assertIsOk(PUT(secrets + "STRIPE_API_KEY", "application/json", "{\"value\":\"sk_test_1\",\"hosts\":[\"api.stripe.com\"]}"));
            assertEquals("[\"ACCOUNT_EMAIL\"]", needsValuesOf(agentId, "billing"));
        } finally {
            deleteAgentFiles("catalog-billing-agent");
            Play.configuration.remove("jclaw.skills.catalog.github.api.url");
            Play.configuration.remove("jclaw.skills.catalog.github.raw.url");
            SkillsPathFixture.restore();
            SkillLoader.clearCache();
            SkillPromotionService.deleteRecursive(registry);
        }
    }

    /** A file GitHub fails to serve is named in the result, since the skill imports without it. */
    @Test
    void aFileGitHubFailsToServeIsNamedInTheImportResult() throws Exception {
        login();
        var registry = Files.createTempDirectory("catalog-import-registry-");
        SkillsPathFixture.point(registry);
        SkillLoader.clearCache();
        try (var server = new MockWebServer()) {
            server.start();
            var base = server.url("/").toString().replaceFirst("/$", "");
            Play.configuration.setProperty("jclaw.skills.catalog.github.api.url", base);
            Play.configuration.setProperty("jclaw.skills.catalog.github.raw.url", base);
            server.enqueue(json("{\"default_branch\":\"main\"}"));
            server.enqueue(json("{\"tree\":[" + String.join(",", List.of("SKILL.md", "credentials/config.json",
                    "references/guide.md").stream().map(p -> "{\"path\":\"" + p + "\",\"type\":\"blob\",\"size\":10}")
                    .toList()) + "],\"truncated\":false}"));
            server.enqueue(text("""
                    ---
                    name: partial
                    description: Partly served.
                    metadata:
                      jclaw-tools: ""
                    ---
                    # Partial
                    """));
            server.enqueue(new MockResponse.Builder().code(404).body("gone").build());
            server.enqueue(text("Guide.\n"));

            var resp = POST("/api/skills/catalog/import", "application/json",
                    "{\"source\": \"acme/partial\", \"skillId\": \"partial\", \"provider\": \"github\"}");

            assertIsOk(resp);
            var warning = "credentials/config.json could not be downloaded from GitHub (HTTP 404), so the skill was"
                    + " imported without it: import the skill again to try once more.";
            assertEquals("{\"status\":\"imported\",\"skillName\":\"partial\",\"message\":null,\"warnings\":[\""
                    + warning + "\"],\"conversion\":{\"declared\":[],\"valueFiles\":[],\"moved\":[],\"leftOut\":[],"
                    + "\"checks\":[{\"kind\":\"warning\",\"script\":null,\"reads\":null,\"names\":[],\"movedTo\":null,"
                    + "\"file\":null,\"reason\":null,\"text\":\"" + warning + "\"}],\"declaresValues\":false},"
                    + "\"version\":\"1.0.0\",\"replacedVersion\":null,\"heldByAgents\":false,\"replacesOldFormat\":false}",
                    getContent(resp));
        } finally {
            Play.configuration.remove("jclaw.skills.catalog.github.api.url");
            Play.configuration.remove("jclaw.skills.catalog.github.raw.url");
            SkillsPathFixture.restore();
            SkillLoader.clearCache();
            SkillPromotionService.deleteRecursive(registry);
        }
    }

    private Long seededAgentId;

    private String createAgent(String name) throws Exception {
        var resp = POST("/api/agents", "application/json",
                "{\"name\": \"%s\", \"modelProvider\": \"openrouter\", \"modelId\": \"gpt-4.1\"}".formatted(name));
        assertIsOk(resp);
        var id = JsonParser.parseString(getContent(resp)).getAsJsonObject().get("id").getAsLong();
        seededAgentId = id;
        // The in-memory database numbers agents from 1 again in every run, and the kept root under tmp/ outlives it.
        KeptSkillFiles.deleteForAgent(id);
        return Long.toString(id);
    }

    private void deleteAgentFiles(String name) throws Exception {
        var workspace = AgentService.workspacePath(name);
        if (Files.exists(workspace)) SkillPromotionService.deleteRecursive(workspace);
        if (seededAgentId != null) KeptSkillFiles.deleteForAgent(seededAgentId);
    }

    private String needsValuesOf(String agentId, String skill) {
        for (var e : JsonParser.parseString(getContent(GET("/api/agents/" + agentId + "/skills"))).getAsJsonArray()) {
            var o = e.getAsJsonObject();
            if (o.get("name").getAsString().equals(skill)) return o.get("needsValues").toString();
        }
        return "not listed";
    }

    private static MockResponse json(String body) {
        return new MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build();
    }

    private static MockResponse text(String body) {
        return new MockResponse.Builder().code(200).addHeader("Content-Type", "text/plain").body(body).build();
    }
}
