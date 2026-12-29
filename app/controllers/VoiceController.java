package controllers;

import agents.AgentRunner;
import agents.ModelResolver;
import agents.TurnCancellation;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import llm.LlmTypes.ModelInfo;
import llm.ProviderRegistry;
import models.Agent;
import models.ChannelType;
import models.Conversation;
import models.MessageAttachment;
import org.jspecify.annotations.Nullable;
import play.Logger;
import play.db.jpa.NoTransaction;
import play.mvc.Http;
import play.mvc.WebSocketController;
import services.AgentService;
import services.AttachmentService;
import services.ConfigService;
import services.ConversationDeletionCascade;
import services.ConversationQueue;
import services.ConversationService;
import services.Tx;
import services.WorkspaceFiles;
import services.transcription.AsrSidecarClient;
import services.transcription.WhisperTranscriber;
import services.tts.TtsEngine;
import services.tts.TtsException;
import services.tts.TtsRouter;
import services.tts.TtsSidecarManager;
import services.tts.TtsText;
import services.voice.SpeakingFloor;
import services.voice.SpeechEngines;
import services.voice.TextTurnConfirmer;
import services.voice.TurnEndpointer;
import services.voice.VoiceOverlays;
import services.voice.VoiceSession;
import services.voice.VoiceSettings;
import services.voice.VoiceTurnMetrics;
import services.voice.VoiceTurnSpeaker;
import services.voice.VoiceVad;
import services.voice.WaitingBeat;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.ObjIntConsumer;
import java.util.stream.Collectors;

import static controllers.AgentAccess.Level.OPEN;

/**
 * Real-time voice mode WebSocket (JCLAW-791; server-side endpointing JCLAW-799).
 * The browser streams the mic as continuous PCM16 {@code BinaryFrame}s; the
 * server runs the Silero VAD + adaptive-silence endpointer ({@link VoiceSession},
 * JCLAW-797) to detect where each utterance begins and ends. How the finalized
 * utterance becomes a user turn depends on the agent's active model: an
 * audio-capable model receives the raw speech as a native {@code input_audio}
 * attachment (the JCLAW-165 chat pipeline, so tone and non-lexical cues survive),
 * while a text-only model gets a local-ASR transcript. Either way the reply
 * streams back as sentence-chunked TTS audio frames (reusing JCLAW-790), which
 * the client plays gaplessly.
 *
 * <p><b>Barge-in:</b> each turn runs on a virtual thread so the inbound loop
 * keeps running the VAD; when the endpointer detects the user speaking over an
 * in-flight turn, the server stops that turn through its conversation's queue
 * and sends a {@code flush} so the client drops its queued playback immediately.
 * The stop frees the conversation at once, so the new utterance runs as its own
 * turn instead of queueing behind the one it interrupted, and the barged turn's
 * later writes are refused. An utterance that queues behind a turn the overlay did
 * not start is spoken once it runs, as its own turn's reply. The agent's reply
 * once a subagent it yielded on ends, which none of the overlay's utterances asked
 * for, is spoken as a turn of its own: after any utterance the operator is still
 * saying or the overlay is transcribing, answering or speaking, and ahead of one
 * waiting behind it.
 * Every frame carries a monotonic {@code turn} id so the client discards straggler
 * audio from a superseded turn.
 *
 * <p>The cascade keeps the Java agent (tools, memory, orchestration) in the
 * loop. When the model can't hear audio, voice STT deliberately uses the LOCAL
 * ASR for latency — cloud transcription would blow the voice-to-voice budget —
 * so a text-only model needs a local Whisper model provisioned in
 * Settings&nbsp;&gt;&nbsp;Transcription.
 *
 * <p>Protocol — client→server:
 * <ul>
 *   <li>{@code TextFrame  {"type":"init","agentId":N}} — bind the agent + start the pipeline (once)</li>
 *   <li>{@code BinaryFrame <pcm16 bytes>} — a chunk of the continuous 16&nbsp;kHz mono mic stream</li>
 *   <li>{@code TextFrame  {"type":"cancel"}} — client-initiated stop of the in-flight turn</li>
 *   <li>{@code TextFrame  {"type":"bye"}} — graceful close</li>
 * </ul>
 * server→client (JSON frames):
 * {@code {"type":"ready"}}, {@code {"type":"state","value":"capturing|thinking"}} ({@code thinking} again every 30&nbsp;s
 * while an utterance waits behind a turn the overlay did not start, until its reply),
 * {@code {"type":"flush"}} (drop queued playback on barge-in),
 * {@code {"type":"transcript","turn":t,"text":..}}, {@code {"type":"reply","turn":t,"text":..}},
 * {@code {"type":"audio","turn":t,"index":i,"audio":<base64 wav>}},
 * {@code {"type":"turn_complete","turn":t}}, {@code {"type":"error","message":..}}.
 */
public class VoiceController extends WebSocketController {

    /** Overlay "You:" placeholder for the native-audio path — the raw speech went
     *  straight to the model, so there is no Whisper transcript to echo. */
    private static final String VOICE_ATTACHMENT_LABEL = "(voice message)";

    /** Grace given to an in-flight turn to observe its cancel flag before the
     *  session conversation is deleted (JCLAW-864). A canceled turn stops at its
     *  next cooperative checkpoint, well inside this. */
    private static final Duration CANCEL_SETTLE = Duration.ofMillis(250);

    /** Pre-roll windows kept before speech-start so the onset isn't clipped
     *  (~320&nbsp;ms at the 32&nbsp;ms Silero window). */
    private static final int PREROLL_WINDOWS = 10;

    /** Channel identity for a voice session — both the per-turn tag handed to the
     *  streaming runner AND, since JCLAW-862, the conversation's own channel.
     *
     *  <p>Tagging the turn {@code "voice"} makes {@link agents.SystemPromptAssembler}
     *  inject spoken-conversation guidance instead of the web-UI markdown guidance;
     *  otherwise the model reads the transcript as a text chat and denies it can
     *  hear the user. The conversation used to stay {@code "web"}, shared with the
     *  typed chat — it is now created fresh per session on this channel, so voice
     *  history resets each time the operator opens voice mode. */
    private static final String VOICE_CHANNEL = ChannelType.VOICE.value;

    /** Server→client frame tokens, de-duplicated per S1192 — the {@code type}
     *  discriminators and the field keys reused across frames. */
    private static final String TYPE_ERROR = "error";
    private static final String TYPE_TRANSCRIPT = "transcript";
    private static final String KEY_MESSAGE = "message";
    private static final String KEY_AGENT_ID = "agentId";
    private static final Map<String, Object> THINKING = Map.of("type", "state", "value", "thinking");

