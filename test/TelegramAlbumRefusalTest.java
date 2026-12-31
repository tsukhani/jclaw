import channels.InboundMessage;
import channels.PendingAttachment;
import channels.TelegramChannel;
import channels.TelegramFileDownloader;
import models.Agent;
import models.MessageAttachment;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.AgentService;
import services.AttachmentService;
import services.Tx;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/** A message whose files are not all accepted gets no turn, so none of its files may stay staged. */
class TelegramAlbumRefusalTest extends UnitTest {

    private static final String TOKEN = "4304:jf1811-album-token";
    private static final byte[] CONTENT = "a file".getBytes(StandardCharsets.UTF_8);
    private static final String GONE = "{\"ok\":false,\"error_code\":400,\"description\":\"file is gone\"}";

    private MockTelegramServer mock;
    private Field downloadClient;
    private Object productionDownloadClient;
    private Agent agent;
    private Path staging;

    @BeforeEach
    void setup() throws Exception {
        mock = new MockTelegramServer();
        mock.start();
        TelegramChannel.installForTest(TOKEN, mock.telegramUrl());
        // A file's bytes come from a client that refuses loopback, so its stand-in opens no socket.
        downloadClient = TelegramFileDownloader.class.getDeclaredField("DOWNLOAD_CLIENT");
        downloadClient.setAccessible(true);
        productionDownloadClient = downloadClient.get(null);
        downloadClient.set(null, new OkHttpClient.Builder().addInterceptor(chain -> new Response.Builder()
                .request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(ResponseBody.create(CONTENT, MediaType.get("application/octet-stream"))).build()).build());
        agent = Tx.run(() -> AgentService.create("jf1811-album-" + System.nanoTime(), "openrouter", "gpt-4.1"));
        staging = AgentService.workspacePath(agent.name).resolve("attachments/staging");
    }

    @AfterEach
    void teardown() throws Exception {
        downloadClient.set(null, productionDownloadClient);
        mock.close();
    }

    @Test
    void aFileOverTheLimitTakesTheAlbumsStagedFilesWithIt() throws Exception {
        mock.enqueueResponse("getFile", 200, fileOf(CONTENT.length));
        mock.enqueueResponse("getFile", 200, fileOf(TelegramFileDownloader.MAX_FILE_BYTES + 1));

        assertNull(TelegramChannel.prepareInboundAttachments(TOKEN, agent, album()));

        assertEquals(List.of(), stagedFiles());
        assertNotice("too large");
    }

    @Test
    void aFileThatCannotBeDownloadedTakesTheAlbumsStagedFilesWithIt() throws Exception {
        mock.enqueueResponse("getFile", 200, fileOf(CONTENT.length));
        mock.enqueueResponse("getFile", 200, GONE);

        assertNull(TelegramChannel.prepareInboundAttachments(TOKEN, agent, album()));

        assertEquals(List.of(), stagedFiles());
        assertNotice("download your file from Telegram");
    }

    @Test
    void aRefusedAlbumLeavesAnotherRequestsStagedFile() throws Exception {
        Files.createDirectories(staging);
        Files.write(staging.resolve("another-request.pdf"), CONTENT);
        mock.enqueueResponse("getFile", 200, fileOf(CONTENT.length));
        mock.enqueueResponse("getFile", 200, GONE);

        assertNull(TelegramChannel.prepareInboundAttachments(TOKEN, agent, album()));

        assertEquals(List.of("another-request.pdf"), stagedFiles());
    }

    @Test
    void anAlbumWithNoRefusalKeepsEveryFileStaged() throws Exception {
        mock.respondWith("getFile", 200, fileOf(CONTENT.length));

        var inputs = TelegramChannel.prepareInboundAttachments(TOKEN, agent, album());

        assertNotNull(inputs);
        assertEquals(List.of("first.pdf", "second.pdf"), inputs.stream().map(AttachmentService.Input::originalFilename).toList());
        assertEquals(inputs.stream().map(i -> i.attachmentId() + ".pdf").sorted().toList(), stagedFiles());
        assertEquals(0, mock.countRequests("sendMessage"));
    }

    private static InboundMessage album() {
        return new InboundMessage("42", "private", "look", "42", "ada", "Ada", false,
                List.of(file("F1", "first.pdf"), file("F2", "second.pdf")), "album-1", 7, null, null, false, false);
    }

    private static PendingAttachment file(String id, String name) {
        return new PendingAttachment(id, name, "application/pdf", CONTENT.length, MessageAttachment.KIND_FILE);
    }

    private static String fileOf(long bytes) {
        return """
                {"ok":true,"result":{"file_id":"F","file_unique_id":"u","file_path":"documents/file.pdf",
                 "file_size":%d}}""".formatted(bytes);
    }

    private void assertNotice(String part) {
        assertEquals(1, mock.countRequests("sendMessage"));
        assertTrue(mock.requests().stream().anyMatch(r -> r.method().equalsIgnoreCase("sendMessage")
                && r.body().contains(part)), () -> mock.requests().toString());
    }

    private List<String> stagedFiles() throws IOException {
        if (!Files.isDirectory(staging)) return List.of();
        try (Stream<Path> files = Files.list(staging)) {
            return files.map(f -> f.getFileName().toString()).sorted().toList();
        }
    }
}
