import agents.ToolContext;
import agents.ToolImages;
import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.Fixtures;
import play.test.FunctionalTest;
import services.AgentService;
import services.AtomicDirSwap;
import services.AttachmentService;
import services.ConversationService;
import services.EventLogger;
import services.NotificationBus;
import services.Tx;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

/**
 * Functional HTTP tests for {@code ApiAttachmentsController.download}
 * (JCLAW-313). The controller resolves a workspace-relative storage path
 * via {@link AgentService#acquireWorkspacePath}, sets RFC 6266 content-
 * disposition headers (inline for image/audio, attachment otherwise),
 * and streams the file.
 *
 * <p>Each test plants a real on-disk file inside {@code workspace-test/}
 * so the {@code renderBinary} path has bytes to serve.
 */
class ApiAttachmentsControllerTest extends FunctionalTest {

    private final List<String> planted = new ArrayList<>();

    @BeforeEach
    void setup() {
        Fixtures.deleteDatabase();
        AuthFixture.seedAdminPassword("changeme");
    }

    @AfterEach
    void teardown() throws IOException {
        // Never the whole root: main's workspace, which boot writes, serves the JVM's later classes (JF-918).
        for (var name : planted) AtomicDirSwap.deleteRecursive(AgentService.workspacePath(name));
    }

    private void login() {
        var body = """
                {"username": "admin", "password": "changeme"}
                """;
        var response = POST("/api/auth/login", "application/json", body);
        assertIsOk(response);
    }

    /**
     * Seed an attachment with backing on-disk bytes. Returns the attachment's
     * UUID; the file lives at {@code workspace-test/<jvm>/{agentName}/attachments/{convId}/{uuid}.{ext}}.
     */
    private String seedAttachment(String agentName, String uuid, String originalFilename,
                                   String mimeType, String kind, byte[] bytes,
                                   boolean writeFile) throws Exception {
        planted.add(agentName);
        var convId = Tx.run(() -> {
            var agent = new Agent();
            agent.name = agentName;
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();

            var conv = new Conversation();
            conv.agent = agent;
            conv.channelType = "web";
            conv.peerId = "local";
            conv.save();

            var msg = new Message();
            msg.conversation = conv;
            msg.role = "user";
            msg.content = "attachment carrier";
            msg.createdAt = Instant.now();
            msg.save();

            var ext = mimeType.contains("png") ? "png"
                    : mimeType.contains("mp3") ? "mp3"
                    : mimeType.contains("pdf") ? "pdf" : "bin";
            var storagePath = agentName + "/attachments/" + conv.id + "/" + uuid + "." + ext;

            var att = new MessageAttachment();
            att.message = msg;
            att.uuid = uuid;
            att.originalFilename = originalFilename;
            att.storagePath = storagePath;
            att.mimeType = mimeType;
            att.sizeBytes = bytes.length;
            att.kind = kind;
            att.save();

            return conv.id;
        });

        if (writeFile) {
            var ext = mimeType.contains("png") ? "png"
                    : mimeType.contains("mp3") ? "mp3"
                    : mimeType.contains("pdf") ? "pdf" : "bin";
            var relPath = "attachments/" + convId + "/" + uuid + "." + ext;
            Path dest = AgentService.acquireWorkspacePath(agentName, relPath);
            Files.createDirectories(dest.getParent());
            Files.write(dest, bytes);
        }
        return uuid;
    }

    // ===== Auth =====

    @Test
    void downloadRequiresAuth() {
        var response = GET("/api/attachments/" + java.util.UUID.randomUUID());
        assertEquals(401, response.status.intValue());
    }

    // ===== Lookup =====

    @Test
    void downloadReturns404ForUnknownUuid() {
        login();
        var response = GET("/api/attachments/" + java.util.UUID.randomUUID());
        assertEquals(404, response.status.intValue());
    }

    @Test
    void downloadReturns404WhenFileMissingOnDisk() throws Exception {
        login();
        var uuid = seedAttachment("att-agent-missing", java.util.UUID.randomUUID().toString(),
                "ghost.png", "image/png", MessageAttachment.KIND_IMAGE,
                new byte[]{1, 2, 3}, /* writeFile */ false);
        var response = GET("/api/attachments/" + uuid);
        assertEquals(404, response.status.intValue());
    }