    /**
     * JCLAW-862 follow-up: {@code @NoTransaction} is load-bearing here, for two
     * reasons discovered when the session conversation went invisible.
     *
     * <p><b>Correctness.</b> Play otherwise wraps this method in a per-request JPA
     * transaction that lives for the whole WebSocket session. The conversation
     * created at init then joined that transaction and stayed uncommitted until
     * the socket closed, so the per-turn threads — which get transactions of their
     * own — could not see it, aborted with "session conversation is gone", and
     * left the client waiting in Thinking forever. Opting out means the
     * {@code Tx.run} at init owns and commits its own transaction, which is what
     * every other DB touch on this path already assumed.
     *
     * <p><b>Resource.</b> The same wrapper pinned a HikariCP connection for the
     * entire conversation — minutes of idle mic time holding a pooled connection.
     * That is exactly what JCLAW-199 opted the SSE endpoints out of; the voice
     * socket is longer-lived than any of them and was never opted out.
     *
     * <p>Safe because every DB access reachable from here already goes through
     * {@code Tx.run}: {@link #resolveAgent}, the per-turn plan,
     * {@link #modelHearsAudioAtInit}, and {@link #discardSessionConversation}.
     */
    @NoTransaction
    @AgentAccess(OPEN)
    public static void socket() {
        // CSWSH defense — a WebSocket handshake is NOT bound by the Same-Origin
        // Policy, so the browser attaches the session cookie even on a cross-site
        // WS. Reject any handshake whose (browser-set, JS-unforgeable) Origin
        // isn't our own host BEFORE touching the session, else a malicious page
        // could drive the agent as the logged-in victim.
        if (!sameOrigin()) {
            disconnect();
            return;
        }
        if (!authenticated()) {
            outbound.sendJson(Map.of("type", TYPE_ERROR, KEY_MESSAGE, "authentication required"));
            disconnect();
            return;
        }
        var username = session.get("username");
        var asr = new AsrSidecarClient();
        var out = outbound;
        var writeLock = new Object();               // serialize frame writes across turn threads
        var current = new AtomicReference<AtomicBoolean>();  // in-flight turn's cancel flag
        var turnSeq = new AtomicInteger();
        var sessionRef = new AtomicReference<VoiceSession>(); // per-connection streaming pipeline
        // JCLAW-864: the session's conversation, so the finally below can discard
        // it however the socket ends — bye, close, or an exception unwinding the
        // inbound loop.
        var overlayRef = new AtomicReference<Overlay>();

        try {
            for (Http.WebSocketEvent event : inbound) {
                try {
                    switch (event) {
                        case Http.TextFrame(var text) -> {
                            var msg = JsonParser.parseString(text).getAsJsonObject();
                            var type = msg.has("type") ? msg.get("type").getAsString() : "";
                            switch (type) {
                                case "init" -> initSession(msg, username, asr, out, writeLock,
                                        current, turnSeq, sessionRef, overlayRef);
                                case "cancel" -> {  // client-initiated stop
                                    var overlay = overlayRef.get();
                                    if (overlay != null) abandonTurn(overlay);
                                }
                                case "bye" -> {
                                    cancelCurrent(current);
                                    return;
                                }
                                default -> { /* ignore unknown control frames */ }
                            }
                        }
                        case Http.BinaryFrame(var bytes) -> {
                            // Continuous PCM16 mic frames; the session runs VAD +
                            // endpointing inline and calls back on turn boundaries.
                            var s = sessionRef.get();
                            if (s == null) {
                                send(out, writeLock, Map.of("type", TYPE_ERROR, KEY_MESSAGE, "send an init frame first"));
                            } else {
                                s.onPcm(bytes, bytes.length);
                            }
                        }
                        case Http.WebSocketClose _ -> {
                            cancelCurrent(current);
                            return;
                        }
                    }
                } catch (RuntimeException e) {  // a bad frame must not drop the socket
                    Logger.warn("voice: frame handling failed: %s", e.getMessage());
                }
            }
        } finally {
            endSession(overlayRef, current, sessionRef);
        }
    }

    private static void endSession(AtomicReference<Overlay> overlayRef, AtomicReference<AtomicBoolean> current,
                                   AtomicReference<VoiceSession> sessionRef) {
        var overlay = overlayRef.getAndSet(null);
        closeOverlay(overlay);
        cancelCurrent(current);
        var s = sessionRef.getAndSet(null);
        if (s != null) s.close();  // release the native VAD
        discardSessionConversation(overlay == null ? null : overlay.binding);
    }

    /**
     * Delete the conversation backing a finished voice session (JCLAW-864).
     *
     * <p>Voice interactions are one-off, so the row is discarded with the dialog
     * rather than left to accumulate — there is no conversation retention job to
     * prune it later.
     *
     * <p>Cancellation is cooperative and checked at specific points, so a turn may
     * still be persisting when the socket closes. The caller trips the cancel flag
     * first; this waits briefly for the turn thread to notice before deleting, which
     * keeps the log clean of errors about a conversation that is being thrown away
     * anyway. The wait is short and bounded — a canceled turn stops at its next
     * checkpoint — and expiring it is not a failure, just a noisier delete.
     *
     * <p>Best-effort by design: a failure here must not propagate out of the socket's
     * finally and mask whatever actually ended the session. The startup sweep in
     * {@link jobs.VoiceConversationSweepJob} is the backstop for anything left behind,
     * including a hard kill that skips this path entirely.
     */
    private static void discardSessionConversation(@Nullable VoiceBinding binding) {
        if (binding == null || binding.conversationId() == null) return;
        try {
            Thread.sleep(CANCEL_SETTLE);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();  // fall through and still delete
        }
        try {
            int n = Tx.run(() -> ConversationDeletionCascade.deleteByIds(List.of(binding.conversationId())));
            if (n > 0) {
                Logger.info("voice: discarded session conversation %d", binding.conversationId());
            }
        } catch (RuntimeException e) {
            Logger.warn("voice: could not discard session conversation %d: %s",
                    binding.conversationId(), e.getMessage());
        }
    }

