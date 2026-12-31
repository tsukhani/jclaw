import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.k2fsa.sherpa.onnx.Vad;
import controllers.VoiceController;
import models.Agent;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.mvc.Http;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.Tx;
import services.transcription.AsrSidecarClient;
import services.voice.PcmWindower;
import services.voice.SherpaNative;
import services.voice.VoiceSession;
import services.voice.VoiceVad;
import utils.HttpFactories;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link VoiceVad}: which model file it gives sherpa, and sherpa's native detector over the real Silero model. sherpa
 * ends the whole JVM on a file that is not a Silero model, so the tests of a refused one put an unloadable library in
 * place of sherpa's: a {@link VoiceVad} that got as far as sherpa then throws, and fails the test, instead.
 *
 * <p>A checkout holds the real model only once voice mode has fetched it, and one without it skips the detector's test
 * rather than download it. That test's fixture is 3.2 s of 16 kHz mono speech, synthesized with Kokoro-82M
 * (Apache-2.0): two sentences, and a pause between them.
 */
class VoiceVadTest extends UnitTest {

    private static final String URL = "https://models.example.com/silero_vad.onnx";
    private static final String DEFAULT_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx";
    private static final String PINNED_SHA256 = "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6";
    private static final String MODEL_URL_KEY = "voice.vad.modelUrl";
    private static final String TIMEOUT_KEY = "voice.vad.downloadTimeoutSeconds";
    private static final byte[] PAGE = "<!DOCTYPE html><html><body>silero_vad.onnx</body></html>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] MODEL = "the pinned model".getBytes(StandardCharsets.UTF_8);

    private static final int WAV_HEADER_BYTES = 44;
    private static final int ROUNDS = 5;
    /** About a second, in which the round's last segment of speech finishes. */
    private static final int SILENT_WINDOWS = 32;

    private final String nativePath = System.getProperty(SherpaNative.NATIVE_PATH);
    /** Where {@code new VoiceVad()} keeps its model in this JVM. */
    private final Path modelDir = Play.applicationPath.toPath()
            .resolve(Play.configuration.getProperty(VoiceVad.MODEL_DIR_PROPERTY));

    @TempDir
    Path dir;

    @BeforeEach
    void startWithoutAModel() throws IOException {
        Files.deleteIfExists(modelDir.resolve("silero_vad.onnx"));
    }

    @AfterEach
    void putBackTheNativePathAndTheSettings() throws IOException {
        if (nativePath == null) System.clearProperty(SherpaNative.NATIVE_PATH);
        else System.setProperty(SherpaNative.NATIVE_PATH, nativePath);
        Tx.run(() -> {
            ConfigService.delete(MODEL_URL_KEY);
            ConfigService.delete(TIMEOUT_KEY);
        });
        Files.deleteIfExists(modelDir.resolve("silero_vad.onnx"));
    }

    @Test
    void aWebPageServedInPlaceOfTheModelIsRefusedAndLeavesNothing() throws IOException {
        var e = assertThrows(IOException.class, () -> provision(serving(200, PAGE), sha256(MODEL)));

        assertEquals(mismatch(URL, sha256(MODEL), sha256(PAGE)), e.getMessage());
        assertEquals(List.of(), files(dir));
    }

    @Test
    void aFailedDownloadLeavesNothing() throws IOException {
        var e = assertThrows(IOException.class, () -> provision(serving(404, MODEL), sha256(MODEL)));

        assertEquals("HTTP 404 fetching " + URL, e.getMessage());
        assertEquals(List.of(), files(dir));
    }

    @Test
    void aDamagedModelIsReplacedByAFreshDownload() throws IOException {
        Files.write(dir.resolve("silero_vad.onnx"), Arrays.copyOf(MODEL, MODEL.length - 1));

        var model = provision(serving(200, MODEL), sha256(MODEL));

        assertEquals(dir.resolve("silero_vad.onnx"), model);
        assertArrayEquals(MODEL, Files.readAllBytes(model));
        assertEquals(List.of(model), files(dir));
    }