    // ===== Inline vs attachment disposition =====

    @Test
    void downloadReturnsInlineForImage() throws Exception {
        login();
        var uuid = seedAttachment("att-agent-img", java.util.UUID.randomUUID().toString(),
                "photo.png", "image/png", MessageAttachment.KIND_IMAGE,
                new byte[]{(byte) 0x89, 'P', 'N', 'G'}, true);
        var response = GET("/api/attachments/" + uuid);
        assertIsOk(response);
        var disposition = response.headers.get("Content-Disposition");
        assertNotNull(disposition, "Content-Disposition header should be set");
        assertTrue(disposition.value().toLowerCase().startsWith("inline"),
                "image disposition should be inline: " + disposition.value());
    }

    @Test
    void downloadReturnsInlineForAudio() throws Exception {
        login();
        var uuid = seedAttachment("att-agent-audio", java.util.UUID.randomUUID().toString(),
                "voice.mp3", "audio/mp3", MessageAttachment.KIND_AUDIO,
                new byte[]{'I', 'D', '3'}, true);
        var response = GET("/api/attachments/" + uuid);
        assertIsOk(response);
        var disposition = response.headers.get("Content-Disposition");
        assertNotNull(disposition, "Content-Disposition header should be set");
        assertTrue(disposition.value().toLowerCase().startsWith("inline"),
                "audio disposition should be inline: " + disposition.value());
    }

    @Test
    void downloadReturnsAttachmentForFile() throws Exception {
        login();
        var uuid = seedAttachment("att-agent-pdf", java.util.UUID.randomUUID().toString(),
                "doc.pdf", "application/pdf", MessageAttachment.KIND_FILE,
                "%PDF-1.4".getBytes(), true);
        var response = GET("/api/attachments/" + uuid);
        assertIsOk(response);
        var disposition = response.headers.get("Content-Disposition");
        assertNotNull(disposition, "Content-Disposition header should be set");
        assertTrue(disposition.value().toLowerCase().startsWith("attachment"),
                "non-media disposition should be attachment: " + disposition.value());
    }

    // ===== Agent-written bytes never execute on the app's origin (JF-185) =====

    private play.mvc.Http.Response downloadSeeded(String agentName, String filename, String mimeType, String kind,
                                                  String body) throws Exception {
        login();
        var uuid = seedAttachment(agentName, java.util.UUID.randomUUID().toString(), filename, mimeType, kind,
                body.getBytes(), true);
        var response = GET("/api/attachments/" + uuid);
        assertIsOk(response);
        return response;
    }

    @Test
    void anSvgDownloadsRatherThanRendersInline() throws Exception {
        var response = downloadSeeded("att-agent-svg", "drawing.svg", "image/svg+xml", MessageAttachment.KIND_IMAGE,
                "<svg xmlns=\"http://www.w3.org/2000/svg\" onload=\"alert(1)\"/>");
        assertEquals("attachment", dispositionType(response));
        assertEquals("sandbox", response.getHeader("Content-Security-Policy"));
    }

    @Test
    void aCompressedSvgDownloadsRatherThanRendersInline() throws Exception {
        var response = downloadSeeded("att-agent-svgz", "drawing.svgz", "image/svg+xml-compressed",
                MessageAttachment.KIND_IMAGE, "gzipped");
        assertEquals("attachment", dispositionType(response));
        assertEquals("sandbox", response.getHeader("Content-Security-Policy"));
    }

    @Test
    void aRasterImageStaysInlineButSandboxed() throws Exception {
        var response = downloadSeeded("att-agent-raster", "photo.png", "image/png", MessageAttachment.KIND_IMAGE, "png");
        assertEquals("inline", dispositionType(response));
        assertEquals("sandbox", response.getHeader("Content-Security-Policy"));
    }

    @Test
    void audioStaysInlineButSandboxed() throws Exception {
        var response = downloadSeeded("att-agent-sound", "voice.mp3", "audio/mp3", MessageAttachment.KIND_AUDIO, "ID3");
        assertEquals("inline", dispositionType(response));
        assertEquals("sandbox", response.getHeader("Content-Security-Policy"));
    }