    /** Bind the agent and stand up the streaming pipeline (Silero VAD + adaptive
     *  endpointing, JCLAW-797) for this connection. Utterances detected server-side
     *  flow one at a time to {@link #runTurn}; the mic stays open so a new utterance
     *  during an in-flight turn is a server-driven barge-in. */
    // MustBeClosed: the VAD is handed to the VoiceSession, which sessionRef publishes to
    // socket()'s finally (a repeated init closes the session it displaces); the local
    // `handedOff` flag closes it on every path that never gets there.
    @SuppressWarnings({"java:S107", "MustBeClosed"}) // S107: per-connection wiring — all captured by the session listener
    private static void initSession(JsonObject msg, String username, AsrSidecarClient asr,
                                    Http.Outbound out, Object writeLock,
                                    AtomicReference<AtomicBoolean> current, AtomicInteger turnSeq,
                                    AtomicReference<VoiceSession> sessionRef,
                                    AtomicReference<Overlay> overlayRef) {
        var agent = resolveAgent(msg);
        if (agent == null) {
            send(out, writeLock, Map.of("type", TYPE_ERROR, KEY_MESSAGE, "unknown or missing agentId"));
            return;
        }
        VoiceVad vad = null;
        boolean handedOff = false; // set once the VoiceSession takes ownership of the VAD
        try {
            vad = new VoiceVad(); // provisions the Silero model on first use
            // Adaptive semantic endpointing (JCLAW-845): a text-heuristic confirmer
            // reads the latest interim transcript (JCLAW-798) and holds the turn open
            // toward maxSilenceMs when the utterance ends mid-clause, so a natural
            // mid-sentence pause isn't cut off. Falls back to fixed baseSilenceMs when
            // there's no transcript (audio-native models) or when disabled via config.
            var latestPartial = new AtomicReference<String>();
            boolean semanticHold = !"false".equalsIgnoreCase(ConfigService.get(VoiceSettings.SEMANTIC_HOLD));
            TurnEndpointer.Confirmer confirmer = semanticHold
                    ? new TextTurnConfirmer(latestPartial::get)
                    : TurnEndpointer.ALWAYS_COMPLETE;
            var endpointer = new TurnEndpointer(
                    ConfigService.getInt(VoiceSettings.SPEECH_START_MS, VoiceSettings.DEFAULT_SPEECH_START_MS),
                    ConfigService.getInt(VoiceSettings.BASE_SILENCE_MS, VoiceSettings.DEFAULT_BASE_SILENCE_MS),
                    ConfigService.getInt(VoiceSettings.MAX_SILENCE_MS, VoiceSettings.DEFAULT_MAX_SILENCE_MS),
                    ConfigService.getInt(VoiceSettings.MIN_UTTERANCE_MS, VoiceSettings.DEFAULT_MIN_UTTERANCE_MS),
                    confirmer);
            var boundAgent = agent;
            // Interim transcripts (JCLAW-798): show partial text as the user
            // speaks. Skipped for audio-capable models (they receive the raw audio,
            // not a transcript) and disableable via config. Single-flight + the
            // session's throttle keep interims from starving the final transcribe.
            // The active model's audio capability decides the input leg (native
            // audio vs local ASR) and whether interim transcripts run — resolve it
            // once. When the model is text-only, warm the local ASR now so the
            // first utterance doesn't eat the worker+model cold start (JCLAW-800).
            // JCLAW-862: one conversation per voice session, created here rather
            // than resolved per turn. create() not findOrCreate() — the latter
            // would hand back the previous session's row and defeat the reset.
            // JCLAW-863: warm the TTS model now, while the operator is still
            // speaking their first sentence. This is the only moment in the voice
            // flow where nothing is waiting on audio — by the time the first turn
            // needs synthesis, a cold load (up to ~52s for Chatterbox) is either
            // done or well underway instead of starting from scratch.
            if (TtsRouter.currentEngine() == TtsEngine.SIDECAR) {
                TtsSidecarManager.prewarmModelAsync();
            }
            var binding = newSessionBinding(boundAgent, username);
            var overlay = openOverlay(binding, out, writeLock, current, turnSeq);
            // A re-init on the same socket replaces the binding; discard the
            // superseded conversation rather than orphaning it.
            var superseded = overlayRef.getAndSet(overlay);
            closeOverlay(superseded);
            discardSessionConversation(superseded == null ? null : superseded.binding);
            boolean modelHearsAudio = modelHearsAudioAtInit(binding);
            if (!modelHearsAudio) prewarmAsr(asr);
            boolean partialsOff = "false".equalsIgnoreCase(ConfigService.get(VoiceSettings.PARTIALS_ENABLED))
                    || modelHearsAudio;
            var interimBusy = new AtomicBoolean(false);
            VoiceSession.Partial partialSink = partialsOff ? null : wav -> {
                if (!interimBusy.compareAndSet(false, true)) return; // one interim at a time
                Thread.ofVirtual().name("voice-partial").start(() -> {
                    try {
                        var text = transcribe(asr, wav);
                        if (!text.isBlank()) {
                            latestPartial.set(text); // feed the semantic-hold confirmer (JCLAW-845)
                            send(out, writeLock, Map.of("type", TYPE_TRANSCRIPT, "text", text, "partial", true));
                        }
                    } catch (RuntimeException e) {
                        Logger.debug("voice: interim transcript failed: %s", e.getMessage());
                    } finally {
                        interimBusy.set(false);
                    }
                });
            };
            var voice = new VoiceSession(vad, endpointer, PREROLL_WINDOWS,
                    listenerFor(overlay, asr, latestPartial, VoiceController::startTurnThread), partialSink,
                    ConfigService.getInt(VoiceSettings.PARTIALS_INTERVAL_MS,
                            VoiceSettings.DEFAULT_PARTIALS_INTERVAL_MS));
            handedOff = true; // the session now owns the VAD; socket()'s finally closes it
            var displaced = sessionRef.getAndSet(voice);
            if (displaced != null) displaced.close(); // a repeated init frame must not leak the first VAD
            send(out, writeLock, Map.of("type", "ready", KEY_AGENT_ID, agent.id));
        } catch (RuntimeException e) {
            Logger.warn("voice: failed to start session: %s", e.getMessage());
            send(out, writeLock, Map.of("type", TYPE_ERROR,
                    KEY_MESSAGE, "voice engine unavailable: " + e.getMessage()));
        } finally {
            // The VAD was provisioned but wiring threw before a live session took
            // ownership → close the native Silero model so it can't leak. socket()'s
            // finally only closes a session it can reach via sessionRef.
            if (vad != null && !handedOff) vad.close();
        }
    }

