import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import controllers.RequestPrincipal;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.mvc.Http;
import play.test.FunctionalTest;
import services.AgentService;
import services.AttachmentService;
import services.ChatImageSizes;
import services.Tx;

import javax.imageio.ImageIO;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** The chat's page of messages gives the size of each image a reply shows, so the page holds its place as it loads. */
class ApiConversationImageSizesTest extends FunctionalTest {

    private long agentId;
    private long conversationId;
    private Path workspace;

    @BeforeEach
    void seedChat() throws IOException {
        AuthFixture.seedAdminPassword("changeme");
        clearCookies();
        var name = "image-sizes-" + UUID.randomUUID().toString().substring(0, 8);
        Tx.run(() -> {
            var agent = new Agent();
            agent.name = name;
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();
            var conversation = new Conversation();
            conversation.agent = agent;
            conversation.channelType = "web";
            conversation.peerId = "image-sizes";
            conversation.save();
            agentId = agent.id;
            conversationId = conversation.id;
        });
        workspace = AgentService.workspacePath(name);
        Files.createDirectories(workspace.resolve("tool-images"));
    }

    @AfterEach
    void removeWorkspace() throws IOException {
        clearCookies();
        try (var files = Files.walk(workspace)) {
            files.sorted(Comparator.reverseOrder()).forEach(file -> {
                try {
                    Files.delete(file);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
    }

    @Test
    void eachImageAReplyEmbedsComesWithItsSizeUnderTheAddressTheChatDrawsItFrom() throws IOException {
        write("tool-images/shot.png", png(1512, 827));
        write("two words.png", png(40, 30));
        write("charts/bare.png", png(300, 200));
        write("inline.png", png(7, 9));
        say(MessageRole.ASSISTANT, """
                ![Screenshot](%1$stool-images/shot.png)

                ![Spaced](%1$stwo%%20words.png) and ![Named](charts/bare.png)

                <img src="%1$sinline.png">

                ![Screenshot](%1$stool-images/shot.png)""".formatted(files()));

        assertEquals(json("""
                {"%1$stool-images/shot.png": {"width": 1512, "height": 827},
                 "%1$stwo words.png": {"width": 40, "height": 30},
                 "%1$scharts/bare.png": {"width": 300, "height": 200},
                 "%1$sinline.png": {"width": 7, "height": 9}}""".formatted(files())), onlyRow().get("imageSizes"));
    }

    @Test
    void anImageAToolSavedComesWithItsSizeOnTheToolsRow() throws IOException {
        write("tool-images/shots-snap-1-1.png", png(640, 480));
        say(MessageRole.TOOL, """
                Here it is
                [Tool image saved in your workspace: tool-images/shots-snap-1-1.png]
                quoted [Tool image saved in your workspace: tool-images/quoted.png]""");

        assertEquals(json("""
                {"%stool-images/shots-snap-1-1.png": {"width": 640, "height": 480}}""".formatted(files())),
                onlyRow().get("imageSizes"));
    }

    @Test
    void aGeneratedImageComesWithItsSizeUnderItsAttachmentsAddress() throws IOException {
        var image = png(1024, 768);
        var uuids = Tx.run(() -> {
            var message = message(MessageRole.ASSISTANT, "Two bicycles.");
            Agent agent = Agent.findById(agentId);
            var kept = AttachmentService.persistGeneratedImage(agent, message, image, "image/png", "{}");
            var deleted = AttachmentService.persistGeneratedImage(agent, message, image, "image/png", "{}");
            deleted.deleted = true;
            deleted.save();
            return List.of(kept.uuid, deleted.uuid);
        });

        assertEquals(json("""
                {"/api/attachments/%s": {"width": 1024, "height": 768}}""".formatted(uuids.getFirst())),
                onlyRow().get("imageSizes"));
    }

    @Test
    void anImageWithNoSizeToGiveLeavesTheReplyWholeAndTheOthersSized() throws IOException {
        write("good.png", png(20, 10));
        write("damaged.png", new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0, 0});
        write("notes.png", "not an image".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(workspace.resolve("folder.png"));
        var outside = Files.createTempFile(workspace.getParent(), "outside", ".png");
        try {
            Files.write(outside, png(5, 5));
            Files.createSymbolicLink(workspace.resolve("link.png"), outside);
            var content = """
                    ![a](missing.png) ![b](damaged.png) ![c](notes.png) ![d](folder.png) ![e](link.png)
                    ![f](../%s) ![g](nul%%00.png) ![h](bad%%zz.png) ![i](https://example.com/x.png)
                    ![j](/api/agents/%d/files/good.png) ![k](data:image/png;base64,AAAA) ![l](/good.png) ![m](good.png)"""
                    .formatted(outside.getFileName(), agentId + 1_000_000);
            say(MessageRole.ASSISTANT, content);

            var row = onlyRow();

            assertEquals(content, row.get("content").getAsString());
            assertEquals(json("""
                    {"%sgood.png": {"width": 20, "height": 10}}""".formatted(files())), row.get("imageSizes"));
        } finally {
            Files.delete(outside);
        }
    }

    @Test
    void aReplyWithNoImageAndAUsersOwnMessageCarryNoSizes() throws IOException {
        write("good.png", png(20, 10));
        say(MessageRole.USER, "What does ![this](good.png) show?");
        assertFalse(onlyRow().has("imageSizes"));

        Tx.run(() -> Message.delete("conversation.id = ?1", conversationId));
        say(MessageRole.ASSISTANT, "No picture here.");
        assertFalse(onlyRow().has("imageSizes"));
    }

    @Test
    void anAgentsPageOfTheSameReplyCarriesNoSizes() throws IOException {
        write("good.png", png(20, 10));
        say(MessageRole.ASSISTANT, "![chart](good.png)");

        var request = newRequest();
        request.headers.put("authorization", new Http.Header("authorization", "Bearer " + AuthFixture.seedBearerToken()));
        request.headers.put(RequestPrincipal.AGENT_ID_HEADER,
                new Http.Header(RequestPrincipal.AGENT_ID_HEADER, String.valueOf(agentId)));

        assertFalse(onlyRowOf(GET(request, "/api/conversations/" + conversationId + "/messages")).has("imageSizes"));
    }

    @Test
    void aPageStopsOpeningFilesAtItsLimit() throws IOException {
        var image = png(3, 2);
        for (int i = 1; i <= ChatImageSizes.MAX_FILES + 1; i++) write("image-" + i + ".png", image);
        say(MessageRole.ASSISTANT, embeds(1, ChatImageSizes.MAX_FILES));
        say(MessageRole.ASSISTANT, embeds(ChatImageSizes.MAX_FILES + 1, ChatImageSizes.MAX_FILES + 1));

        var rows = JsonParser.parseString(getContent(page())).getAsJsonArray();

        assertEquals(ChatImageSizes.MAX_FILES, rows.get(0).getAsJsonObject().getAsJsonObject("imageSizes").size());
        assertFalse(rows.get(1).getAsJsonObject().has("imageSizes"));
    }

    @Test
    void onlyTheStartOfAFileIsReadForItsSize() throws IOException {
        write("near.jpg", jpegWithSizeAfter(ChatImageSizes.HEADER_BYTES / 2));
        write("far.jpg", jpegWithSizeAfter(ChatImageSizes.HEADER_BYTES));
        say(MessageRole.ASSISTANT, "![near](near.jpg) ![far](far.jpg)");

        assertEquals(json("""
                {"%snear.jpg": {"width": 60, "height": 40}}""".formatted(files())), onlyRow().get("imageSizes"));
    }

    private static String embeds(int from, int to) {
        return IntStream.rangeClosed(from, to).mapToObj("![n](image-%d.png)"::formatted).collect(Collectors.joining("\n"));
    }

    private String files() {
        return "/api/agents/" + agentId + "/files/";
    }

    private void write(String file, byte[] bytes) throws IOException {
        var path = workspace.resolve(file);
        Files.createDirectories(path.getParent());
        Files.write(path, bytes);
    }

    private void say(MessageRole role, String content) {
        Tx.run(() -> {
            message(role, content);
        });
    }

    private Message message(MessageRole role, String content) {
        var message = new Message();
        message.conversation = Conversation.findById(conversationId);
        message.role = role.value;
        message.content = content;
        return message.save();
    }

    private Http.Response page() {
        assertIsOk(POST("/api/auth/login", "application/json", "{\"username\":\"admin\",\"password\":\"changeme\"}"));
        return GET("/api/conversations/" + conversationId + "/messages");
    }

    private JsonObject onlyRow() {
        return onlyRowOf(page());
    }

    private static JsonObject onlyRowOf(Http.Response response) {
        assertIsOk(response);
        var rows = JsonParser.parseString(getContent(response)).getAsJsonArray();
        assertEquals(1, rows.size(), rows.toString());
        return rows.get(0).getAsJsonObject();
    }

    private static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }

    private static byte[] png(int width, int height) throws IOException {
        return image(width, height, "png");
    }

    /** A JPEG of 60x40 pixels with at least {@code bytes} of comments ahead of the part that gives its size. */
    private static byte[] jpegWithSizeAfter(int bytes) throws IOException {
        var jpeg = image(60, 40, "jpeg");
        var comment = new byte[2 + 0xFFFF];
        comment[0] = (byte) 0xFF;
        comment[1] = (byte) 0xFE;
        comment[2] = (byte) 0xFF;
        comment[3] = (byte) 0xFF;
        var out = new ByteArrayOutputStream();
        out.write(jpeg, 0, 2);
        while (out.size() < 2 + bytes) out.write(comment);
        out.write(jpeg, 2, jpeg.length - 2);
        return out.toByteArray();
    }

    private static byte[] image(int width, int height, String format) throws IOException {
        var out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), format, out));
        return out.toByteArray();
    }
}
