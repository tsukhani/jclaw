import agents.ToolRegistry;
import llm.LlmResilience;
import llm.ProviderRegistry;
import llm.routing.RouterPolicy;
import memory.MemoryVectorSettings;
import models.Agent;
import models.AgentToolConfig;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.Play;
import play.test.Fixtures;
import play.test.UnitTest;
import services.AgentService;
import services.ConfigService;
import services.DependencyHealth;
import services.EventLogger;
import services.FetchSidecarManager;
import services.OcrHealthProbe;
import services.OperatorAlerts;
import services.StealthSidecarManager;
import services.TailscaleFunnel;
import services.Tx;
import services.UvProbe;
import services.WireGuardAccess;
import services.transcription.FfmpegProbe;
import services.transcription.FfmpegProcess;
import tools.HarnessSandbox;
import utils.CircuitBreakers;
import utils.HttpFactories;
import utils.TikaHolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * JF-1053: the operator hears once when a host dependency of a feature that is on stops working, and once when it
 * works again. Every probe runs for real against a stand-in program ({@code FfmpegProcess}, {@code UvProbe},
 * {@code HarnessSandbox} seams, {@code ocr.tesseract.path}), a stand-in Tailscale runner or a stubbed HTTP transport,
 * and the alerts are read as sent, with a web destination set that no conversation has.
 */
class DependencyHealthTest extends UnitTest {

    private static final String WG_URL = "https://jclaw.example.com";
    private static final String WG_OTHER_URL = "https://jclaw-two.example.com";
    private static final String OS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    private static final boolean MAC = OS.contains("mac") || OS.contains("darwin");
    private static final boolean LINUX = OS.contains("linux");
    private static final String BWRAP_REFUSAL = "bwrap: No permissions to create new namespace";

    @TempDir
    Path dir;

    private String savedOcrPath;
    private final List<String> breakers = new ArrayList<>();

    @BeforeEach
    void startFromNoStateAndWorkingStandIns() throws Exception {
        EventLogger.flush();
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        DependencyHealth.resetForTest();
        savedOcrPath = Play.configuration.getProperty(TikaHolder.OCR_PATH_KEY);
        Play.configuration.setProperty(TikaHolder.OCR_PATH_KEY, dir.toString());
        FfmpegProbe.setForTest(null);
        UvProbe.setForTest(null);
        OcrHealthProbe.setForTest(null);
        for (var name : List.of("ffmpeg", "ffprobe", "uv", "sandbox")) program(name, "exit 0");
        program("tesseract", "echo 'tesseract 5.5.1'");
    }

    @AfterEach
    void putBackWhatTheTestsChanged() {
        if (savedOcrPath == null) Play.configuration.remove(TikaHolder.OCR_PATH_KEY);
        else Play.configuration.setProperty(TikaHolder.OCR_PATH_KEY, savedOcrPath);
        FfmpegProbe.setForTest(null);
        UvProbe.setForTest(null);
        OcrHealthProbe.setForTest(null);
        TailscaleFunnel.resetForTest();
        WireGuardAccess.resetForTest();
        ShellSandboxDefaults.reset();
        breakers.forEach(CircuitBreakers::remove);
        // A stand-in's bwrap launch is cached as any is; this launches the host's own again.
        if (LINUX) HarnessSandbox.availabilityNow();
        DependencyHealth.resetForTest();
        // Every key and row these tests wrote, the states included, on a database @BeforeEach emptied.
        Fixtures.deleteDatabase();
        ConfigService.clearCache();
        ProviderRegistry.refresh();
    }

    // ----- the state machine, on ffmpeg -----

    @Test
    void oneFailedCheckBetweenGoodOnesSendsNothing() throws Exception {
        var sent = sent(() -> {
            check("ffmpeg");
            program("ffmpeg", "exit 134");
            check("ffmpeg");
            program("ffmpeg", "exit 0");
            check("ffmpeg");
            program("ffmpeg", "exit 134");
            check("ffmpeg");
        });

        assertEquals(List.of(), sent);
        assertEquals(DependencyHealth.WORKING, DependencyHealth.state("ffmpeg"));
    }

    @Test
    void anFfmpegThatFailsTwoChecksInARowIsAnnouncedOnceAndReportedToItsReaders() throws Exception {
        var sent = sent(() -> {
            check("ffmpeg");
            program("ffmpeg", "exit 134");
            check("ffmpeg");
            check("ffmpeg");
            check("ffmpeg");
        });

        assertEquals(List.of(new OperatorAlerts.Sent("JClaw alert: ffmpeg stopped working: ffmpeg -version exited 134. "
                + "Video frames, voice notes and audio for models will fail until it is fixed.", true)), sent);
        assertEquals(DependencyHealth.DOWN, DependencyHealth.state("ffmpeg"));
        assertEquals(new FfmpegProbe.ProbeResult(false, "ffmpeg -version exited 134"),
                withStandIns(FfmpegProbe::current), "the success cached before is gone, with no failed run first");
    }