    @Test
    void anyOtherFileDownloadsSandboxed() throws Exception {
        var response = downloadSeeded("att-agent-html", "page.html", "text/html", MessageAttachment.KIND_FILE,
                "<script>alert(1)</script>");
        assertEquals("attachment", dispositionType(response));
        assertEquals("sandbox", response.getHeader("Content-Security-Policy"));
    }

    private static String dispositionType(play.mvc.Http.Response response) {
        return response.getHeader("Content-Disposition").split(";")[0];
    }

    // ===== RFC 6266 dual filename directives =====

    @Test
    void downloadEmitsBothAsciiAndUtf8FilenameDirectives() throws Exception {
        login();
        // Non-ASCII original filename so the percent-encoded form differs
        // from the ASCII-safe fallback.
        var uuid = seedAttachment("att-agent-unicode", java.util.UUID.randomUUID().toString(),
                "café résumé.pdf", "application/pdf", MessageAttachment.KIND_FILE,
                new byte[]{1}, true);
        var response = GET("/api/attachments/" + uuid);
        assertIsOk(response);
        var disposition = response.headers.get("Content-Disposition").value();
        // ASCII-safe fallback collapses non-ASCII bytes to '_'.
        assertTrue(disposition.contains("filename=\""),
                "expected RFC 6266 ASCII filename directive: " + disposition);
        // UTF-8 form per RFC 5987.
        assertTrue(disposition.contains("filename*=UTF-8''"),
                "expected RFC 5987 UTF-8 filename* directive: " + disposition);
        // Spaces encode as %20, not '+'.
        assertFalse(disposition.contains("filename*=UTF-8''café+résumé"),
                "UTF-8 directive must not use '+' for spaces: " + disposition);
    }

    @Test
    void downloadEmitsFallbackFilenameWhenOriginalIsAllNonAscii() throws Exception {
        login();
        // Wholly non-ASCII filename — the ASCII fallback collapses to all '_'.
        // The percent-encoded form must still carry the UTF-8 bytes.
        var uuid = seedAttachment("att-agent-nonascii", java.util.UUID.randomUUID().toString(),
                "日本語.pdf", "application/pdf", MessageAttachment.KIND_FILE,
                new byte[]{1}, true);
        var response = GET("/api/attachments/" + uuid);
        assertIsOk(response);
        var disposition = response.headers.get("Content-Disposition").value();
        assertTrue(disposition.contains("filename*=UTF-8''"),
                "UTF-8 form must always be present: " + disposition);
    }

    // ===== Workspace-bounded SSRF guard =====

    @Test
    void downloadReturns404WhenStoragePathHasNoAgentPrefix() {
        login();
        // storagePath that doesn't start with "<agent.name>/" trips the
        // prefix check before the workspace resolver runs.
        var uuid = java.util.UUID.randomUUID().toString();
        Tx.run(() -> {
            var agent = new Agent();
            agent.name = "prefix-agent";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();

            var conv = new Conversation();
            conv.agent = agent;
            conv.channelType = "web";
            conv.peerId = "local";
            conv.save();

            var msg = new Message();
            msg.conversation = conv;
            msg.role = "user";
            msg.content = "x";
            msg.createdAt = Instant.now();
            msg.save();

            var att = new MessageAttachment();
            att.message = msg;
            att.uuid = uuid;
            att.originalFilename = "x.pdf";
            // storagePath claims a different agent's prefix → caught at
            // the startsWith() check.
            att.storagePath = "other-agent/attachments/1/" + uuid + ".pdf";
            att.mimeType = "application/pdf";
            att.sizeBytes = 1;
            att.kind = MessageAttachment.KIND_FILE;
            att.save();
            return att.id;
        });

        var response = GET("/api/attachments/" + uuid);
        assertEquals(404, response.status.intValue());
    }