    /**
     * What {@code overlay}'s session does at each turn boundary its endpointer finds: the operator's speech start holds
     * the overlay's floor and barges in, the utterance it becomes hands that place to the turn {@code startTurn} runs,
     * and a speech too short to be an utterance gives it back.
     */
    private static VoiceSession.Listener listenerFor(Overlay overlay, AsrSidecarClient asr,
                                                     AtomicReference<String> latestPartial,
                                                     ObjIntConsumer<Runnable> startTurn) {
        return new VoiceSession.Listener() {
            @Override
            public void onSpeechStart() {
                // Fresh utterance: drop any stale partial so the confirmer decides
                // this turn's endpoint on this turn's transcript, not the last one's.
                latestPartial.set(null);
                startCapture(overlay);
            }

            @Override
            public void onUtterance(byte[] wav) {
                cancelCurrent(overlay.current);
                var cancel = new AtomicBoolean(false);
                overlay.current.set(cancel);
                int turnId = overlay.turnSeq.incrementAndGet();
                var place = overlay.takeCapture();
                boolean handedOver = false;
                try {
                    // Outbound.send throws on a socket closed past send's isOpen check; no turn closes the place then.
                    send(overlay.out, overlay.lock, THINKING);
                    startTurn.accept(() -> runTurn(overlay, place, asr, wav, cancel, turnId), turnId);
                    handedOver = true;
                } finally {
                    if (!handedOver) place.close();
                }
            }

            @Override
            public void onSpeechDiscarded() {
                discardCapture(overlay);
            }
        };
    }

    private static void startTurnThread(Runnable turn, int turnId) {
        Thread.ofVirtual().name("voice-turn-" + turnId).start(turn);
    }

    /**
     * The operator started speaking: hold the overlay's floor for the utterance this speech becomes, so no reply none of
     * its utterances asked for starts over them, and barge in on one already playing.
     */
    private static void startCapture(Overlay overlay) {
        overlay.holdForCapture(); // ahead of the barge-in, so a reply reaching the floor meanwhile waits too
        bargeIn(overlay);
        send(overlay.out, overlay.lock, Map.of("type", "state", "value", "capturing"));
    }

    /** Give back the floor the capture under way held: its speech was too short to be an utterance, or the overlay closed. */
    private static void discardCapture(Overlay overlay) {
        var place = overlay.capture.getAndSet(null);
        if (place != null) place.close();
    }

    /** Server-side barge-in: {@link #abandonTurn(Overlay) abandon} what the overlay has in flight and flush its playback. */
    private static void bargeIn(Overlay overlay) {
        if (abandonTurn(overlay)) send(overlay.out, overlay.lock, Map.of("type", "flush"));
    }

    /**
     * {@link #abandonTurn(AtomicReference, Long) Abandon} the overlay's in-flight turn, and cut short a reply none of
     * its utterances asked for that it speaks or may still be playing. That reply's turn is only sending it, so a
     * cancel ends the speech and the turn then releases its conversation by itself; stopped through the queue, it
     * would drop what waits there, another subagent's completion included.
     *
     * @return whether the overlay had a turn in flight or such a reply playing
     */
    private static boolean abandonTurn(Overlay overlay) {
        // Cleared before the cancel, as the turn is: Overlay.speak ends a reply still unasked with its own frames.
        var speech = overlay.unasked.getAndSet(null);
        boolean turn = abandonTurn(overlay.current, overlay.binding.conversationId());
        if (speech != null) TurnCancellation.cancel(speech);
        return turn || speech != null;
    }

    /**
     * Cancel the overlay's in-flight turn and, while it still owns its conversation, stop it through the queue as the
     * operator's Stop does, so the conversation is free for the next utterance at once (JF-222). A cancel alone frees
     * it only once the turn has wound down, and an utterance arriving before then would queue behind it. Voice's stop
     * also drops any utterance still waiting: the newest replaces it. A turn the overlay did not start, such as a
     * subagent's completion, is not stopped, but the overlay's utterance waiting behind it is dropped (JF-702).
     *
     * @return whether the overlay had a turn in flight
     */
    private static boolean abandonTurn(AtomicReference<AtomicBoolean> current, Long conversationId) {
        // Cleared before the cancel: VoiceTurnSpeaker.endOnStop ends a turn that is still current with its own frames.
        var turn = current.getAndSet(null);
        if (turn == null) return false;
        // The drop first: an utterance leaves the queue only to run as the owner, where ownerTurnOf then finds it.
        if (!ConversationQueue.dropWaiting(conversationId, turn)) {
            var owner = ConversationQueue.ownerTurnOf(conversationId, turn);
            if (owner != null) ConversationQueue.stopOperatorTurn(conversationId, VOICE_CHANNEL, false, owner);
        }
        TurnCancellation.cancel(turn);
        return true;
    }

    /** Open an overlay on {@code binding}'s conversation, where a reply none of its utterances asked for is spoken. */
    private static Overlay openOverlay(VoiceBinding binding, Http.Outbound out, Object lock,
                                       AtomicReference<AtomicBoolean> current, AtomicInteger turnSeq) {
        var overlay = new Overlay(binding, out, lock, current, turnSeq,
                SpeechEngines.ttsOrStub(TtsRouter::synthesizeForVoice));
        VoiceOverlays.open(binding.conversationId(), overlay);
        return overlay;
    }

    /**
     * Withdraw {@code overlay} from its conversation, cut short the unasked reply it speaks, if any, and give back the
     * floor a capture under way held, so a reply waiting on it ends unspoken.
     */
    private static void closeOverlay(@Nullable Overlay overlay) {
        if (overlay == null) return;
        overlay.closed = true;
        VoiceOverlays.close(overlay.binding.conversationId(), overlay);
        var speech = overlay.unasked.getAndSet(null);
        if (speech != null) TurnCancellation.cancel(speech);
        discardCapture(overlay);
    }

    /** Trip the in-flight turn's cancel flag (if any) and clear the slot. */
    private static void cancelCurrent(AtomicReference<AtomicBoolean> current) {
        var prev = current.getAndSet(null);
        if (prev != null) TurnCancellation.cancel(prev);
    }

    /** Serialize outbound writes so two overlapping turn threads (a canceled one
     *  winding down + its successor) never interleave a partial frame. */
    private static void send(Http.Outbound out, Object lock, Map<String, Object> frame) {
        synchronized (lock) {
            if (out.isOpen()) out.sendJson(frame);
        }
    }