    @Test
    void aDamagedModelIsDeletedEvenWhenItsReplacementIsRefused() throws IOException {
        Files.write(dir.resolve("silero_vad.onnx"), PAGE);

        var e = assertThrows(IOException.class, () -> provision(serving(200, PAGE), sha256(MODEL)));

        assertEquals(mismatch(URL, sha256(MODEL), sha256(PAGE)), e.getMessage());
        assertEquals(List.of(), files(dir));
    }

    @Test
    void aModelThatMatchesThePinIsUsedWithoutARequest() throws IOException {
        Files.write(dir.resolve("silero_vad.onnx"), MODEL);
        var requested = new ArrayList<String>();

        var model = provision(client(requested, new ArrayList<>(), 200, body(PAGE, PAGE.length)), sha256(MODEL));

        assertEquals(List.of(), requested);
        assertEquals(dir.resolve("silero_vad.onnx"), model);
        assertArrayEquals(MODEL, Files.readAllBytes(model));
    }

    @Test
    void twoSessionsOpeningAtOnceOnADamagedModelShareOneDownload() throws Exception {
        Files.write(dir.resolve("silero_vad.onnx"), PAGE);
        var requests = new AtomicInteger();
        var client = new AtomicReference<OkHttpClient>();
        var second = new FutureTask<>(() -> provision(client.get(), sha256(MODEL)));
        var secondThread = Thread.ofPlatform().unstarted(second);
        client.set(new OkHttpClient.Builder().addInterceptor(chain -> {
            if (requests.incrementAndGet() == 1) {
                secondThread.start();
                AwaitFixture.await().atMost(Duration.ofSeconds(10)).until(() ->
                        secondThread.getState() == Thread.State.BLOCKED || requests.get() == 2);
            }
            return answer(chain, 200, body(MODEL, MODEL.length));
        }).build());

        assertEquals(dir.resolve("silero_vad.onnx"), provision(client.get(), sha256(MODEL)));
        assertEquals(dir.resolve("silero_vad.onnx"), second.get(10, TimeUnit.SECONDS));

        assertEquals(1, requests.get());
        assertArrayEquals(MODEL, Files.readAllBytes(dir.resolve("silero_vad.onnx")));
        assertEquals(List.of(dir.resolve("silero_vad.onnx")), files(dir));
    }

    @Test
    void aBodyUpToThePinnedLengthIsAcceptedAndOneByteMoreIsRefused() throws IOException {
        assertEquals(643_854, VoiceVad.MODEL_BYTES);
        var longest = new byte[(int) VoiceVad.MODEL_BYTES];
        var tooLong = new byte[longest.length + 1];

        var announced = assertThrows(IOException.class, () -> provision(serving(200, tooLong), sha256(tooLong)));
        assertEquals("refusing a 643855-byte download of " + URL, announced.getMessage());
        var unannounced = assertThrows(IOException.class, () -> provision(
                client(new ArrayList<>(), new ArrayList<>(), 200, body(tooLong, -1)), sha256(tooLong)));
        assertEquals(URL + " exceeds 643854 bytes", unannounced.getMessage());
        assertEquals(List.of(), files(dir));

        assertArrayEquals(longest, Files.readAllBytes(provision(serving(200, longest), sha256(longest))));
    }

    @Test
    void theDownloadIsBoundedByItsTimeoutSettingAndByTenMinutesWithoutOne() {
        var timeouts = new ArrayList<Duration>();
        var client = client(new ArrayList<>(), timeouts, 404, body(PAGE, PAGE.length));

        assertThrows(IOException.class, () -> provision(client, sha256(MODEL)));
        Tx.run(() -> ConfigService.set(TIMEOUT_KEY, "45"));
        assertThrows(IOException.class, () -> provision(client, sha256(MODEL)));

        assertEquals(List.of(Duration.ofSeconds(600), Duration.ofSeconds(45)), timeouts);
    }