    @Test
    void downloadReturns403WhenStoragePathTraversesOutsideWorkspace() {
        login();
        // storagePath that starts with the agent prefix but contains ".."
        // segments that escape the workspace. The prefix check passes; the
        // workspace resolver then raises SecurityException → 403.
        var uuid = java.util.UUID.randomUUID().toString();
        Tx.run(() -> {
            var agent = new Agent();
            agent.name = "traversal-agent";
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.enabled = true;
            agent.save();

            var conv = new Conversation();
            conv.agent = agent;
            conv.channelType = "web";
            conv.peerId = "local";
            conv.save();

            var msg = new Message();
            msg.conversation = conv;
            msg.role = "user";
            msg.content = "x";
            msg.createdAt = Instant.now();
            msg.save();

            var att = new MessageAttachment();
            att.message = msg;
            att.uuid = uuid;
            att.originalFilename = "secret.txt";
            // Prefix matches so we get past the agent-name check; the
            // remainder traverses up out of the workspace root.
            att.storagePath = "traversal-agent/../../../../etc/passwd";
            att.mimeType = "text/plain";
            att.sizeBytes = 1;
            att.kind = MessageAttachment.KIND_FILE;
            att.save();
            return att.id;
        });

        var response = GET("/api/attachments/" + uuid);
        assertEquals(403, response.status.intValue());
    }

    // ===== Content-Type passthrough + cache header =====

    @Test
    void downloadSetsContentTypeFromAttachmentRow() throws Exception {
        login();
        var uuid = seedAttachment("att-agent-ct", java.util.UUID.randomUUID().toString(),
                "doc.pdf", "application/pdf", MessageAttachment.KIND_FILE,
                new byte[]{1, 2, 3}, true);
        var response = GET("/api/attachments/" + uuid);
        assertIsOk(response);
        assertContentType("application/pdf", response);
        var cacheControl = response.headers.get("Cache-Control");
        assertNotNull(cacheControl, "Cache-Control header should be set");
        assertEquals("private, max-age=300", cacheControl.value());
    }

    // ===== Delete (JCLAW-209): free workspace bytes, retain the record =====

    @Test
    void deleteRequiresAuth() {
        var response = DELETE("/api/attachments/" + java.util.UUID.randomUUID());
        assertEquals(401, response.status.intValue());
    }

    @Test
    void deleteReturns404ForUnknownUuid() {
        login();
        var response = DELETE("/api/attachments/" + java.util.UUID.randomUUID());
        assertEquals(404, response.status.intValue());
    }

    @Test
    void deleteFlagsRowRetainsItAndBlocksDownload() throws Exception {
        login();
        var uuid = seedAttachment("att-agent-del", java.util.UUID.randomUUID().toString(),
                "gen.png", "image/png", MessageAttachment.KIND_IMAGE,
                new byte[]{(byte) 0x89, 'P', 'N', 'G'}, true);

        // Present and downloadable before the delete.
        assertIsOk(GET("/api/attachments/" + uuid));

        var del = DELETE("/api/attachments/" + uuid);
        assertIsOk(del);

        // The row is retained and flagged deleted.
        var deleted = Tx.run(() -> {
            var att = MessageAttachment.findByUuid(uuid);
            return att != null && att.deleted;
        });
        assertTrue(deleted, "row must be retained and flagged deleted after a delete");

        // Download now 404s — the bytes are gone and the deleted guard fires.
        assertEquals(404, GET("/api/attachments/" + uuid).status.intValue());
    }

    @Test
    void deletingAVideoDeletesItsTranscodeAndSampledFramesWithIt() throws Exception {
        login();
        var uuid = java.util.UUID.randomUUID().toString();
        seedAttachment("att-agent-del-video", uuid, "clip.mp4", "video/mp4", MessageAttachment.KIND_VIDEO,
                new byte[]{0, 0, 0, 24}, true);
        var file = Tx.run(() -> AgentService.workspaceRoot().resolve(MessageAttachment.findByUuid(uuid).storagePath));
        var transcode = file.resolveSibling(file.getFileName() + ".llm.mp3");
        var frames = file.resolveSibling(file.getFileName() + ".frames");
        Files.write(transcode, new byte[]{1});
        Files.createDirectories(frames.resolve("2"));
        Files.writeString(frames.resolve("duration"), "4.0");
        Files.write(frames.resolve("2/0.jpg"), new byte[]{(byte) 0xFF, (byte) 0xD8});

        assertIsOk(DELETE("/api/attachments/" + uuid));

        assertEquals(List.of(false, false, false),
                List.of(Files.exists(file), Files.exists(transcode), Files.exists(frames)));
    }

    @Test
    void deleteIsIdempotent() throws Exception {
        login();
        var uuid = seedAttachment("att-agent-del2", java.util.UUID.randomUUID().toString(),
                "gen.png", "image/png", MessageAttachment.KIND_IMAGE,
                new byte[]{1, 2, 3}, true);
        assertIsOk(DELETE("/api/attachments/" + uuid));
        // A second delete on the already-deleted row is still a no-op success.
        assertIsOk(DELETE("/api/attachments/" + uuid));
    }