    /** One voice turn: STT → agent → sentence-chunked streaming TTS. Bails at each
     *  step if superseded (barge-in), and never emits {@code turn_complete} for a
     *  canceled turn; an operator stop's {@link VoiceTurnSpeaker#endOnStop} sends it instead.
     *  {@code floor} is the turn's place on the overlay's floor, held since its speech started; the turn closes it. */
    private static void runTurn(Overlay overlay, SpeakingFloor.Turn floor, AsrSidecarClient asr, byte[] wav,
                                AtomicBoolean cancel, int turnId) {
        var binding = overlay.binding;
        var agent = binding.agent();
        var username = binding.username();
        var out = overlay.out;
        var lock = overlay.lock;
        var sink = sinkFor(out, lock);
        var engines = SpeechEngines.orStubs(
                new SpeechEngines(utterance -> transcribe(asr, utterance), TtsRouter::synthesizeForVoice));
        // The floor first: closed even if endOnStop throws, and only once a stop yet to send its frames holds a place.
        try (floor; var _ = VoiceTurnSpeaker.endOnStop(overlay.floor, overlay.current, cancel, turnId, sink)) {
            long t0 = System.nanoTime(); // ≈ endpoint: the utterance is now in hand
            // Per-stage voice latency (JCLAW-800): STT, first-chunk TTS synth, and the
            // two voice-to-voice numbers, recorded under channel "voice" alongside the
            // LLM segments the streaming trace already emits on that channel.
            var metrics = new VoiceTurnMetrics(agent.id == null ? null : agent.id.toString(), t0);
            int maxRunOn = ConfigService.getInt(VoiceSettings.MAX_RUN_ON_CHARS, VoiceSettings.DEFAULT_MAX_RUN_ON_CHARS);
            // One transaction resolves the session conversation (JCLAW-862, created at init)
            // AND whether the active model hears audio natively — both walk agent/conversation.
            // Audio capability is resolved per turn so a mid-session model switch takes effect
            // on the next utterance.
            var plan = Tx.run(() -> {
                var conv = ConversationService.findById(binding.conversationId());
                if (conv == null) return null;  // deleted mid-session
                return new TurnPlan(conv.id, modelHearsAudio(agent, conv));
            });
            if (plan == null) {
                Logger.warn("voice: turn %d aborted — session conversation %d is gone",
                        turnId, binding.conversationId());
                return;
            }
            if (cancel.get()) return;

            var input = resolveInput(agent, engines.stt(), wav, plan.nativeAudio(), cancel, turnId, sink);
            if (input.isEmpty()) return; // canceled, or nothing was said
            overlay.heard.set(new Heard(cancel, input.orElseThrow().heard()));

            long inputMs = (System.nanoTime() - t0) / 1_000_000L; // STT / attachment staging
            metrics.sttDone();

            // Agent turn through the STREAMING runner with the barge-in cancel flag (an
            // interruption stops GENERATION, not just audio); the reply is sentence-chunked
            // AS IT STREAMS — the callback buffers tokens and queues each complete sentence
            // while the consumer below synthesizes them — so audio starts on the first
            // sentence instead of after the whole reply.
            var sentences = new LinkedBlockingQueue<String>();
            var answered = new AtomicBoolean();
            // An utterance queued behind a turn the overlay did not start, such as a subagent's completion, is answered
            // here once it runs: no channel carries a voice reply (JF-702).
            var waiter = new ConversationQueue.Waiter(cancel, reply -> {
                answered.set(true);
                floor.claim();
                offerReply(reply, sentences, maxRunOn);
            }, () -> sentences.offer(VoiceTurnSpeaker.END_OF_TURN), floor::release);
            AgentRunner.runStreamingWithWaiter(agent, plan.conversationId(), VOICE_CHANNEL, username,
                    input.orElseThrow().userMessage(), sentenceChunking(sentences, maxRunOn, waiter),
                    System.nanoTime(), input.orElseThrow().attachments(), waiter);

            // Consumer: speak each sentence as it arrives. The loop and its
            // degradation rules live in VoiceTurnSpeaker (JCLAW-869), where they are
            // reachable by a test — they encode four separate bug fixes.
            var speaker = new VoiceTurnSpeaker(sink, turnId, cancel, engines.tts());
            boolean ended;
            // A queued utterance has no stream whose cancel would wake the speaker, and sends the overlay no frame
            // until its reply, so it beats to keep the overlay's stall watchdog from canceling it. Not while a reply
            // it did not ask for plays: that reply's frames feed the watchdog, and a beat among them would put the
            // overlay back to thinking under its audio.
            try (var _ = TurnCancellation.register(cancel, () -> sentences.offer(VoiceTurnSpeaker.END_OF_TURN));
                 var _ = WaitingBeat.every(lock, () -> waiter.queued() && !answered.get() && !cancel.get()
                                 && !overlay.floor.heldAlone(), () -> send(out, lock, THINKING))) {
                ended = speaker.speakAll(sentences, synthMs -> {
                    // First audio out — the voice-to-voice metric that matters most.
                    metrics.ttsSynth(synthMs);
                    // Queued, its wait behind another turn would read as voice-to-voice latency.
                    if (!waiter.queued()) metrics.firstAudioSent();
                    Logger.info("voice: turn %d — stt %dms, first audio %dms after endpoint",
                            turnId, inputMs, (System.nanoTime() - t0) / 1_000_000L);
                });
            }
            if (ended && !cancel.get()) {
                sink.send(Map.of("type", "turn_complete", "turn", turnId));
                if (!waiter.queued()) metrics.turnComplete();
                Logger.info("voice: turn %d complete — %dms end-to-end, %d chunk(s)",
                        turnId, (System.nanoTime() - t0) / 1_000_000L, speaker.chunksSent());
            }
        } catch (RuntimeException e) {
            Logger.warn("voice: turn %d failed: %s", turnId, e.getMessage());
            if (!cancel.get()) {
                sink.send(Map.of("type", TYPE_ERROR, "turn", turnId, KEY_MESSAGE,
                        Objects.toString(e.getMessage())));
            }
        }
    }

    /** What the agent is asked with, once the input leg has run, and the transcript frame that announced it. */
    private record TurnInput(String userMessage, List<AttachmentService.Input> attachments,
                             Map<String, Object> heard) {}

