package services;

import agents.ToolRegistry;
import llm.LlmResilience;
import llm.ProviderLocality;
import llm.routing.RouterPolicy;
import llm.routing.TaskClass;
import memory.JpaMemoryStore;
import memory.MemoryReranker;
import memory.MemoryVectorSettings;
import models.Agent;
import org.jspecify.annotations.Nullable;
import play.db.jpa.JPA;
import services.caption.CaptionRouter;
import services.transcription.FfmpegProbe;
import services.tts.TtsEngine;
import services.video.VideoInterpretationRouter;
import tools.ChromeFinder;
import tools.DiarizeAudioTool;
import tools.HarnessSandbox;
import tools.ShellExecTool;
import tools.SubagentSpawnTool;
import utils.CircuitBreaker;
import utils.CircuitBreakers;
import utils.Strings;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * The programs and services outside the JVM that a feature which is on depends on, checked every 15 minutes by
 * {@link jobs.DependencyHealthJob}, so one that breaks while JClaw is idle reaches the operator before a run fails on
 * it (JF-1053): on 2026-12-14 a Homebrew upgrade broke ffmpeg for six hours and nothing said so.
 *
 * <p>Every check probes afresh, never trusting a cached success, and a probe that has a cache updates it, so the
 * Settings panels and the code reading that cache see the outage too. The state each dependency last reached is kept
 * in {@code alerts.dependency.<id>.state}, so an outage that began while JClaw was stopped is announced after a
 * restart:
 * <ul>
 *   <li>absent: never seen working, so a failure sends nothing and a success stores {@link #WORKING};</li>
 *   <li>{@link #WORKING}: {@link #FAILURES_TO_ANNOUNCE} failed checks in a row announce the outage and store
 *       {@link #DOWN}, while one failure between good checks sends nothing, since a network blip fails one check
 *       (the operator's decision, 2026-12-14);</li>
 *   <li>{@link #DOWN}: the first good check announces the recovery and stores {@link #WORKING}.</li>
 * </ul>
 * The count of failures in a row is held in memory, so it starts over at a restart as at a good check. A dependency
 * whose feature is off is not probed and keeps its state. {@link WireGuardAccess} checks its address every minute and
 * feeds each check here through {@link #recordWireGuard}.
 */
public final class DependencyHealth {

    private DependencyHealth() {}

    public static final String STATE_KEY_PREFIX = "alerts.dependency.";
    public static final String STATE_KEY_SUFFIX = ".state";
    public static final String WORKING = "working";
    public static final String DOWN = "down";
    public static final int FAILURES_TO_ANNOUNCE = 2;
    public static final String WIREGUARD = "wireguard";

    /**
     * One dependency whose feature is on: {@code feature} names what fails without it, as an alert says it, and
     * {@code probe} answers why the dependency failed, or null when it works. {@code breaker} names the circuit breaker
     * guarding the same dependency, whose announced outage stands in for this check's own alerts.
     */
    public record Check(String id, String name, String feature, Supplier<@Nullable String> probe,
                        @Nullable String breaker) {

        public Check(String id, String name, String feature, Supplier<@Nullable String> probe) {
            this(id, name, feature, probe, null);
        }
    }

    public static final String FFMPEG_FEATURE = "video frames, voice notes and audio for models";
    public static final String FFPROBE_FEATURE = "reading video lengths for frame sampling";
    public static final String OCR_FEATURE = "OCR of images and scanned PDFs";
    public static final String FUNNEL_FEATURE = "webhooks through Tailscale Funnel";
    public static final String WIREGUARD_FEATURE = "webhooks through WireGuard";
    public static final String AGENTS_FEATURE = "the agents that use it";
    public static final String TASKS_FEATURE = "tasks pinned to it";
    public static final String ROUTER_FEATURE = "turns the router sends to it";
    public static final String EMBEDDINGS_FEATURE = "memory embeddings";
    public static final String RERANK_FEATURE = "memory reranking";
    public static final String CLASSIFIER_FEATURE = "the router's classifier";
    public static final String VIDEO_FEATURE = "video interpretation";

    private static final String CAPTION_PROVIDER = "caption.provider";
    private static final String SKILLS_PROMOTION_PROVIDER = "skillsPromotion.provider";

    /** What fails without the provider each {@link ProviderModelReferences#SETTINGS} pair names, by its provider key. */
    private static final Map<String, String> SETTING_FEATURES = Map.of(
            SubagentSpawnTool.CFG_SUBAGENT_PROVIDER, "subagents",
            SubagentSpawnTool.ACP_MODEL_PROVIDER_KEY, "coding-agent runs",
            CAPTION_PROVIDER, "image captioning",
            ChromeFinder.PROVIDER_KEY, "finding page elements in Chrome",
            SKILLS_PROMOTION_PROVIDER, "skill promotion",
            DiarizeAudioTool.PROVIDER_KEY, "speaker labels in transcripts");

    /** The WireGuard address {@code alerts.dependency.wireguard.state} belongs to, so a restart keeps the pairing. */
    private static final String WIREGUARD_ADDRESS_KEY = STATE_KEY_PREFIX + WIREGUARD + ".address";
    private static final String PROVIDER_KEY_PREFIX = "provider.";
    private static final String PROVIDER_CHECK_PREFIX = "provider-";
    private static final Map<String, Integer> FAILURES_IN_A_ROW = new ConcurrentHashMap<>();

    /**
     * The job's work: probe each dependency whose feature is on, one after another, and record what each answers. A
     * check that fails past its probe, in recording its answer or sending its alert, is logged and costs no other
     * check.
     */
    public static void checkAll() {
        for (var check : onChecks()) {
            try {
                run(check);
            } catch (RuntimeException e) {
                EventLogger.warn("dependency", "The check of %s did not finish: %s".formatted(check.name(), e),
                        EventLogger.stackTrace(e));
            }
        }
    }

    /**
     * Probe {@code check} and record its answer. A probe that throws is logged and counts as no check. While its
     * breaker's outage was announced, a failure counts toward no alert, and a success ends an outage announced before
     * a restart with the breaker's own message rather than this check's.
     */
    public static void run(Check check) {
        String failure;
        try {
            failure = check.probe().get();
        } catch (RuntimeException e) {
            EventLogger.warn("dependency", "The check of %s did not run: %s".formatted(check.name(), e));
            return;
        }
        var breaker = check.breaker();
        if (breaker != null && OperatorAlerts.outageAnnounced(breaker)) {
            leaveToBreaker(check.id());
            if (failure != null) return;
            record(check.id(), check.name(), check.feature(), null);
            OperatorAlerts.onRecheckWorked(breaker);
            return;
        }
        record(check.id(), check.name(), check.feature(), failure);
    }

    /**
     * Advance {@code id}'s state by one check, {@code failure} null when the dependency works, and send the alert the
     * transition calls for.
     */
    public static synchronized void record(String id, String name, String feature, @Nullable String failure) {
        var stored = ConfigService.get(STATE_KEY_PREFIX + id + STATE_KEY_SUFFIX);
        if (failure == null) {
            FAILURES_IN_A_ROW.remove(id);
            if (WORKING.equals(stored)) return;
            ConfigService.set(STATE_KEY_PREFIX + id + STATE_KEY_SUFFIX, WORKING);
            if (DOWN.equals(stored)) OperatorAlerts.onDependencyChanged(name, feature, null);
            return;
        }
        int inARow = Objects.requireNonNull(FAILURES_IN_A_ROW.merge(id, 1, (a, b) -> Math.min(a + b, FAILURES_TO_ANNOUNCE)));
        if (!WORKING.equals(stored) || inARow < FAILURES_TO_ANNOUNCE) return;
        ConfigService.set(STATE_KEY_PREFIX + id + STATE_KEY_SUFFIX, DOWN);
        OperatorAlerts.onDependencyChanged(name, feature, failure);
    }

    /**
     * One check of the WireGuard address {@code url}. Its state belongs to the address: a check of another one starts
     * from no state, so a new address that does not answer yet sends nothing.
     */
    public static synchronized void recordWireGuard(String url, @Nullable String failure) {
        var known = ConfigService.get(WIREGUARD_ADDRESS_KEY);
        if (!url.equals(known)) {
            if (known != null) forget(WIREGUARD);
            ConfigService.set(WIREGUARD_ADDRESS_KEY, url);
        }
        record(WIREGUARD, "the WireGuard address " + url, WIREGUARD_FEATURE, failure);
    }

    /** Drop {@code id}'s stored state and its failures in a row. */
    public static synchronized void forget(String id) {
        FAILURES_IN_A_ROW.remove(id);
        if (id.equals(WIREGUARD)) ConfigService.delete(WIREGUARD_ADDRESS_KEY);
        ConfigService.delete(STATE_KEY_PREFIX + id + STATE_KEY_SUFFIX);
    }

    /**
     * Hand {@code id}'s outage to its circuit breaker, which announces both ends of it: no count of failures, and a
     * stored {@link #DOWN} becomes {@link #WORKING} unannounced, so the breaker's recovery is not followed by a second.
     */
    private static synchronized void leaveToBreaker(String id) {
        FAILURES_IN_A_ROW.remove(id);
        if (DOWN.equals(ConfigService.get(STATE_KEY_PREFIX + id + STATE_KEY_SUFFIX))) {
            ConfigService.set(STATE_KEY_PREFIX + id + STATE_KEY_SUFFIX, WORKING);
        }
    }

    /** {@link #leaveToBreaker} for local provider {@code provider}'s check, whose breaker's outage outlived a restart. */
    public static void leaveProviderToBreaker(String provider) {
        leaveToBreaker(PROVIDER_CHECK_PREFIX + provider);
    }

    /** {@code id}'s stored state: {@link #WORKING}, {@link #DOWN}, or null when it has never been seen working. */
    public static @Nullable String state(String id) {
        return ConfigService.get(STATE_KEY_PREFIX + id + STATE_KEY_SUFFIX);
    }

    /** Test seam: forget what a restart forgets, the failures in a row. */
    public static synchronized void resetForTest() {
        FAILURES_IN_A_ROW.clear();
    }

    /** The checks of every dependency whose feature is on now, in the order {@link #checkAll} runs them. */
    public static List<Check> onChecks() {
        var checks = new ArrayList<Check>();
        // Video frames, voice notes and audio transcoding have no switch.
        checks.add(new Check("ffmpeg", "ffmpeg", FFMPEG_FEATURE, () -> {
            var r = FfmpegProbe.probe();
            return r.available() ? null : r.reason();
        }));
        checks.add(new Check("ffprobe", "ffprobe", FFPROBE_FEATURE, () -> {
            var r = FfmpegProbe.probeFfprobe();
            return r.available() ? null : r.reason();
        }));
        checks.add(new Check("uv", "uv", joined(sidecarFeatures()), () -> {
            var r = UvProbe.probe();
            return r.available() ? null : r.reason();
        }));
        if ("true".equalsIgnoreCase(ConfigService.get("ocr.tesseract.enabled", "true"))) {
            checks.add(new Check("tesseract", "tesseract", OCR_FEATURE, () -> {
                var r = OcrHealthProbe.refresh();
                return r.available() ? null : Objects.requireNonNullElse(r.reason(), "tesseract is not available");
            }));
        }
        var confined = sandboxFeatures();
        if (!confined.isEmpty()) {
            checks.add(new Check("sandbox", "the OS sandbox", joined(confined), () -> {
                var a = HarnessSandbox.availabilityNow();
                return a.available() ? null : a.reason();
            }));
        }
        if (TailscaleFunnel.isFunnelEnabled()) {
            checks.add(new Check("tailscale", "Tailscale", FUNNEL_FEATURE, () -> {
                var s = TailscaleFunnel.statusNow();
                return s.available() ? null : Objects.requireNonNullElse(s.error(), "Tailscale is not available");
            }));
        }
        checks.addAll(localProviderChecks());
        return checks;
    }

    /** {@code parts} as one feature, "a, b and c". */
    private static String joined(List<String> parts) {
        if (parts.size() == 1) return parts.getFirst();
        return String.join(", ", parts.subList(0, parts.size() - 1)) + " and " + parts.getLast();
    }

    /**
     * What each sidecar in use serves; {@code uv run} starts every one of them. Voice mode starts the speech-to-text
     * sidecar whatever {@code transcription.provider} says, and has no switch.
     */
    private static List<String> sidecarFeatures() {
        var out = new ArrayList<String>();
        out.add("voice mode");
        if ("whisper-local".equals(ConfigService.get("transcription.provider"))) {
            out.add("local transcription");
        }
        if (DiarizeAudioTool.PROVIDER_LOCAL.equals(ConfigService.get(DiarizeAudioTool.PROVIDER_KEY))) {
            out.add("local diarization");
        }
        if (TtsEngine.fromConfigOrDefault(ConfigService.get("tts.engine")) == TtsEngine.SIDECAR) {
            out.add("sidecar text to speech");
        }
        if ("flux-local".equals(ConfigService.get("imagegen.provider"))) {
            out.add("local image generation");
        }
        var video = ConfigService.get("videogen.provider");
        if ("ltx-local".equals(video) || "wan-local".equals(video)) {
            out.add("local video generation");
        }
        if (ConfigService.getBoolean(FetchSidecarManager.CFG_ENABLED, true)) {
            out.add("browser-impersonating fetches");
        }
        if (ConfigService.getBoolean(StealthSidecarManager.CFG_ENABLED, true)) {
            out.add("stealth page renders");
        }
        return out;
    }

    /**
     * What the OS sandbox confines now: a run either key confines, any agent's {@code exec}, main's included, which
     * runs under the key, the fence or the custom-agent sandbox ({@link ShellExecTool#confinement}), and every coding
     * run once a harness command is set, which {@code subagent.acp.sandbox} confines or the coding-run fence holds
     * (JF-1241). Each is refused when the sandbox cannot start.
     */
    private static List<String> sandboxFeatures() {
        var out = new ArrayList<String>();
        if (HarnessSandbox.scope(HarnessSandbox.SHELL_SANDBOX_KEY) != HarnessSandbox.Scope.OFF
                || Boolean.TRUE.equals(Tx.run(DependencyHealth::anAgentHasExec))) {
            out.add("agents' shell commands");
        }
        if (HarnessSandbox.scope(HarnessSandbox.ACP_SANDBOX_KEY) != HarnessSandbox.Scope.OFF
                || !ConfigService.get(SubagentSpawnTool.ACP_COMMAND_KEY, "").isBlank()) {
            out.add("coding runs");
        }
        return out;
    }

    private static boolean anAgentHasExec() {
        for (var agent : enabledAgents()) {
            if (!ToolRegistry.loadDisabledTools(agent).contains(ToolRegistry.EXEC_TOOL)) return true;
        }
        return false;
    }

    private static List<Agent> enabledAgents() {
        return JPA.em().createQuery("SELECT a FROM Agent a WHERE a.enabled = true ORDER BY a.id", Agent.class)
                .getResultList();
    }

    /**
     * A check for each provider the operator marked local that something in use calls: an enabled agent's model slot,
     * a live task's pin, the router's model lists, memory embeddings or reranking, the router's classifier, a
     * {@link ProviderModelReferences#SETTINGS} pair, or video interpretation. One whose breaker is not closed is left
     * out: the breaker announces that outage itself.
     */
    private static List<Check> localProviderChecks() {
        var uses = new LinkedHashMap<String, List<String>>();
        for (var provider : Tx.run(DependencyHealth::agentProviders)) use(uses, provider, AGENTS_FEATURE);
        for (var provider : Tx.run(DependencyHealth::taskProviders)) use(uses, provider, TASKS_FEATURE);
        var policy = RouterPolicy.load();
        if (policy.available()) {
            for (var taskClass : TaskClass.values()) {
                for (var candidate : policy.classes().getOrDefault(taskClass, List.of())) {
                    use(uses, candidate.provider(), ROUTER_FEATURE);
                }
            }
        }
        if (MemoryVectorSettings.enabled()) {
            var embedder = JpaMemoryStore.embeddingProviderFor(MemoryVectorSettings.provider());
            if (embedder != null) use(uses, embedder.config().name(), EMBEDDINGS_FEATURE);
            // Reranking runs only on the vector path. Not MemoryReranker.active(), which a test's override turns on.
            if (ConfigService.getBoolean(MemoryReranker.KEY_ENABLED, false)) {
                use(uses, pairProvider(ConfigService.get(MemoryReranker.KEY_PROVIDER),
                        ConfigService.get(MemoryReranker.KEY_MODEL)), RERANK_FEATURE);
            }
        }
        // ModelRouter.route never classifies while the router is unavailable.
        if (policy.available()) {
            use(uses, pairProvider(ConfigService.get(RouterPolicy.CLASSIFIER_PROVIDER),
                    ConfigService.get(RouterPolicy.CLASSIFIER_MODEL)), CLASSIFIER_FEATURE);
        }
        useSettingPairs(uses);
        var video = ConfigService.get("video.provider");
        if (video != null && VideoInterpretationRouter.wireModeFor(video).isPresent()) {
            use(uses, pairProvider(video, ConfigService.get("video.model")), VIDEO_FEATURE);
        }
        var checks = new ArrayList<Check>();
        uses.forEach((name, parts) -> addLocalProviderCheck(checks, name, parts));
        return checks;
    }

    private static void useSettingPairs(Map<String, List<String>> uses) {
        for (var pair : ProviderModelReferences.SETTINGS) {
            var feature = SETTING_FEATURES.get(pair.getKey());
            // DependencyHealthTest fails a pair with no text; leaving it unchecked keeps the rest of the round running.
            if (feature == null) continue;
            var provider = ConfigService.get(pair.getKey());
            if (CAPTION_PROVIDER.equals(pair.getKey()) && (provider == null || !CaptionRouter.dispatches(provider))) {
                continue;
            }
            // With no model of its own, skill promotion runs main's model id on this provider (SkillSanitizer).
            use(uses, SKILLS_PROMOTION_PROVIDER.equals(pair.getKey()) ? nonBlank(provider)
                    : pairProvider(provider, ConfigService.get(pair.getValue())), feature);
        }
    }

    private static void addLocalProviderCheck(List<Check> checks, String name, List<String> parts) {
        if (!ProviderLocality.isLocal(name)) return;
        // ModelRouter skips a provider switched off, so nothing fails on it.
        if ("false".equalsIgnoreCase(ConfigService.get(PROVIDER_KEY_PREFIX + name + ".enabled"))) return;
        var baseUrl = ConfigService.get(PROVIDER_KEY_PREFIX + name + ".baseUrl");
        if (baseUrl == null || baseUrl.isBlank()) return;
        var id = PROVIDER_CHECK_PREFIX + name;
        var breakerName = LlmResilience.breakerName(name);
        var breaker = CircuitBreakers.find(breakerName);
        if (breaker.isPresent() && breaker.orElseThrow().state() != CircuitBreaker.State.CLOSED) {
            leaveToBreaker(id);
            return;
        }
        var url = Strings.trimTrailingSlash(baseUrl.strip());
        // The same decrypted key the LLM clients send; local servers started with --api-key answer 401 without it.
        var apiKey = ConfigService.get(PROVIDER_KEY_PREFIX + name + ".apiKey");
        checks.add(new Check(id, "local provider '" + name + "'", joined(parts), () -> {
            try {
                var r = LocalProviderProbeSupport.probeModels(url, name, apiKey);
                return r.available() ? null : Objects.requireNonNullElse(r.reason(), url + " is not available");
            } catch (RuntimeException e) {
                return "%s probe failed: %s".formatted(url, e.getMessage());
            }
        }, breakerName));
    }

    /** The providers enabled agents name in a model slot of their own; a conversation's pick is not one. */
    private static List<String> agentProviders() {
        var out = new ArrayList<String>();
        for (var agent : enabledAgents()) {
            for (var provider : new String[] {agent.modelProvider, agent.fallbackProvider, agent.compactionProvider,
                    agent.memoryAutocaptureProvider}) {
                if (provider != null && !provider.isBlank() && !out.contains(provider.strip())) out.add(provider.strip());
            }
        }
        return out;
    }

    /** The providers that live tasks pin with both the provider and the model set. */
    private static List<String> taskProviders() {
        var out = new ArrayList<String>();
        var pins = JPA.em().createQuery("SELECT DISTINCT t.modelProvider, t.modelId FROM Task t WHERE t.status IN :live "
                        + "AND t.modelProvider IS NOT NULL AND t.modelId IS NOT NULL "
                        + "ORDER BY t.modelProvider, t.modelId", Object[].class)
                .setParameter("live", ProviderModelReferences.LIVE).getResultList();
        for (var pin : pins) {
            var provider = pairProvider((String) pin[0], (String) pin[1]);
            if (provider != null && !out.contains(provider)) out.add(provider);
        }
        return out;
    }

    /** {@code provider} stripped, or null unless both halves of the pair are set. */
    private static @Nullable String pairProvider(@Nullable String provider, @Nullable String model) {
        return model == null || model.isBlank() ? null : nonBlank(provider);
    }

    private static @Nullable String nonBlank(@Nullable String provider) {
        return provider == null || provider.isBlank() ? null : provider.strip();
    }

    /** Add {@code feature} to what uses {@code provider}, once; a null provider is no use. */
    private static void use(Map<String, List<String>> uses, @Nullable String provider, String feature) {
        if (provider == null) return;
        var features = uses.computeIfAbsent(provider, _ -> new ArrayList<>());
        if (!features.contains(feature)) features.add(feature);
    }
}
