import agents.ToolImages;
import agents.ToolRegistry;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import models.Agent;
import okio.Buffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import play.test.UnitTest;
import services.AgentService;
import services.AtomicDirSwap;
import services.ConfigService;
import tools.GenerateImageTool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * JF-1001: {@code generate_image} hands the model the picture it hands the chat, saved and named as every tool's image
 * is, whichever backend made it. {@code ToolImageTurnTest} drives what a turn then sends the model.
 */
class GeneratedImageForModelTest extends UnitTest {

    private static final String SHOWN = "Image generated and displayed to the user inline. It is already shown — do not "
            + "re-embed or link it in your reply (no markdown image syntax, no HTML <img> tag); refer to it in words.";
    private static final Pattern SAVED =
            Pattern.compile("\\[Tool image saved in your workspace: (tool-images/generate_image-\\d{13}-\\d+\\.png)]");

    private final Map<String, @Nullable String> priorConfig = new HashMap<>();
    private MockWebServer backend;
    private Agent agent;
    private Path workspace;
    /** What the backend draws. */
    private volatile byte[] picture;

    @BeforeEach
    void setUp() throws IOException {
        agent = new Agent();
        agent.name = "jf1001-" + UUID.randomUUID().toString().substring(0, 8);
        workspace = AgentService.workspacePath(agent.name);
        picture = ToolImagesTest.png(40, 30);
        backend = new MockWebServer();
        backend.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                return answer(request.getUrl().encodedPath());
            }
        });
        backend.start();
        config("provider.bfl.baseUrl", backend.url("/v1").toString());
        config("provider.bfl.apiKey", "test-key");
        config("provider.replicate.baseUrl", backend.url("/v1").toString());
        config("provider.replicate.apiKey", "test-key");
        config("imagegen.local.port", String.valueOf(backend.getPort()));
        config("imagegen.provider", "bfl");
    }

    @AfterEach
    void tearDown() throws IOException {
        priorConfig.forEach((key, prior) -> {
            if (prior == null) ConfigService.delete(key);
            else ConfigService.set(key, prior);
        });
        backend.close();
        AtomicDirSwap.deleteRecursive(workspace);
    }

    @ParameterizedTest
    @CsvSource({"bfl,", "bfl,art/bicycle.png", "replicate,", "replicate,art/bicycle.png", "flux-local,",
            "flux-local,art/bicycle.png"})
    void aPictureFromEveryBackendReachesTheModelAndTheChat(String provider, @Nullable String saveTo) throws IOException {
        config("imagegen.provider", provider);

        var result = generate(saveTo);

        var file = savedFile(result);
        assertEquals(SHOWN + (saveTo == null ? "" : " Also saved to " + workspace.toRealPath().resolve(saveTo)
                + " — use exactly that path when you need the file.") + "\n" + ToolImages.fileLine(file), result.text());
        assertEquals(List.of(ToolImages.encode(picture, file)), result.modelImages());
        assertArrayEquals(picture, Files.readAllBytes(workspace.resolve(file)));
        assertEquals(1, result.attachments().size());
        assertArrayEquals(picture, result.attachments().getFirst().bytes());
        if (saveTo != null) assertArrayEquals(picture, Files.readAllBytes(workspace.resolve(saveTo)));
    }

    @Test
    void withNoBackendChosenThereIsNoPictureForTheModelOrTheChat() {
        config("imagegen.provider", "");

        var result = generate(null);

        assertEquals("Image generation is not configured. Ask the operator to enable a provider in Settings → Image "
                + "Generation.", result.text());
        assertEquals(List.of(), result.modelImages());
        assertEquals(List.of(), result.attachments());
        assertFalse(Files.exists(workspace.resolve(ToolImages.FOLDER)));
    }

    @Test
    void aPictureJClawCannotReadIsStillShownInTheChatAndItsFileNamed() throws IOException {
        picture = new byte[] {(byte) 0x89, 'P', 'N', 'G'};

        var result = generate(null);

        var file = ToolImages.FOLDER + "/" + onlyName(workspace.resolve(ToolImages.FOLDER));
        assertEquals(SHOWN + "\n[Tool image could not be read: it is not in a format JClaw reads (JPEG, PNG, GIF, BMP, "
                + "TIFF or WebP); the file is in your workspace at \"" + file + "\"]", result.text());
        assertEquals(List.of(), result.modelImages());
        assertArrayEquals(picture, result.attachments().getFirst().bytes());
        assertArrayEquals(picture, Files.readAllBytes(workspace.resolve(file)));
    }

    @Test
    void aPictureThatCannotBeSavedForTheModelIsStillShownInTheChat() throws IOException {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve(ToolImages.FOLDER), "a file where the folder goes");

        var result = generate(null);

        assertEquals(SHOWN + "\n[Tool image could not be read: it could not be saved in your workspace]", result.text());
        assertEquals(List.of(), result.modelImages());
        assertArrayEquals(picture, result.attachments().getFirst().bytes());
    }

    @Test
    void aSaveToOutsideTheWorkspaceIsRefusedBeforeAnythingIsSavedForTheModel() {
        var result = generate("../bicycle.png");

        assertEquals("Image generated, but saving it failed: '../bicycle.png' resolves outside the agent workspace.",
                result.text());
        assertEquals(List.of(), result.modelImages());
        assertEquals(List.of(), result.attachments());
        assertFalse(Files.exists(workspace.resolve(ToolImages.FOLDER)));
        assertFalse(Files.exists(workspace.resolveSibling("bicycle.png")));
    }

    private ToolRegistry.ToolResult generate(@Nullable String saveTo) {
        return new GenerateImageTool().executeRich(saveTo == null ? "{\"prompt\":\"a red bicycle\"}"
                : "{\"prompt\":\"a red bicycle\",\"save_to\":\"" + saveTo + "\"}", agent);
    }

    /** What the three backends answer on their own paths: BFL's submit and poll, Replicate's prediction, the sidecar. */
    private MockResponse answer(String path) {
        if (path.equals("/health")) return json("{}");
        if (path.equals("/drawn") || path.equals("/generate")) {
            return new MockResponse.Builder().code(200).addHeader("Content-Type", "image/png")
                    .body(new Buffer().write(picture)).build();
        }
        if (path.equals("/poll")) {
            return json("{\"status\":\"Ready\",\"result\":{\"sample\":\"" + backend.url("/drawn") + "\"}}");
        }
        if (path.endsWith("/predictions")) {
            return json("{\"status\":\"succeeded\",\"output\":[\"" + backend.url("/drawn") + "\"]}");
        }
        if (path.startsWith("/v1/flux-")) return json("{\"polling_url\":\"" + backend.url("/poll") + "\"}");
        return new MockResponse.Builder().code(404).build();
    }

    private static MockResponse json(String body) {
        return new MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build();
    }

    private void config(String key, String value) {
        if (!priorConfig.containsKey(key)) priorConfig.put(key, ConfigService.get(key));
        ConfigService.set(key, value);
    }

    private static String savedFile(ToolRegistry.ToolResult result) {
        var line = SAVED.matcher(result.text());
        assertTrue(line.find(), result.text());
        return line.group(1);
    }

    private static String onlyName(Path folder) throws IOException {
        try (var files = Files.list(folder)) {
            var all = files.toList();
            assertEquals(1, all.size(), all.toString());
            return all.getFirst().getFileName().toString();
        }
    }
}