    /**
     * Run the input leg and emit the transcript frame.
     *
     * <p>An audio-capable model receives the raw speech as a native audio attachment
     * (the chat pipeline transcodes it to {@code input_audio}, falling back to a
     * Whisper transcript only if the provider rejects the format), so tone and
     * non-lexical cues reach the model. A text-only model gets a local-ASR
     * transcript. Either way the reply is text and is spoken via TTS.
     *
     * <p>Empty when the turn is already over: canceled mid-transcription, or nothing
     * intelligible was said — in which case {@code turn_complete} has been sent, since
     * the floor still has to go back to the mic.
     */
    private static Optional<TurnInput> resolveInput(Agent agent, SpeechEngines.Transcriber stt, byte[] wav,
                                                    boolean nativeAudio, AtomicBoolean cancel,
                                                    int turnId, VoiceTurnSpeaker.Sink sink) {
        // Staged before the frame goes out: a staging failure should abort the
        // turn rather than announce an utterance that never reached the model.
        var staged = nativeAudio ? stageVoiceAudio(agent, wav) : null;
        if (staged != null) {
            var heard = Map.<String, Object>of("type", TYPE_TRANSCRIPT, "turn", turnId, "text", VOICE_ATTACHMENT_LABEL);
            sink.send(heard);
            return Optional.of(new TurnInput("", List.of(staged), heard));
        }
        var transcript = stt.transcribe(wav);
        if (cancel.get()) return Optional.empty();
        var heard = Map.<String, Object>of("type", TYPE_TRANSCRIPT, "turn", turnId, "text", transcript);
        sink.send(heard);
        if (transcript.isBlank()) {
            sink.send(Map.of("type", "turn_complete", "turn", turnId));
            return Optional.empty();
        }
        return Optional.of(new TurnInput(transcript, List.of(), heard));
    }

    /**
     * Streaming callbacks that sentence-chunk the reply as it arrives, so audio can
     * start on the first sentence instead of after the whole reply.
     *
     * <p>Every terminal callback — completion, error, cancellation — queues
     * {@code END_OF_TURN}. A consumer blocked on the queue would otherwise wait out
     * its whole timeout on any path that is not a clean finish. The completion of an
     * utterance that queued is the exception: its reply comes through {@code waiter}, so
     * it queues {@link VoiceTurnSpeaker#QUEUED} and the speaker waits for that reply.
     */
    private static AgentRunner.StreamingCallbacks sentenceChunking(Queue<String> sentences, int maxRunOn,
                                                                   ConversationQueue.Waiter waiter) {
        var pending = new StringBuilder();
        return new AgentRunner.StreamingCallbacks(
                _ -> { },
                token -> {
                    synchronized (pending) {
                        pending.append(token);
                        drainSentences(pending, sentences, maxRunOn);
                    }
                },
                _ -> { }, _ -> { }, _ -> { },
                _ -> {
                    if (waiter.queued()) {
                        sentences.offer(VoiceTurnSpeaker.QUEUED);
                        return;
                    }
                    synchronized (pending) {
                        flushTail(pending, sentences);
                    }
                    sentences.offer(VoiceTurnSpeaker.END_OF_TURN);
                },
                _ -> sentences.offer(VoiceTurnSpeaker.END_OF_TURN),
                () -> sentences.offer(VoiceTurnSpeaker.END_OF_TURN));
    }

    /** Queue a reply that arrived whole, sentence by sentence as a streamed one is. */
    private static void offerReply(String reply, Queue<String> sentences, int maxRunOn) {
        var buf = new StringBuilder(reply);
        drainSentences(buf, sentences, maxRunOn);
        flushTail(buf, sentences);
    }

    /** Queue what is left of the reply once it is over, though it ends on no sentence mark. */
    private static void flushTail(StringBuilder buf, Queue<String> sentences) {
        var tail = buf.toString().strip();
        if (!tail.isEmpty()) sentences.offer(tail);
        buf.setLength(0);
    }

    /** Adapt the voice socket to the speaker's sink: same write lock, same
     *  closed-socket check every other frame on this connection goes through. */
    private static VoiceTurnSpeaker.Sink sinkFor(Http.Outbound out, Object lock) {
        return new VoiceTurnSpeaker.Sink() {
            @Override public boolean isOpen() {
                return out.isOpen();
            }

            @Override public void send(Map<String, Object> frame) {
                VoiceController.send(out, lock, frame);
            }
        };
    }

    /** Move complete sentences from the streaming token buffer into the queue,
     *  leaving the incomplete tail. Hard-flushes an over-long run-on (e.g. a
     *  markdown table with no sentence marks) so audio still starts promptly. */
    private static void drainSentences(StringBuilder buf, Queue<String> out, int maxRunOn) {
        while (true) {
            var s = buf.toString();
            int idx = sentenceEnd(s);
            if (idx < 0) {
                if (flushRunOn(buf, out, s, maxRunOn)) continue;   // run-on guard
                return;
            }
            var sentence = s.substring(0, idx).strip();
            if (!sentence.isEmpty()) out.offer(sentence);
            buf.delete(0, idx);
        }
    }

    /** Flush an over-long run-on (no sentence mark) as one piece so audio starts
     *  promptly; returns true if it cut (keep draining), false if nothing to do. */
    private static boolean flushRunOn(StringBuilder buf, Queue<String> out, String s, int maxRunOn) {
        if (s.length() <= maxRunOn) return false;
        int cut = s.lastIndexOf(' ', maxRunOn);
        if (cut <= 0) cut = maxRunOn;
        var piece = s.substring(0, cut).strip();
        if (!piece.isEmpty()) out.offer(piece);
        buf.delete(0, cut);
        return true;
    }

    /** Index just past a sentence-ending mark ({@code . ! ? …}) followed by
     *  whitespace, or -1 if the buffer holds no complete sentence yet. */
    private static int sentenceEnd(String s) {
        for (int i = 0; i < s.length() - 1; i++) {
            char c = s.charAt(i);
            if ((c == '.' || c == '!' || c == '?' || c == '…') && Character.isWhitespace(s.charAt(i + 1))) {
                return i + 1;
            }
        }
        return -1;
    }

    /** CSWSH guard: the handshake's browser-set {@code Origin} must match our own
     *  host. A cross-site page can open a cookie-bearing WS, but the browser sets
     *  {@code Origin} to that page's origin and JS cannot override it — so an
     *  Origin that isn't our host (or is missing, i.e. a non-browser client) is
     *  rejected. Compared against {@code request.host} so it follows the deployed
     *  host without extra config. */
    private static boolean sameOrigin() {
        var header = request.headers.get("origin");
        return originMatchesHost(header == null ? null : header.value(), request.host);
    }

    /** Pure Origin-vs-host comparison, extracted for unit testing. The browser
     *  sets the handshake Origin and JS cannot override it, so an Origin whose
     *  authority doesn't equal our host — or is missing/malformed — is rejected. */
    public static boolean originMatchesHost(@Nullable String origin, String host) {
        if (origin == null || origin.isBlank() || host == null || host.isBlank()) return false;
        try {
            var authority = URI.create(origin.trim()).getAuthority();
            return authority != null && authority.equalsIgnoreCase(host);
        } catch (RuntimeException _) {  // malformed Origin — treat as hostile
            return false;
        }
    }