    @Test
    void aRepairedFfmpegIsAnnouncedOnce() throws Exception {
        sent(() -> {
            check("ffmpeg");
            program("ffmpeg", "exit 134");
            check("ffmpeg");
            check("ffmpeg");
        });
        assertEquals(DependencyHealth.DOWN, DependencyHealth.state("ffmpeg"));
        program("ffmpeg", "exit 0");

        var sent = sent(() -> {
            check("ffmpeg");
            check("ffmpeg");
        });

        assertEquals(List.of(new OperatorAlerts.Sent("JClaw: ffmpeg works again; video frames, voice notes and audio "
                + "for models will no longer fail.", false)), sent);
        assertEquals(DependencyHealth.WORKING, DependencyHealth.state("ffmpeg"));
    }

    @Test
    void aDependencyNeverSeenWorkingSendsNothingAndStaysWithoutState() throws Exception {
        program("ffmpeg", "exit 134");

        var sent = sent(() -> {
            check("ffmpeg");
            check("ffmpeg");
            check("ffmpeg");
        });

        assertEquals(List.of(), sent);
        assertNull(DependencyHealth.state("ffmpeg"));
    }

    @Test
    void aDependencyThatBrokeWhileJclawWasStoppedIsAnnouncedAtTheSecondCheckAfterTheRestart() throws Exception {
        sent(() -> check("ffmpeg"));
        program("ffmpeg", "exit 134");
        sent(() -> check("ffmpeg"));
        DependencyHealth.resetForTest();

        var first = sent(() -> check("ffmpeg"));
        var second = sent(() -> check("ffmpeg"));

        assertEquals(List.of(), first, "the failure counted before the restart is not carried over it");
        assertEquals(List.of("JClaw alert: ffmpeg stopped working: ffmpeg -version exited 134. Video frames, voice "
                + "notes and audio for models will fail until it is fixed."), texts(second));
        assertEquals(DependencyHealth.DOWN, DependencyHealth.state("ffmpeg"));
    }

    @Test
    void withNoDestinationTheStatesStillAdvanceAndNothingIsSent() throws Exception {
        check("ffmpeg");
        program("ffmpeg", "exit 134");
        var seen = OperatorAlerts.captureSentForTest(() -> {
            check("ffmpeg");
            check("ffmpeg");
        });

        assertEquals(List.of(), seen);
        assertEquals(DependencyHealth.DOWN, DependencyHealth.state("ffmpeg"));
    }

    // ----- a whole round, and which features count as on -----

    @Test
    void withNothingSetTheRoundChecksFfmpegFfprobeUvAndTesseractAndAnnouncesEachOutageAndRecoveryOnce()
            throws Exception {
        assertEquals(List.of("ffmpeg", "ffprobe", "uv", "tesseract"), ids());
        var working = sent(() -> round());
        assertEquals(List.of(), working);

        for (var name : List.of("ffmpeg", "ffprobe", "uv", "tesseract")) program(name, "exit 1");
        var broken = sent(() -> {
            round();
            round();
            round();
        });
        for (var name : List.of("ffmpeg", "ffprobe", "uv")) program(name, "exit 0");
        program("tesseract", "echo 'tesseract 5.5.1'");
        var repaired = sent(() -> {
            round();
            round();
        });

        var tesseract = dir.resolve("tesseract");
        assertEquals(List.of(
                "JClaw alert: ffmpeg stopped working: ffmpeg -version exited 1. Video frames, voice notes and audio "
                        + "for models will fail until it is fixed.",
                "JClaw alert: ffprobe stopped working: ffprobe -version exited 1. Reading video lengths for frame "
                        + "sampling will fail until it is fixed.",
                "JClaw alert: uv stopped working: uv --version exited 1. Voice mode, sidecar text to speech, "
                        + "browser-impersonating fetches and stealth page renders will fail until it is fixed.",
                "JClaw alert: tesseract stopped working: " + tesseract + " --version exited 1. OCR of images and "
                        + "scanned PDFs will fail until it is fixed."), texts(broken));
        assertEquals(List.of(
                "JClaw: ffmpeg works again; video frames, voice notes and audio for models will no longer fail.",
                "JClaw: ffprobe works again; reading video lengths for frame sampling will no longer fail.",
                "JClaw: uv works again; voice mode, sidecar text to speech, browser-impersonating fetches and "
                        + "stealth page renders will no longer fail.",
                "JClaw: tesseract works again; OCR of images and scanned PDFs will no longer fail."), texts(repaired));
    }

