import agents.SkillLoader;
import controllers.ApiSkillsController;
import llm.ProviderRegistry;
import models.SkillRegistryTool;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.db.jpa.JPA;
import play.db.jpa.NoTransaction;
import play.mvc.Http;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.RegistrySkillImporter;
import services.SkillPromotionService;
import services.Tx;
import utils.HttpFactories;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** An import and a promotion ask a model for minutes, so neither may hold a database connection meanwhile. */
class SkillImportTransactionTest extends UnitTest {

    private static final String PROVIDER = "skill-tx-mock";
    private static final List<String> KEYS = List.of("provider." + PROVIDER + ".baseUrl",
            "provider." + PROVIDER + ".apiKey", "skillsPromotion.provider", "skillsPromotion.model");
    private static final String SKILL_MD = """
            ---
            name: tx-probe
            description: Probes
            tools: [exec]
            commands: [probe-cmd]
            ---
            # Probe
            """;

    @TempDir
    Path dir;
    private final List<Boolean> insideTransaction = new ArrayList<>();

    @BeforeEach
    void setup() throws Exception {
        ConfigService.set(KEYS.getFirst(), "https://llm.example.com/v1");
        ConfigService.set(KEYS.get(1), "test-key");
        ConfigService.set(KEYS.get(2), PROVIDER);
        ConfigService.set(KEYS.get(3), "mock-model");
        AwaitFixture.await().untilAsserted(() -> {
            ProviderRegistry.refresh();
            assertNotNull(ProviderRegistry.get(PROVIDER));
        });
        SkillsPathFixture.point(Files.createDirectories(dir.resolve("library")));
        SkillLoader.clearCache();
    }

    @AfterEach
    void teardown() {
        SkillsPathFixture.restore();
        SkillLoader.clearCache();
        KEYS.forEach(ConfigService::delete);
        ProviderRegistry.refresh();
        Tx.run(() -> SkillRegistryTool.deleteBySkill("tx-probe"));
    }

    @Test
    void anUploadedSkillIsImportedWithNoTransactionOpenWhileTheModelIsAsked() throws Exception {
        var zip = dir.resolve("tx-probe.zip");
        try (var out = new ZipOutputStream(Files.newOutputStream(zip))) {
            out.putNextEntry(new ZipEntry("tx-probe/SKILL.md"));
            // Foreign frontmatter, so conformance asks the model too.
            out.write("---\nname: tx-probe\ntools: Bash\n---\n# Probe\n".getBytes());
            out.putNextEntry(new ZipEntry("tx-probe/probe.bin"));
            out.write(new byte[] {0x7F, 'E', 'L', 'F', 2});
        }

        var imported = new AtomicReference<RegistrySkillImporter.ImportResult>();
        HttpFactories.runWith(model(), () -> imported.set(RegistrySkillImporter.importZip(zip, "tx-probe.zip", false)));

        assertTrue(imported.get().ok(), imported.get().message());
        assertEquals(List.of(false, false), insideTransaction, "one flag for each question: conform, then sanitize");
        assertEquals(List.of("probe.bin"), commandsOf("tx-probe"));
    }

    @Test
    void aSkillIsPromotedWithNoTransactionOpenWhileTheModelIsAsked() throws Exception {
        var agent = Tx.run(() -> AgentService.create("skill-tx-agent", PROVIDER, "mock-model"));
        try {
            var skills = AgentService.workspacePath(agent.name).resolve("skills");
            for (var name : List.of(SkillPromotionService.SKILL_CREATOR_NAME, "tx-probe")) {
                Files.createDirectories(skills.resolve(name));
                Files.writeString(skills.resolve(name).resolve("SKILL.md"), SKILL_MD);
            }

            HttpFactories.runWith(model(),
                    () -> SkillPromotionService.promoteInBackground(skills.resolve("tx-probe"), "tx-probe", agent.id));

            assertEquals(List.of(false), insideTransaction);
            assertEquals(List.of("probe-cmd"), commandsOf("tx-probe"));
        } finally {
            Tx.run(() -> AgentService.delete(AgentService.findById(agent.id)));
        }
    }

    @Test
    void theImportRoutesOpenNoTransactionOfTheirOwn() {
        assertEquals(List.of("catalogImport", "importZip"), Stream.of(ApiSkillsController.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(NoTransaction.class)).map(Method::getName).sorted().toList());
    }

    private static List<String> commandsOf(String skill) {
        return Tx.run(() -> SkillRegistryTool.find("skillName", skill).<SkillRegistryTool>fetch()
                .stream().map(row -> row.toolName).toList());
    }

    private OkHttpClient model() {
        return new OkHttpClient.Builder().addInterceptor(chain -> {
            insideTransaction.add(JPA.isInsideTransaction());
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(Http.StatusCode.OK)
                    .message("OK").body(ResponseBody.create("""
                            {"id": "m", "model": "mock-model", "choices": [{"index": 0, "finish_reason": "stop",
                             "message": {"role": "assistant", "content":
                              "{\\"name\\": \\"tx-probe\\", \\"description\\": \\"Probes\\", \\"tools\\": [\\"exec\\"]}"}}]}
                            """, MediaType.get("application/json"))).build();
        }).build();
    }
}