    /** Session-cookie auth, mirroring {@link AuthCheck}'s session path (WS
     *  handshakes carry the cookie but no Bearer header): the signed session bit
     *  plus a DB cross-check so a cookie minted before a password reset can't
     *  pass. */
    private static boolean authenticated() {
        // JCLAW-1121: the shared classifier, not the bare flag — a cookie from a superseded
        // credential generation must not open a socket either. JCLAW-1031 replaces this whole
        // hand-rolled helper with an @With(AuthCheck.class) mount.
        if (OperatorSession.rejection(session) != null) return false;
        return ApiAuthController.passwordSet();
    }

    private static @Nullable Agent resolveAgent(JsonObject msg) {
        if (!msg.has(KEY_AGENT_ID) || msg.get(KEY_AGENT_ID).isJsonNull()) return null;
        var agentId = msg.get(KEY_AGENT_ID).getAsLong();
        return Tx.run(() -> AgentService.findById(agentId));
    }

    /**
     * Per-session binding: the agent, the operator, and the conversation created
     * for <em>this</em> voice session (JCLAW-862).
     *
     * <p>Voice used to resolve {@code findOrCreate(agent, "web", username)} on
     * every turn, so it had no conversation of its own — it joined the text
     * chat's. History therefore survived closing and reopening the voice UI, and
     * the two surfaces shared one context. Creating a conversation once per
     * session resets the history simply by existing: nothing is deleted, and the
     * operator's typed chat is untouched.
     *
     * <p>Also collapses what were three separate {@code runTurn} parameters, so
     * threading the conversation through doesn't push that signature to nine.
     */
    private record VoiceBinding(Agent agent, String username, Long conversationId) {}

    /**
     * One open overlay: the socket, its session's conversation and its turns. It speaks the agent's reply once a
     * subagent it yielded on ends, which none of its utterances asked for, as a turn of its own (JF-704): no channel
     * carries a voice reply.
     */
    private static final class Overlay implements VoiceOverlays.Speaker {
        final VoiceBinding binding;
        final Http.Outbound out;
        final Object lock;
        /** The in-flight utterance's cancel flag. */
        final AtomicReference<AtomicBoolean> current;
        final AtomicInteger turnSeq;
        final SpeakingFloor floor = new SpeakingFloor();
        /** The transcript frame of the utterance heard last, which gives the overlay that utterance's turn id. */
        final AtomicReference<Heard> heard = new AtomicReference<>();
        /**
         * The flag of the turn whose unasked reply the overlay speaks, kept once it is spoken until a barge-in, cancel
         * or close takes it: the overlay plays a reply on past its last frame, and a barge-in then must still flush it.
         */
        final AtomicReference<AtomicBoolean> unasked = new AtomicReference<>();
        /** The place on the floor the operator's speech holds from its start until it ends as an utterance or not. */
        final AtomicReference<SpeakingFloor.Turn> capture = new AtomicReference<>();
        volatile boolean closed;
        private final VoiceTurnSpeaker.Synthesizer tts;

        Overlay(VoiceBinding binding, Http.Outbound out, Object lock, AtomicReference<AtomicBoolean> current,
                AtomicInteger turnSeq, VoiceTurnSpeaker.Synthesizer tts) {
            this.binding = binding;
            this.out = out;
            this.lock = lock;
            this.current = current;
            this.turnSeq = turnSeq;
            this.tts = tts;
        }

        @SuppressWarnings("MustBeClosed") // closed by discardCapture, or by the turn takeCapture hands it to
        void holdForCapture() {
            var place = floor.turn();
            place.claim();
            var previous = capture.getAndSet(place);
            if (previous != null) previous.close();
        }

        /**
         * The capture's place, held, for the turn its utterance starts to close: handed over rather than claimed anew,
         * so the floor is never free between the speech's end and the turn. A fresh place where no capture holds one.
         */
        @SuppressWarnings("MustBeClosed") // the turn it is returned to closes it
        SpeakingFloor.Turn takeCapture() {
            var place = capture.getAndSet(null);
            if (place == null) {
                place = floor.turn();
                place.claim();
            }
            return place;
        }

        /**
         * Once the operator is not speaking and no turn of the overlay is, speak {@code reply} as the next turn:
         * {@code thinking}, so the overlay plays it as it plays an answer, then the reply's frames and
         * {@code turn_complete}. A reply with nothing to say aloud is no turn and sends nothing, and one whose overlay
         * closed while it waited is spoken nowhere. A barge-in, the overlay's {@code cancel} or its close cuts it
         * short as they do a turn, with no frame of its own; a stop of the turn that wrote it, from Chat, flushes and
         * ends it.
         */
        @Override
        public void speak(String reply, AtomicBoolean turnCancel) {
            var sentences = new LinkedBlockingQueue<String>();
            offerReply(reply, sentences,
                    ConfigService.getInt(VoiceSettings.MAX_RUN_ON_CHARS, VoiceSettings.DEFAULT_MAX_RUN_ON_CHARS));
            // As a turn, it would end with no reply frame, where the overlay takes a turn's id, and leave it thinking.
            if (sentences.stream().allMatch(sentence -> TtsText.toSpeakable(sentence).isBlank())) return;
            sentences.offer(VoiceTurnSpeaker.END_OF_TURN);
            floor.alone(() -> {
                if (closed || turnCancel.get() || !out.isOpen()) return;
                unasked.set(turnCancel);
                // A speech start claims its place without waiting on this reply's hold, and its barge-in may have read
                // unasked before the set above: cut the reply here then, as that barge-in would have.
                if (capture.get() != null && unasked.compareAndSet(turnCancel, null)) {
                    TurnCancellation.cancel(turnCancel);
                    return;
                }
                int turnId = turnSeq.incrementAndGet();
                var sink = openingSink(turnCancel);
                boolean spoken = false;
                try (var _ = VoiceTurnSpeaker.endOnStop(floor, unasked, turnCancel, turnId, sink)) {
                    var speaker = new VoiceTurnSpeaker(sink, turnId, turnCancel, tts);
                    if (!speaker.speakAll(sentences, _ -> { }) || turnCancel.get()) return;
                    sink.send(Map.of("type", "turn_complete", "turn", turnId));
                    spoken = true;
                    Logger.info("voice: turn %d — spoke a reply no utterance asked for, %d chunk(s)",
                            turnId, speaker.chunksSent());
                    // The overlay listens again at turn_complete, though an utterance of its own still waits on the
                    // conversation this reply held. It took this reply's id from its reply frame and drops a
                    // turn_complete carrying any other, so the utterance's transcript frame gives its id back first.
                    var waiting = heard.get();
                    if (waiting != null && waiting.turn() == current.get()
                            && ConversationQueue.isWaiting(binding.conversationId(), waiting.turn())) {
                        sink.send(waiting.frame());
                        sink.send(THINKING);
                    }
                } catch (RuntimeException e) {
                    Logger.warn("voice: turn %d — could not speak a reply no utterance asked for: %s",
                            turnId, e.getMessage());
                } finally {
                    if (!spoken) unasked.compareAndSet(turnCancel, null);
                }
            });
        }