    @Test
    void uvIsCheckedForVoiceModeWithNoSidecarSelectedAndItsAlertNamesEachSelectedOne() throws Exception {
        ConfigService.set("tts.engine", "jvm");
        ConfigService.set(FetchSidecarManager.CFG_ENABLED, "false");
        ConfigService.set(StealthSidecarManager.CFG_ENABLED, "false");
        assertEquals("voice mode", feature("uv"));

        ConfigService.set("transcription.provider", "whisper-local");
        var sent = sent(() -> {
            check("uv");
            program("uv", "exit 2");
            check("uv");
            check("uv");
            program("uv", "exit 0");
            check("uv");
        });

        assertEquals(List.of(
                "JClaw alert: uv stopped working: uv --version exited 2. Voice mode and local transcription will fail "
                        + "until it is fixed.",
                "JClaw: uv works again; voice mode and local transcription will no longer fail."), texts(sent));
    }

    @Test
    void everySidecarSelectionIsNamedInTheUvAlert() {
        ConfigService.set("tts.engine", "jvm");
        ConfigService.set(FetchSidecarManager.CFG_ENABLED, "false");
        ConfigService.set(StealthSidecarManager.CFG_ENABLED, "false");
        ConfigService.set("transcription.diarization.provider", "pyannote-local");
        ConfigService.set("imagegen.provider", "flux-local");
        ConfigService.set("videogen.provider", "wan-local");

        assertEquals("voice mode, local diarization, local image generation and local video generation",
                feature("uv"));
        ConfigService.set("videogen.provider", "ltx-local");
        assertEquals("voice mode, local diarization, local image generation and local video generation",
                feature("uv"));
        ConfigService.set("videogen.provider", "replicate");
        ConfigService.set("imagegen.provider", "openai");
        assertEquals("voice mode and local diarization", feature("uv"));
    }

    @Test
    void tesseractIsNotCheckedWhileOcrIsOff() {
        ConfigService.set("ocr.tesseract.enabled", "false");

        assertFalse(ids().contains("tesseract"), String.valueOf(ids()));
    }

    // ----- the sandbox -----