    // ===== A generated image's copy for the model goes with it (JF-1001) =====

    /**
     * An image {@code generate_image} drew: its attachment, the ids of its call's row and of the tool's row after it,
     * and the copy that result names for the model.
     */
    record Generated(String uuid, long call, long result, Path copy) {}

    @Test
    void deletingAGeneratedImageDeletesItsOwnCopyForTheModelAndNoOther() throws Exception {
        login();
        var conversation = seedConversation("att-agent-del-copy");
        // One call id throughout: a provider can give each round's first call the same one.
        var before = generatedImage(conversation, conversation);
        var deleted = generatedImage(conversation, conversation);
        var after = generatedImage(conversation, conversation);

        assertIsOk(DELETE("/api/attachments/" + deleted.uuid()));

        assertEquals(List.of(true, false, true),
                List.of(Files.exists(before.copy()), Files.exists(deleted.copy()), Files.exists(after.copy())));
    }

    @Test
    void deletingAGeneratedImageLeavesACopyNamedForAnotherConversation() throws Exception {
        login();
        var conversation = seedConversation("att-agent-del-other");
        var other = Tx.run(() -> {
            Conversation existing = Conversation.findById(conversation);
            return ConversationService.create(existing.agent, "web", "other").id;
        });
        var image = generatedImage(conversation, other);

        assertIsOk(DELETE("/api/attachments/" + image.uuid()));

        assertTrue(Files.exists(image.copy()), "the image of another conversation went with this one's");
    }

    @Test
    void deletingAGeneratedImageJClawCouldNotReadDeletesTheCopyItsResultNamesToo() throws Exception {
        login();
        var conversation = seedConversation("att-agent-del-copy-unread");
        var image = generatedImage(conversation, conversation, new byte[]{(byte) 0x89, 'P', 'N', 'G'});
        assertTrue(Files.exists(image.copy()));

        assertIsOk(DELETE("/api/attachments/" + image.uuid()));

        assertFalse(Files.exists(image.copy()));
    }

    @Test
    void deletingAnImageASubagentGeneratedDeletesItsCopyFromItsRootAgentsWorkspace() throws Exception {
        login();
        var root = seedConversation("att-agent-del-root");
        var conversation = Tx.run(() -> {
            var child = new Agent();
            child.name = "att-agent-del-child";
            child.modelProvider = "openrouter";
            child.modelId = "gpt-4.1";
            child.parentAgent = Conversation.<Conversation>findById(root).agent;
            child.save();
            return ConversationService.create(child, "subagent", null).id;
        });
        var image = generatedImage(conversation, conversation);
        assertEquals(AgentService.workspacePath("att-agent-del-root").resolve(ToolImages.FOLDER),
                image.copy().getParent());
        assertTrue(Files.exists(image.copy()));

        assertIsOk(DELETE("/api/attachments/" + image.uuid()));

        assertFalse(Files.exists(image.copy()));
    }

    @Test
    void anImageOfAnAgentWhoseNameLeavesTheWorkspaceRootIsStillDeletedAndItsCopyIsLogged() {
        var agentName = "../att-agent-del-outside";
        var uuid = Tx.run(() -> {
            var agent = new Agent();
            agent.name = agentName;
            agent.modelProvider = "openrouter";
            agent.modelId = "gpt-4.1";
            agent.save();
            var conversation = ConversationService.create(agent, "web", "local");
            var call = ConversationService.appendAssistantMessage(conversation, null, GENERATE_IMAGE_CALL);
            ConversationService.appendToolResult(conversation, "call_0", ToolImages.fileLine(
                    "tool-images/generate_image-1700000000000-1-c" + conversation.id + ".png"));
            var att = new MessageAttachment();
            att.message = call;
            att.uuid = java.util.UUID.randomUUID().toString();
            att.originalFilename = "image.png";
            att.storagePath = agentName + "/attachments/" + conversation.id + "/" + att.uuid + ".png";
            att.mimeType = "image/png";
            att.sizeBytes = 4;
            att.kind = MessageAttachment.KIND_IMAGE;
            att.save();
            return att.uuid;
        });

        var logged = EventLogger.captureForTest(() -> assertTrue(Tx.run(
                () -> AttachmentService.markDeleted(MessageAttachment.findByUuid(uuid)))));

        assertTrue(Tx.run(() -> MessageAttachment.findByUuid(uuid).deleted));
        assertEquals(List.of("A deleted image's copy for the model was not deleted from " + agentName
                + "/tool-images: Agent name '" + agentName + "' resolves outside the workspace root"),
                logged.stream().filter(e -> "WARN".equals(e.level())).map(EventLogger.Captured::message).toList());
    }