        /**
         * {@link VoiceController#sinkFor}, for a reply no utterance asked for: its first frame goes out behind
         * {@code thinking}, under the socket's lock and only while {@code turnCancel} is unset. A stop of the reply's
         * turn sends its frames here too, so the overlay gets them only once it has the reply frame it takes the
         * turn's id from; before that, it would drop the stop's {@code turn_complete} and stay thinking until its
         * watchdog cancels.
         */
        private VoiceTurnSpeaker.Sink openingSink(AtomicBoolean turnCancel) {
            return new VoiceTurnSpeaker.Sink() {
                private boolean opened; // guarded by lock

                @Override public boolean isOpen() {
                    return out.isOpen();
                }

                @Override public void send(Map<String, Object> frame) {
                    synchronized (lock) {
                        if (!opened) {
                            if (turnCancel.get()) return;
                            opened = true;
                            VoiceController.send(out, lock, THINKING);
                        }
                        VoiceController.send(out, lock, frame);
                    }
                }
            };
        }
    }

    /** The transcript {@code frame} of the utterance whose turn runs on {@code turn}. */
    private record Heard(AtomicBoolean turn, Map<String, Object> frame) {}

    /** Per-turn plan: the session conversation id + whether the active model
     *  accepts audio natively (drives native-audio vs Whisper input). */
    private record TurnPlan(Long conversationId, boolean nativeAudio) {}

    /** Whether the agent's active model accepts audio input natively — the same
     *  {@code supportsAudio} gate the chat path uses (JCLAW-165). Caller must hold
     *  a JPA tx: resolves the provider + model info off the agent/conversation. */
    private static boolean modelHearsAudio(Agent agent, Conversation conv) {
        var provider = ProviderRegistry.get(ModelResolver.effectiveModelProvider(agent, conv));
        if (provider == null) return false;
        return ModelResolver.resolveModelInfo(agent, conv, provider).filter(ModelInfo::supportsAudio).isPresent();
    }

    /**
     * Create the conversation backing one voice session (JCLAW-862).
     *
     * <p>The peer id carries a per-session suffix so each row is individually
     * addressable and {@code findByAgentChannelPeer} is never left choosing
     * between sessions — a plain username would accumulate indistinguishable
     * rows on the same key.
     */
    private static VoiceBinding newSessionBinding(Agent agent, String username) {
        // Random suffix rather than a timestamp: two sessions opened in the same
        // millisecond would otherwise share a peer id and leave
        // findByAgentChannelPeer choosing between them.
        var peer = username + "#" + UUID.randomUUID().toString().substring(0, 8);
        var id = Tx.run(() -> ConversationService.create(agent, VOICE_CHANNEL, peer).id);
        Logger.info("voice: session conversation %d created for agent '%s' (peer %s)",
                id, agent.name, peer);
        return new VoiceBinding(agent, username, id);
    }

    /** Resolve audio-capability once at session start — gates interim transcripts.
     *
     *  <p>Reads the session's own conversation, not the web one. Beyond tidiness:
     *  {@code ModelResolver} honors a per-conversation model override, so probing
     *  the web conversation would apply the text chat's override to voice. A fresh
     *  conversation carries none and falls back to the agent default. */
    private static boolean modelHearsAudioAtInit(VoiceBinding binding) {
        return Tx.run(() -> {
            var conv = ConversationService.findById(binding.conversationId());
            return conv != null && modelHearsAudio(binding.agent(), conv);
        });
    }

    /** Stage the utterance WAV as an audio attachment the streaming runner can
     *  finalize and ship as a native {@code input_audio} part. The staging layout
     *  ({@code attachments/staging/<uuid>.wav}) mirrors {@code ApiChatController}
     *  uploads; MIME and kind are re-sniffed on finalize, so these are only hints.
     *  Null where JClaw refuses the agent's workspace: the model is then given a transcript. */
    private static AttachmentService.@Nullable Input stageVoiceAudio(Agent agent, byte[] wav) {
        try {
            var uuid = UUID.randomUUID().toString();
            var stagingDir = AgentService.acquireWorkspacePath(agent.name, "attachments/staging");
            Files.createDirectories(stagingDir);
            Files.write(stagingDir.resolve(uuid + ".wav"), wav);
            return new AttachmentService.Input(uuid, "voice.wav", "audio/wav", wav.length,
                    MessageAttachment.KIND_AUDIO);
        } catch (WorkspaceFiles.WorkspaceRefusedException e) {
            Logger.warn("voice: agent '%s' gets a transcript, not the audio: %s", agent.name, e.getMessage());
            return null;
        } catch (IOException e) {
            throw new TtsException("failed to stage voice audio: " + e.getMessage(), e);
        }
    }

    /** Best-effort warm of the local ASR worker at session start: the first
     *  transcribe spawns a Python worker and loads the Whisper model (~5s), and
     *  we'd rather pay that while the user is speaking their first sentence than
     *  on turn 1's critical path. Runs off-thread on a short silent clip;
     *  failures are swallowed — a cold first turn is the prior behavior, not a
     *  regression. Only called for the text-only (ASR) path; audio-native models
     *  never touch the sidecar. */
    private static void prewarmAsr(AsrSidecarClient asr) {
        Thread.ofVirtual().name("voice-asr-prewarm").start(() -> {
            try {
                transcribe(asr, VoiceSession.wrapWav(new byte[16000])); // 0.5s of silence @ 16 kHz
            } catch (RuntimeException e) {
                Logger.debug("voice: ASR prewarm failed (first turn will cold-start): %s", e.getMessage());
            }
        });
    }

    /** Buffer the utterance to a temp WAV and transcribe on the local ASR. */
    private static String transcribe(AsrSidecarClient asr, byte[] wav) {
        try {
            var tmp = Files.createTempFile("jclaw-voice-", ".wav");
            try {
                Files.write(tmp, wav);
                var model = ConfigService.get("transcription.localModel");
                var segments = asr.transcribe(tmp, (model == null || model.isBlank()) ? "small" : model, null);
                return segments.stream().map(WhisperTranscriber.Segment::text).collect(Collectors.joining(" ")).strip();
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            throw new TtsException("failed to buffer utterance for transcription: " + e.getMessage(), e);
        }
    }
}