    @Test
    void aRefusedModelNeverReachesSherpa() throws IOException {
        makeSherpaUnloadable();
        var requested = new ArrayList<String>();
        var client = client(requested, new ArrayList<>(), 200, body(PAGE, PAGE.length));

        var e = assertThrows(UncheckedIOException.class, () -> openAndClose(client));

        assertEquals("failed to provision Silero VAD model: " + mismatch(DEFAULT_URL, PINNED_SHA256, sha256(PAGE)), e.getMessage());
        assertEquals(List.of(DEFAULT_URL), requested);
        assertEquals(List.of(), files(modelDir));
    }

    @Test
    void anotherModelFromTheUrlSettingIsRefusedWithWhatTheSettingMustServe() throws IOException {
        makeSherpaUnloadable();
        Tx.run(() -> ConfigService.set(MODEL_URL_KEY, URL));
        var requested = new ArrayList<String>();
        var client = client(requested, new ArrayList<>(), 200, body(MODEL, MODEL.length));

        var e = assertThrows(UncheckedIOException.class, () -> openAndClose(client));

        assertEquals("failed to provision Silero VAD model: " + mismatch(URL, PINNED_SHA256, sha256(MODEL))
                + ". voice.vad.modelUrl must serve the same file as " + DEFAULT_URL
                + "; delete the setting to fetch it from there", e.getMessage());
        assertEquals(List.of(URL), requested);
        assertEquals(List.of(), files(modelDir));
    }

    @Test
    void openingVoiceModeOnARefusedModelSendsTheClientAnErrorFrameEachTime() throws ReflectiveOperationException, IOException {
        makeSherpaUnloadable();
        var agent = Tx.run(() -> AgentService.create("voice-vad-" + System.nanoTime(), "openrouter", "gpt-4.1"));
        var socket = new RecordingSocket();

        openVoiceMode(agent, socket);
        openVoiceMode(agent, socket);

        var frame = new JsonObject();
        frame.addProperty("type", "error");
        frame.addProperty("message", "voice engine unavailable: failed to provision Silero VAD model: "
                + mismatch(DEFAULT_URL, PINNED_SHA256, sha256(PAGE)));
        assertEquals(List.of(frame, frame), socket.frames);
        assertEquals(List.of(), files(modelDir));
    }

    @Test
    void roundsOfSpeechLeaveNoSegmentQueuedInNativeMemory() throws Exception {
        var fetched = Play.applicationPath.toPath().resolve("data/voice-models/silero_vad.onnx");
        assumeTrue(Files.isRegularFile(fetched), "data/voice-models/ holds no Silero model");
        Files.createDirectories(modelDir);
        Files.copy(fetched, modelDir.resolve("silero_vad.onnx"));
        var round = speechThenSilence();
        var speechWindows = new int[1];

        try (var detector = new VoiceVad()) {
            var windower = new PcmWindower(VoiceVad.WINDOW);
            for (var i = 0; i < ROUNDS; i++) {
                windower.accept(round, round.length, window -> {
                    if (detector.isSpeech(window)) speechWindows[0]++;
                });
            }

            assertEquals(461, speechWindows[0], "the windows heard as speech when the queue was left to grow");
            assertEquals(0, queuedSegments(detector));
        }
    }

    /** The {@code init} frame's handler, which {@code socket()} needs a WebSocket handshake to reach. */
    private static void openVoiceMode(Agent agent, RecordingSocket socket) throws ReflectiveOperationException {
        var init = VoiceController.class.getDeclaredMethod("initSession", JsonObject.class, String.class,
                AsrSidecarClient.class, Http.Outbound.class, Object.class, AtomicReference.class, AtomicInteger.class,
                AtomicReference.class, AtomicReference.class);
        init.setAccessible(true);
        var frame = new JsonObject();
        frame.addProperty("type", "init");
        frame.addProperty("agentId", agent.id);
        var opened = new AtomicReference<VoiceSession>();
        var failure = new AtomicReference<ReflectiveOperationException>();
        HttpFactories.runWith(serving(200, PAGE), () -> {
            try {
                init.invoke(null, frame, "admin", new AsrSidecarClient(), socket, new Object(), new AtomicReference<>(),
                        new AtomicInteger(), opened, new AtomicReference<>());
            } catch (ReflectiveOperationException e) {
                failure.set(e);
            }
        });
        if (failure.get() != null) throw failure.get();
        assertNull(opened.get(), "a session opened");
    }