    @Test
    void deletingTheCallRowOfAGeneratedImageDeletesItsOwnCopyForTheModelAndNoOther() throws Exception {
        login();
        var conversation = seedConversation("att-agent-del-call");
        var before = generatedImage(conversation, conversation);
        var deleted = generatedImage(conversation, conversation);
        var after = generatedImage(conversation, conversation);

        assertIsOk(DELETE("/api/conversations/" + conversation + "/messages/" + deleted.call()));

        assertEquals(List.of(true, false, true),
                List.of(Files.exists(before.copy()), Files.exists(deleted.copy()), Files.exists(after.copy())));
    }

    @Test
    void deletingAGeneratedImageWhoseResultRowWentFirstLeavesTheNextImagesCopy() throws Exception {
        login();
        var conversation = seedConversation("att-agent-del-no-result");
        var image = generatedImage(conversation, conversation);
        var next = generatedImage(conversation, conversation);
        assertIsOk(DELETE("/api/conversations/" + conversation + "/messages/" + image.result()));

        assertIsOk(DELETE("/api/attachments/" + image.uuid()));

        assertTrue(Files.exists(next.copy()), "the next image's copy went with this one's");
    }

    @Test
    void deletingAnUploadLeavesTheImageGeneratedAfterIt() throws Exception {
        login();
        var upload = seedAttachment("att-agent-del-upload", java.util.UUID.randomUUID().toString(), "photo.png",
                "image/png", MessageAttachment.KIND_IMAGE, new byte[]{1, 2, 3}, true);
        var image = generatedImage(conversationOf(upload), conversationOf(upload));

        assertIsOk(DELETE("/api/attachments/" + upload));

        assertTrue(Files.exists(image.copy()));
    }