    @Test
    void theSandboxIsCheckedWhileAKeyConfinesOrAnEnabledAgentHasExec() throws Exception {
        assertFalse(ids().contains("sandbox"), String.valueOf(ids()));

        customAgent("dep-health-no-exec", "dep-health-remote", false);
        assertFalse(ids().contains("sandbox"), "an agent without exec runs nothing in the sandbox");
        var withExec = customAgent("dep-health-exec", "dep-health-remote", true);
        assertEquals("agents' shell commands", feature("sandbox"));
        Tx.run(() -> {
            Agent a = Agent.findById(withExec.id);
            a.enabled = false;
            a.save();
        });
        assertFalse(ids().contains("sandbox"), "a disabled agent runs nothing");

        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "untrusted");
        assertEquals("agents' shell commands", feature("sandbox"));
        ConfigService.set(HarnessSandbox.ACP_SANDBOX_KEY, "true");
        assertEquals("agents' shell commands and sandboxed coding runs", feature("sandbox"));
    }

    @Test
    void aSandboxThatStopsStartingIsAnnouncedOnceAndItsReturnOnce() throws Exception {
        assumeTrue(MAC || LINUX, "the OS sandbox runs on macOS and Linux only");
        ConfigService.set(HarnessSandbox.SHELL_SANDBOX_KEY, "true");
        var standIn = dir.resolve("sandbox");

        var sent = sent(() -> {
            check("sandbox");
            // macOS only looks sandbox-exec up; Linux launches bwrap and reports what it printed.
            if (MAC) Files.delete(standIn);
            else program("sandbox", "echo '" + BWRAP_REFUSAL + "'; exit 1");
            check("sandbox");
            check("sandbox");
            check("sandbox");
            program("sandbox", "exit 0");
            check("sandbox");
        });

        var reason = MAC
                ? "'sandbox-exec' is not available: " + standIn + " not found on PATH (Cannot run program \"" + standIn
                        + "\": Exec failed, error: 2 (No such file or directory) )"
                : "'bwrap' is not available: " + BWRAP_REFUSAL;
        assertEquals(List.of(
                "JClaw alert: the OS sandbox stopped working: " + reason + ". Agents' shell commands will fail until "
                        + "it is fixed.",
                "JClaw: the OS sandbox works again; agents' shell commands will no longer fail."), texts(sent));
    }

    @Test
    void availabilityNowLaunchesBwrapAgainWhereAnEarlierLaunchSucceededWhileAvailabilityKeepsIt() {
        assumeTrue(LINUX, "only Linux launches bwrap to answer availability");
        var standIn = dir.resolve("sandbox");

        HarnessSandbox.callWithSandboxProgramForTest(standIn, () -> {
            assertEquals(new HarnessSandbox.Availability(true, "bwrap", ""), HarnessSandbox.availabilityNow());
            try {
                program("sandbox", "echo '" + BWRAP_REFUSAL + "'; exit 1");
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            assertEquals(new HarnessSandbox.Availability(true, "bwrap", ""), HarnessSandbox.availability(),
                    "availability serves the launch it kept");
            assertEquals(new HarnessSandbox.Availability(false, "bwrap", "'bwrap' is not available: " + BWRAP_REFUSAL),
                    HarnessSandbox.availabilityNow());
            return null;
        });
    }

    // ----- Tailscale -----

    @Test
    void tailscaleIsNotProbedWhileFunnelIsOff() throws Exception {
        var commands = new CopyOnWriteArrayList<List<String>>();
        TailscaleFunnel.setRunnerForTest((command, _) -> {
            commands.add(command);
            return new TailscaleFunnel.ExecResult(0, "", "", false);
        });

        sent(this::round);

        assertEquals(List.of(), commands);
        assertFalse(ids().contains("tailscale"), String.valueOf(ids()));
    }

    @Test
    void aTailscaleThatStopsAnsweringIsAnnouncedOnceAndItsReturnOnce() throws Exception {
        ConfigService.set(TailscaleFunnel.CFG_ENABLED, "true");
        var running = new boolean[] {true};
        TailscaleFunnel.setRunnerForTest((command, _) -> {
            if (command.getFirst().equals("which")) return new TailscaleFunnel.ExecResult(0, "/usr/bin/tailscale", "", false);
            return running[0]
                    ? new TailscaleFunnel.ExecResult(0, "{\"BackendState\":\"Running\",\"Self\":{\"DNSName\":\"h.ts.net.\"}}", "", false)
                    : new TailscaleFunnel.ExecResult(1, "", "failed to connect to local tailscaled\n", false);
        });

        var sent = sent(() -> {
            check("tailscale");
            running[0] = false;
            check("tailscale");
            check("tailscale");
            check("tailscale");
            running[0] = true;
            check("tailscale");
        });

        assertEquals(List.of(
                "JClaw alert: Tailscale stopped working: failed to connect to local tailscaled. Webhooks through "
                        + "Tailscale Funnel will fail until it is fixed.",
                "JClaw: Tailscale works again; webhooks through Tailscale Funnel will no longer fail."), texts(sent));
    }

    // ----- local providers -----

    @Test
    void aLocalProviderInUseThatStopsAnsweringIsAnnouncedNamingWhatUsesIt() throws Exception {
        var provider = localProvider();
        customAgent("dep-health-user", provider, false);
        ConfigService.set(MemoryVectorSettings.KEY_ENABLED, "true");
        ConfigService.set(MemoryVectorSettings.KEY_PROVIDER, provider);
        ConfigService.set(RouterPolicy.CLASSIFIER_PROVIDER, provider);
        ConfigService.set(RouterPolicy.CLASSIFIER_MODEL, "classifier");
        var up = new boolean[] {true};
        var http = client(chain -> up[0] ? reply(chain, 200, "{\"data\":[]}") : reply(chain, 503, "down"));

        var sent = sent(() -> HttpFactories.callWith(http, () -> {
            check("provider-" + provider);
            up[0] = false;
            check("provider-" + provider);
            check("provider-" + provider);
            check("provider-" + provider);
            up[0] = true;
            check("provider-" + provider);
            return null;
        }));

        assertEquals(List.of(
                "JClaw alert: local provider '" + provider + "' stopped working: GET http://127.0.0.1:1/v1/models "
                        + "returned HTTP 503. The agents that use it, memory embeddings and the router's classifier "
                        + "will fail until it is fixed.",
                "JClaw: local provider '" + provider + "' works again; the agents that use it, memory embeddings and "
                        + "the router's classifier will no longer fail."), texts(sent));
    }

    @Test
    void aLocalProviderIsCheckedOnlyWhileSomethingUsesIt() {
        var provider = localProvider();
        assertFalse(ids().contains("provider-" + provider), String.valueOf(ids()));

        ConfigService.set(RouterPolicy.CLASSIFIER_PROVIDER, provider);
        assertFalse(ids().contains("provider-" + provider), "a classifier provider with no model is not in use");
        ConfigService.set(RouterPolicy.CLASSIFIER_MODEL, "classifier");
        assertEquals(DependencyHealth.CLASSIFIER_FEATURE, feature("provider-" + provider));

        ConfigService.set("provider." + provider + ".enabled", "false");
        assertFalse(ids().contains("provider-" + provider), "the model router skips a provider switched off");
        ConfigService.set("provider." + provider + ".enabled", "true");
        assertTrue(ids().contains("provider-" + provider), String.valueOf(ids()));

        ConfigService.set("provider." + provider + ".local", "false");
        assertFalse(ids().contains("provider-" + provider), "a remote provider is its breaker's to report");
    }

    @Test
    void aProviderIsInUseThroughAnyModelSlotOfAnEnabledAgentAndThroughEmbeddingsOnlyWhileTheyAreOn() {
        var embeddings = localProvider();
        var ofADisabledAgent = localProvider();
        var fallback = localProvider();
        var compaction = localProvider();
        var autocapture = localProvider();
        ConfigService.set(MemoryVectorSettings.KEY_ENABLED, "false");
        ConfigService.set(MemoryVectorSettings.KEY_PROVIDER, embeddings);
        var disabled = customAgent("dep-health-disabled", ofADisabledAgent, false);
        Tx.run(() -> {
            Agent a = Agent.findById(disabled.id);
            a.enabled = false;
            a.save();
        });
        var user = customAgent("dep-health-slots", "dep-health-remote", false);
        Tx.run(() -> {
            Agent a = Agent.findById(user.id);
            a.fallbackProvider = fallback;
            a.compactionProvider = compaction;
            a.memoryAutocaptureProvider = autocapture;
            a.save();
        });

        assertFalse(ids().contains("provider-" + embeddings), "memory embeddings are off");
        assertFalse(ids().contains("provider-" + ofADisabledAgent), "its only agent is disabled");
        assertEquals(DependencyHealth.AGENTS_FEATURE, feature("provider-" + fallback));
        assertEquals(DependencyHealth.AGENTS_FEATURE, feature("provider-" + compaction));
        assertEquals(DependencyHealth.AGENTS_FEATURE, feature("provider-" + autocapture));
        ConfigService.set(MemoryVectorSettings.KEY_ENABLED, "true");
        assertEquals(DependencyHealth.EMBEDDINGS_FEATURE, feature("provider-" + embeddings));
    }

    @Test
    void aLocalProviderNeverSeenWorkingSendsNothingAndStaysWithoutState() {
        var provider = localProvider();
        customAgent("dep-health-never", provider, false);

        var sent = sent(() -> HttpFactories.callWith(client(chain -> reply(chain, 503, "down")), () -> {
            check("provider-" + provider);
            check("provider-" + provider);
            check("provider-" + provider);
            return null;
        }));

        assertEquals(List.of(), sent);
        assertNull(DependencyHealth.state("provider-" + provider));
    }

    @Test
    void aLocalProviderThatAsksForItsKeyIsSentItAndSeenWorking() {
        var provider = localProvider();
        customAgent("dep-health-keyed", provider, false);
        var authorizations = new CopyOnWriteArrayList<String>();
        var http = client(chain -> {
            var auth = chain.request().header("Authorization");
            authorizations.add(String.valueOf(auth));
            return "Bearer dep-health-key".equals(auth) ? reply(chain, 200, "{\"data\":[]}") : reply(chain, 401, "");
        });

        HttpFactories.callWith(http, () -> {
            check("provider-" + provider);
            return null;
        });
        assertNull(DependencyHealth.state("provider-" + provider), "control: without the key the server refuses");
        ConfigService.set("provider." + provider + ".apiKey", "dep-health-key");
        HttpFactories.callWith(http, () -> {
            check("provider-" + provider);
            return null;
        });

        assertEquals(List.of("null", "Bearer dep-health-key"), authorizations);
        assertEquals(DependencyHealth.WORKING, DependencyHealth.state("provider-" + provider));
    }

    @Test
    void aProviderProbeThatThrowsCountsAsAFailedCheck() {
        var provider = localProvider();
        customAgent("dep-health-throws", provider, false);
        var http = client(chain -> reply(chain, 200, "{\"data\":[]}"));

        var sent = sent(() -> HttpFactories.callWith(http, () -> {
            check("provider-" + provider);
            // OkHttp refuses a header value outside printable ASCII before any request is made.
            ConfigService.set("provider." + provider + ".apiKey", "dep-health-k\u00e9y");
            check("provider-" + provider);
            check("provider-" + provider);
            return null;
        }));

        assertEquals(List.of("JClaw alert: local provider '" + provider + "' stopped working: http://127.0.0.1:1/v1 probe "
                + "failed: Unexpected char 0xe9 at 19 in Authorization value. The agents that use it will fail until it "
                + "is fixed."), texts(sent));
    }

    @Test
    void aLocalProviderAnsweringA200ThatIsNotJsonCountsAsAFailedCheck() {
        var provider = localProvider();
        customAgent("dep-health-html", provider, false);
        var json = new boolean[] {true};
        var http = client(chain -> reply(chain, 200, json[0] ? "{\"data\":[]}" : "<html>"));

        var sent = sent(() -> HttpFactories.callWith(http, () -> {
            check("provider-" + provider);
            json[0] = false;
            check("provider-" + provider);
            check("provider-" + provider);
            return null;
        }));

        assertEquals(List.of("JClaw alert: local provider '" + provider + "' stopped working: http://127.0.0.1:1/v1/models "
                + "returned an unusable body: Not a JSON Object: \"<html>\". The agents that use it will fail until it "
                + "is fixed."), texts(sent));
    }

    @Test
    void aLocalProviderWhoseBreakerIsOpenIsLeftToTheBreaker() throws Exception {
        var provider = localProvider();
        customAgent("dep-health-breaker", provider, false);
        sent(() -> HttpFactories.callWith(client(chain -> reply(chain, 200, "{\"data\":[]}")), () -> {
            check("provider-" + provider);
            return null;
        }));
        breakers.add(LlmResilience.breakerName(provider));
        LlmResilience.breakerFor(provider).trip();
        var requests = new AtomicInteger();
        var refused = client(chain -> {
            requests.incrementAndGet();
            return reply(chain, 503, "down");
        });

        var sent = sent(() -> HttpFactories.callWith(refused, () -> {
            round();
            round();
            return null;
        }));

        assertEquals(List.of(), sent.stream().filter(s -> s.text().contains(provider)).toList());
        assertEquals(0, requests.get());
        assertEquals(DependencyHealth.WORKING, DependencyHealth.state("provider-" + provider));
    }

    @Test
    void anOutageItsBreakerTakesOverIsNotAnnouncedAgainWhenTheBreakerCloses() {
        var provider = localProvider();
        customAgent("dep-health-handover", provider, false);
        var up = new boolean[] {true};
        var http = client(chain -> up[0] ? reply(chain, 200, "{\"data\":[]}") : reply(chain, 503, "down"));
        breakers.add(LlmResilience.breakerName(provider));

        var outage = sent(() -> HttpFactories.callWith(http, () -> {
            check("provider-" + provider);
            up[0] = false;
            check("provider-" + provider);
            check("provider-" + provider);
            return null;
        }));
        LlmResilience.breakerFor(provider).trip();
        var whileOpen = sent(() -> HttpFactories.callWith(http, () -> {
            round();
            return null;
        }));
        LlmResilience.breakerFor(provider).reset();
        up[0] = true;
        var afterClosing = sent(() -> HttpFactories.callWith(http, () -> {
            check("provider-" + provider);
            return null;
        }));

        assertEquals(1, outage.size(), "control: the job announced the outage first: " + outage);
        assertEquals(List.of(), whileOpen);
        assertEquals(List.of(), afterClosing, "the breaker's own recovery message is the only one");
        assertEquals(DependencyHealth.WORKING, DependencyHealth.state("provider-" + provider));
    }

    @Test
    void anOpenBreakerStartsTheCountOfFailuresOver() {
        var provider = localProvider();
        customAgent("dep-health-recount", provider, false);
        var up = new boolean[] {true};
        var http = client(chain -> up[0] ? reply(chain, 200, "{\"data\":[]}") : reply(chain, 503, "down"));
        breakers.add(LlmResilience.breakerName(provider));

        var sent = sent(() -> HttpFactories.callWith(http, () -> {
            check("provider-" + provider);
            up[0] = false;
            check("provider-" + provider);
            LlmResilience.breakerFor(provider).trip();
            round();
            LlmResilience.breakerFor(provider).reset();
            check("provider-" + provider);
            return null;
        }));

        assertEquals(List.of(), sent.stream().filter(s -> s.text().contains(provider)).toList());
        assertEquals(DependencyHealth.WORKING, DependencyHealth.state("provider-" + provider));
    }

    // ----- a probe that throws -----

    @Test
    void aProbeThatThrowsIsNoCheckAndTheRoundGoesOnPastIt() {
        ConfigService.set(TailscaleFunnel.CFG_ENABLED, "true");
        var mode = new String[] {"ok"};
        TailscaleFunnel.setRunnerForTest((command, _) -> {
            if (command.getFirst().equals("which")) return new TailscaleFunnel.ExecResult(0, "/usr/bin/tailscale", "", false);
            return switch (mode[0]) {
                case "ok" -> new TailscaleFunnel.ExecResult(0, "{\"BackendState\":\"Running\"}", "", false);
                case "throw" -> throw new IllegalStateException("tailscale runner broke");
                default -> new TailscaleFunnel.ExecResult(1, "", "failed to connect to local tailscaled", false);
            };
        });
        var provider = localProvider();
        customAgent("dep-health-after-throw", provider, false);
        var requests = new AtomicInteger();
        var http = client(chain -> {
            requests.incrementAndGet();
            return reply(chain, 200, "{\"data\":[]}");
        });

        var throwing = sent(() -> HttpFactories.callWith(http, () -> {
            round();
            mode[0] = "throw";
            round();
            return null;
        }));
        var stateAfterTheThrow = DependencyHealth.state("tailscale");
        var oneFailure = sent(() -> {
            mode[0] = "fail";
            check("tailscale");
        });
        var twoFailures = sent(() -> check("tailscale"));

        assertEquals(List.of(), throwing);
        assertEquals(DependencyHealth.WORKING, stateAfterTheThrow);
        assertEquals(2, requests.get(), "the provider, checked after Tailscale, ran in both rounds");
        assertEquals(List.of(), oneFailure, "the throw did not count as the first failure");
        assertEquals(List.of("JClaw alert: Tailscale stopped working: failed to connect to local tailscaled. Webhooks "
                + "through Tailscale Funnel will fail until it is fixed."), texts(twoFailures));
    }

    // ----- WireGuard's one-minute check -----

    @Test
    void aWireGuardAddressThatFailsTwoChecksInARowIsAnnouncedOnceAndItsReturnOnce() {
        wireGuardOn(WG_URL);
        var answering = new boolean[] {true};
        WireGuardAccess.installTransportForTest(client(chain -> answering[0] ? echoesTheNonce(chain)
                : reply(chain, 502, "bad gateway")));

        var sent = sent(() -> {
            WireGuardAccess.checkNow();
            answering[0] = false;
            WireGuardAccess.checkNow();
            WireGuardAccess.checkNow();
            WireGuardAccess.checkNow();
            answering[0] = true;
            WireGuardAccess.checkNow();
        });

        assertEquals(List.of(wireGuardDown(),
                "JClaw: the WireGuard address " + WG_URL + " works again; webhooks through WireGuard will no longer "
                        + "fail."),
                texts(sent));
    }

    @Test
    void aWireGuardCheckSkippedByJclawsOwnLimitIsNeitherAFailureNorAGoodCheck() {
        wireGuardOn(WG_URL);
        var answering = new boolean[] {true};
        WireGuardAccess.installTransportForTest(client(chain -> answering[0] ? echoesTheNonce(chain)
                : reply(chain, 502, "bad gateway")));

        var held = new ArrayList<String>();
        var skipped = new WireGuardAccess.Check[1];
        var beforeTheSecondFailure = sent(() -> {
            WireGuardAccess.checkNow();
            answering[0] = false;
            WireGuardAccess.checkNow();
            for (int i = 0; i < WireGuardAccess.MAX_PENDING_NONCES; i++) held.add(WireGuardAccess.mintNonce());
            skipped[0] = WireGuardAccess.checkNow();
        });
        held.forEach(WireGuardAccess::consumeNonce);
        var atTheSecondFailure = sent(WireGuardAccess::checkNow);

        assertEquals("Too many checks are running at once. JClaw checks again in a minute.", skipped[0].reason(),
                "control: the limit skipped that check");
        assertEquals(List.of(), beforeTheSecondFailure, "a skipped check is no failure");
        assertEquals(List.of(wireGuardDown()), texts(atTheSecondFailure), "nor a good check");
    }

    @Test
    void aNewWireGuardAddressThatDoesNotAnswerYetSendsNothing() {
        wireGuardOn(WG_URL);
        var answering = new boolean[] {true};
        WireGuardAccess.installTransportForTest(client(chain -> answering[0] ? echoesTheNonce(chain)
                : reply(chain, 502, "bad gateway")));

        var sent = sent(() -> {
            WireGuardAccess.checkNow();
            ConfigService.set(WireGuardAccess.CFG_PUBLIC_BASE_URL, WG_OTHER_URL);
            answering[0] = false;
            WireGuardAccess.checkNow();
            WireGuardAccess.checkNow();
            WireGuardAccess.checkNow();
        });

        assertEquals(List.of(), sent);
        assertNull(DependencyHealth.state(DependencyHealth.WIREGUARD));
    }

    @Test
    void aNewWireGuardAddressAfterARestartDoesNotTakeOverTheOldOnesState() {
        wireGuardOn(WG_URL);
        var answering = new boolean[] {true};
        WireGuardAccess.installTransportForTest(client(chain -> answering[0] ? echoesTheNonce(chain)
                : reply(chain, 502, "bad gateway")));
        sent(WireGuardAccess::checkNow);
        DependencyHealth.resetForTest();
        ConfigService.set(WireGuardAccess.CFG_PUBLIC_BASE_URL, WG_OTHER_URL);
        answering[0] = false;

        var sent = sent(() -> {
            WireGuardAccess.checkNow();
            WireGuardAccess.checkNow();
            WireGuardAccess.checkNow();
        });

        assertEquals(List.of(), sent);
        assertNull(DependencyHealth.state(DependencyHealth.WIREGUARD));
    }

    @Test
    void theSameWireGuardAddressKeepsItsStateAcrossARestart() {
        wireGuardOn(WG_URL);
        var answering = new boolean[] {true};
        WireGuardAccess.installTransportForTest(client(chain -> answering[0] ? echoesTheNonce(chain)
                : reply(chain, 502, "bad gateway")));
        sent(WireGuardAccess::checkNow);
        DependencyHealth.resetForTest();
        answering[0] = false;

        var sent = sent(() -> {
            WireGuardAccess.checkNow();
            WireGuardAccess.checkNow();
        });

        assertEquals(List.of(wireGuardDown()), texts(sent));
    }

    // ----- helpers -----

    private static String wireGuardDown() {
        return "JClaw alert: the WireGuard address " + WG_URL + " stopped working: The address answered HTTP 502. "
                + "Check that the proxy forwards /api/webhooks/ to this JClaw. Webhooks through WireGuard will fail "
                + "until it is fixed.";
    }

    /** Write {@code name}, a shell script running {@code body}, into the stand-in folder, replacing it atomically. */
    private void program(String name, String body) throws Exception {
        var script = dir.resolve(name);
        var next = dir.resolve(name + ".next");
        Files.writeString(next, "#!/bin/sh\n" + body + "\n");
        Files.setPosixFilePermissions(next, PosixFilePermissions.fromString("rwx------"));
        Files.move(next, script, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private interface Body {
        void run() throws Exception;
    }

    /** The alerts {@code body} sends with a web destination set; no conversation has its id. */
    private static List<OperatorAlerts.Sent> sent(Body body) {
        ConfigService.set(OperatorAlerts.KEY, "web:" + Long.MAX_VALUE);
        try {
            return OperatorAlerts.captureSentForTest(() -> {
                try {
                    body.run();
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
        } finally {
            ConfigService.delete(OperatorAlerts.KEY);
        }
    }

    private static List<String> texts(List<OperatorAlerts.Sent> sent) {
        for (var s : sent) {
            assertEquals(s.text().startsWith("JClaw alert: "), s.carriesOutsideOrAgentText(),
                    "only an outage, which quotes a probe, marks a chat: " + s);
        }
        return sent.stream().map(OperatorAlerts.Sent::text).toList();
    }

    private <T> T withStandIns(Supplier<T> body) {
        return FfmpegProcess.callWithStandInsForTest(
                Map.of("ffmpeg", dir.resolve("ffmpeg"), "ffprobe", dir.resolve("ffprobe")), Map.of(),
                () -> UvProbe.callWithStandInForTest(dir.resolve("uv"),
                        () -> HarnessSandbox.callWithSandboxProgramForTest(dir.resolve("sandbox"), body)));
    }

    /** What the 15-minute job does, every program a stand-in. */
    private void round() {
        withStandIns(() -> {
            DependencyHealth.checkAll();
            return null;
        });
    }

    /** One check of {@code id}, which must be on. */
    private void check(String id) {
        withStandIns(() -> {
            DependencyHealth.run(onCheck(id));
            return null;
        });
    }

    private static DependencyHealth.Check onCheck(String id) {
        return DependencyHealth.onChecks().stream().filter(c -> c.id().equals(id)).findFirst()
                .orElseThrow(() -> new AssertionError(id + " is not on: " + ids()));
    }

    private static String feature(String id) {
        return onCheck(id).feature();
    }

    private static List<String> ids() {
        return DependencyHealth.onChecks().stream().map(DependencyHealth.Check::id).toList();
    }

    /** A provider of this test's own, marked local, at an address nothing listens on. */
    private static String localProvider() {
        var name = "dep-health-llm-" + System.nanoTime();
        ConfigService.set("provider." + name + ".local", "true");
        ConfigService.set("provider." + name + ".baseUrl", "http://127.0.0.1:1/v1/");
        return name;
    }

    /** An enabled agent outside main's line, granted {@code exec} when asked. */
    private static Agent customAgent(String name, String provider, boolean exec) {
        var agent = Tx.run(() -> {
            var a = AgentService.create(name, provider, "model", null, null, false);
            a.enabled = true;
            a.save();
            if (exec) {
                var row = new AgentToolConfig();
                row.agent = a;
                row.toolName = ToolRegistry.EXEC_TOOL;
                row.enabled = true;
                row.save();
            }
            return a;
        });
        ToolRegistry.invalidateDisabledToolsCache(agent);
        return agent;
    }

    private static void wireGuardOn(String url) {
        ConfigService.set(WireGuardAccess.CFG_PUBLIC_BASE_URL, url);
        ConfigService.set(WireGuardAccess.CFG_ENABLED, "true");
    }

    private static Response echoesTheNonce(Interceptor.Chain chain) {
        return reply(chain, 200, chain.request().url().queryParameter("nonce"));
    }

    private static OkHttpClient client(Interceptor stub) {
        return new OkHttpClient.Builder().addInterceptor(stub).callTimeout(Duration.ofSeconds(5)).build();
    }

    private static Response reply(Interceptor.Chain chain, int code, String body) {
        return new Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("stub")
                .body(ResponseBody.create(body == null ? "" : body, null))
                .build();
    }
}