    /** Every frame a voice session sends its client, in order. */
    private static final class RecordingSocket extends Http.Outbound {
        final List<JsonObject> frames = new ArrayList<>();

        @Override public void send(String data) {
            frames.add(JsonParser.parseString(data).getAsJsonObject());
        }

        @Override public void sendBinary(byte[] data) {
            throw new AssertionError("a refused session sends no audio");
        }

        @Override public boolean isOpen() {
            return true;
        }

        @Override public void close() {
            throw new AssertionError("a refused session leaves the socket open");
        }
    }

    private void makeSherpaUnloadable() throws IOException {
        var library = dir.resolve(SherpaNative.jniLibrary(SherpaNative.hostClassifier()));
        Files.writeString(library, "not a library");
        System.setProperty(SherpaNative.NATIVE_PATH, dir.toString());
    }

    private static void openAndClose(OkHttpClient client) {
        HttpFactories.runWith(client, () -> {
            try (var _ = new VoiceVad()) {
                fail("a detector opened");
            }
        });
    }

    private Path provision(OkHttpClient client, String sha256) throws IOException {
        try {
            return HttpFactories.callWith(client, () -> {
                try {
                    return VoiceVad.provision(dir, URL, sha256);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private static OkHttpClient serving(int code, byte[] bytes) {
        return client(new ArrayList<>(), new ArrayList<>(), code, body(bytes, bytes.length));
    }

    /** Answers every request with {@code body}, noting the URL asked for and the time the whole call may take. */
    private static OkHttpClient client(List<String> requested, List<Duration> timeouts, int code, ResponseBody body) {
        Interceptor canned = chain -> {
            requested.add(chain.request().url().toString());
            timeouts.add(Duration.ofNanos(chain.call().timeout().timeoutNanos()));
            return answer(chain, code, body);
        };
        return new OkHttpClient.Builder().addInterceptor(canned).build();
    }

    private static Response answer(Interceptor.Chain chain, int code, ResponseBody body) {
        return new Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("canned")
                .body(body)
                .build();
    }

    /** @param length what the response says its body's length is; -1 when it does not say */
    private static ResponseBody body(byte[] bytes, long length) {
        return ResponseBody.create(new Buffer().write(bytes), MediaType.get("text/html"), length);
    }

    private static String mismatch(String url, String pinned, String served) {
        return "checksum mismatch for " + url + ": expected " + pinned + ", got " + served;
    }

    private static List<Path> files(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> listed = Files.list(dir)) {
            return listed.sorted().toList();
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private static byte[] speechThenSilence() throws IOException {
        var wav = Files.readAllBytes(Play.applicationPath.toPath().resolve("test/voice-vad-speech.wav"));
        var pcm = Arrays.copyOfRange(wav, WAV_HEADER_BYTES, wav.length);
        return Arrays.copyOf(pcm, pcm.length + SILENT_WINDOWS * VoiceVad.WINDOW * Short.BYTES);
    }

    /** Empties sherpa's queue to count it: its API has no size. */
    private static int queuedSegments(VoiceVad detector) throws ReflectiveOperationException {
        var field = VoiceVad.class.getDeclaredField("vad");
        field.setAccessible(true);
        var vad = (Vad) field.get(detector);
        var segments = 0;
        while (!vad.empty()) {
            vad.pop();
            segments++;
        }
        return segments;
    }
}