    @Test
    void aGeneratedImagesDeleteThatRollsBackKeepsItsCopyForTheModel() throws Exception {
        var conversation = seedConversation("att-agent-del-copy-back");
        var image = generatedImage(conversation, conversation);

        assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            assertTrue(AttachmentService.markDeleted(MessageAttachment.findByUuid(image.uuid())));
            throw new IllegalStateException("the write after the delete failed");
        }));

        assertTrue(Files.exists(image.copy()));
    }

    @Test
    void aCopyForTheModelThatCannotBeDeletedLeavesTheImageDeletedAndIsLogged() throws Exception {
        var agentName = "att-agent-del-copy-link";
        var conversation = seedConversation(agentName);
        var image = generatedImage(conversation, conversation);
        var folder = image.copy().getParent();
        var moved = folder.resolveSibling("moved");
        Files.move(folder, moved);
        Files.createSymbolicLink(folder, moved);

        var logged = EventLogger.captureForTest(() -> assertTrue(Tx.run(
                () -> AttachmentService.markDeleted(MessageAttachment.findByUuid(image.uuid())))));

        assertTrue(Tx.run(() -> MessageAttachment.findByUuid(image.uuid()).deleted));
        assertTrue(Files.exists(moved.resolve(image.copy().getFileName())), "the delete followed a link");
        assertEquals(List.of("A deleted image's copy for the model was not deleted from " + agentName
                + "/tool-images: tool-images is a link, not a folder"),
                logged.stream().filter(e -> "WARN".equals(e.level())).map(EventLogger.Captured::message).toList());
    }

    private Long seedConversation(String agentName) {
        planted.add(agentName);
        return Tx.run(() -> ConversationService.create(AgentService.create(agentName, "openrouter", "gpt-4.1"), "web",
                "local").id);
    }

    private static final String GENERATE_IMAGE_CALL = """
            {"id":"call_0","type":"function","function":{"name":"generate_image","arguments":"{}"}}""";

    /**
     * A {@code generate_image} call in {@code conversationId} as a turn stores one, its row carrying the image and the
     * tool's row naming the copy, itself named for conversation {@code takenIn}.
     */
    static Generated generatedImage(Long conversationId, Long takenIn) throws IOException {
        return generatedImage(conversationId, takenIn, ToolImagesTest.png(4, 3));
    }

    private static Generated generatedImage(Long conversationId, Long takenIn, byte[] png) {
        var agent = Tx.run(() -> Conversation.<Conversation>findById(conversationId).agent);
        var received = ToolContext.withConversation(takenIn,
                () -> ToolImages.save(agent, "generate_image", png, "image/png"));
        var file = Pattern.compile(ToolImages.FOLDER + "/[\\w.-]+").matcher(received.lines().getFirst());
        assertTrue(file.find(), received.lines().toString());
        var copy = AgentService.workspacePath(agent.name).resolve(file.group());
        return Tx.run(() -> {
            Conversation conversation = Conversation.findById(conversationId);
            var call = ConversationService.appendAssistantMessage(conversation, null, GENERATE_IMAGE_CALL);
            var result = ConversationService.appendToolResult(conversation, "call_0",
                    received.appendTo("Image generated."));
            var image = AttachmentService.persistGeneratedImage(conversation.agent, call, png, "image/png", "{}");
            return new Generated(image.uuid, call.id, result.id, copy);
        });
    }

    // ===== Every view open on the conversation hears of a delete (JF-934) =====

    /** The {@code attachment.deleted} events published while {@code action} runs, each as its payload. */
    private static List<Map<String, Object>> deletedEventsDuring(Runnable action) {
        var heard = new CopyOnWriteArrayList<Map<String, Object>>();
        var unsubscribe = NotificationBus.subscribeEvents((type, data) -> {
            if (NotificationBus.BUS_ATTACHMENT_DELETED.equals(type)) heard.add(data);
        });
        try {
            action.run();
        } finally {
            unsubscribe.run();
        }
        return List.copyOf(heard);
    }

    private static Long conversationOf(String uuid) {
        return Tx.run(() -> MessageAttachment.findByUuid(uuid).message.conversation.id);
    }

    @Test
    void deletingAnAttachmentTellsEveryViewItsConversationAndUuid() throws Exception {
        login();
        var uuid = seedAttachment("att-agent-del-event", java.util.UUID.randomUUID().toString(),
                "gen.png", "image/png", MessageAttachment.KIND_IMAGE, new byte[]{1, 2, 3}, true);

        var heard = deletedEventsDuring(() -> assertIsOk(DELETE("/api/attachments/" + uuid)));

        assertEquals(List.of(Map.of("conversationId", conversationOf(uuid), "uuid", uuid)), heard);
    }

    @Test
    void deletingAnAlreadyDeletedAttachmentTellsNoView() throws Exception {
        login();
        var uuid = seedAttachment("att-agent-del-again", java.util.UUID.randomUUID().toString(),
                "gen.png", "image/png", MessageAttachment.KIND_IMAGE, new byte[]{1, 2, 3}, true);
        assertIsOk(DELETE("/api/attachments/" + uuid));

        var heard = deletedEventsDuring(() -> assertIsOk(DELETE("/api/attachments/" + uuid)));

        assertEquals(List.of(), heard);
    }

    @Test
    void deletingAnUnknownAttachmentTellsNoView() {
        login();

        var heard = deletedEventsDuring(() ->
                assertEquals(404, DELETE("/api/attachments/" + java.util.UUID.randomUUID()).status.intValue()));

        assertEquals(List.of(), heard);
    }

    @Test
    void aDeleteThatRollsBackTellsNoViewAndKeepsTheAttachmentAndItsFile() throws Exception {
        var bytes = new byte[]{1, 2, 3};
        var uuid = seedAttachment("att-agent-del-rollback", java.util.UUID.randomUUID().toString(),
                "gen.png", "image/png", MessageAttachment.KIND_IMAGE, bytes, true);

        var heard = deletedEventsDuring(() -> assertThrows(IllegalStateException.class, () -> Tx.run(() -> {
            assertTrue(AttachmentService.markDeleted(MessageAttachment.findByUuid(uuid)));
            throw new IllegalStateException("the write after the delete failed");
        })));

        assertEquals(List.of(), heard);
        assertFalse(Tx.run(() -> MessageAttachment.findByUuid(uuid).deleted));
        assertArrayEquals(bytes, Tx.run(() -> AttachmentService.readBytes(MessageAttachment.findByUuid(uuid))));
    }

    @Test
    void deletedAttachmentsListsExactlyTheConversationsDeletedOnesInOrder() throws Exception {
        login();
        var first = seedAttachment("att-agent-list", java.util.UUID.randomUUID().toString(),
                "one.png", "image/png", MessageAttachment.KIND_IMAGE, new byte[]{1}, true);
        var conversationId = conversationOf(first);
        var kept = addAttachment(conversationId, "kept.png");
        var second = addAttachment(conversationId, "two.png");
        var elsewhere = seedAttachment("att-agent-list-other", java.util.UUID.randomUUID().toString(),
                "other.png", "image/png", MessageAttachment.KIND_IMAGE, new byte[]{1}, true);
        assertEquals("[]", GET("/api/conversations/" + conversationId + "/deleted-attachments").out.toString());

        for (var uuid : List.of(second, first, elsewhere)) assertIsOk(DELETE("/api/attachments/" + uuid));

        var response = GET("/api/conversations/" + conversationId + "/deleted-attachments");
        assertIsOk(response);
        var expected = new JsonArray();
        expected.add(first);
        expected.add(second);
        assertEquals(expected, JsonParser.parseString(response.out.toString()));
        assertFalse(Tx.run(() -> MessageAttachment.findByUuid(kept).deleted));
    }

    @Test
    void deletedAttachmentsOfAnUnknownConversationIs404() {
        login();
        assertEquals(404, GET("/api/conversations/987654321/deleted-attachments").status.intValue());
    }

    @Test
    void deletedAttachmentsRequiresAuth() {
        assertEquals(401, GET("/api/conversations/1/deleted-attachments").status.intValue());
    }

    /** A second attachment on the conversation's message, with no file behind it; returns its uuid. */
    private static String addAttachment(Long conversationId, String filename) {
        return Tx.run(() -> {
            Message carrier = Message.find("conversation.id = ?1 ORDER BY id ASC", conversationId).first();
            var att = new MessageAttachment();
            att.message = carrier;
            att.uuid = java.util.UUID.randomUUID().toString();
            att.originalFilename = filename;
            att.storagePath = carrier.conversation.agent.name + "/attachments/" + conversationId + "/" + att.uuid + ".png";
            att.mimeType = "image/png";
            att.sizeBytes = 1;
            att.kind = MessageAttachment.KIND_IMAGE;
            att.save();
            return att.uuid;
        });
    }

    // --- asciiSafeFilename helper (reflection) ---

    private String asciiSafeFilename(String name) throws Exception {
        var m = controllers.ApiAttachmentsController.class.getDeclaredMethod(
                "asciiSafeFilename", String.class);
        m.setAccessible(true);
        return (String) m.invoke(null, name);
    }

    @Test
    void asciiSafeFilenameReturnsDefaultForNull() throws Exception {
        assertEquals("file", asciiSafeFilename(null));
    }

    @Test
    void asciiSafeFilenameReturnsDefaultForEmptyInput() throws Exception {
        assertEquals("file", asciiSafeFilename(""));
    }

    @Test
    void asciiSafeFilenameReplacesQuoteAndBackslashWithUnderscore() throws Exception {
        // The two explicit exclusions in the ASCII range.
        var result = asciiSafeFilename("nasty\"name\\thing.txt");
        assertEquals("nasty_name_thing.txt", result);
    }

    @Test
    void asciiSafeFilenameReplacesControlAndHighBitsWithUnderscore() throws Exception {
        // Char < 0x20 (control chars) and >= 0x7F (DEL + high) become _.
        var withControlAndDel = "okend.txt";
        var result = asciiSafeFilename(withControlAndDel);
        assertEquals("ok__end.txt", result);
    }

    @Test
    void asciiSafeFilenameKeepsExtensionForNonAsciiBase() throws Exception {
        // Non-ASCII chars get replaced but ASCII chars in the extension survive.
        var result = asciiSafeFilename("文件.docx");
        assertFalse(result.isEmpty());
        assertTrue(result.endsWith(".docx"));
    }
}
