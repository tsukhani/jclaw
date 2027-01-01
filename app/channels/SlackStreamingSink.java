package channels;

import org.jspecify.annotations.Nullable;
import services.AttachmentService;
import services.EventLogger;
import services.Tx;
import utils.AppClock;
import utils.ChannelErrorTemplates;
import utils.ErrorRendering;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * JCLAW-341: streams an LLM response into Slack using the native streaming API
 * ({@code chat.startStream} → {@code chat.appendStream} → {@code chat.stopStream}).
 * This gives a live "is typing…" indicator and progressive text WITHOUT the
 * {@code (edited)} tag (it's a purpose-built streaming message, not repeated
 * edits), and Slack renders the {@code markdown_text} deltas as markdown natively
 * — so no mrkdwn conversion is needed on this path.
 *
 * <p>Native streaming requires the app to be a Slack AI Assistant (Agents & AI
 * Apps) with {@code assistant:write}, a reply thread ({@code thread_ts}), and the
 * recipient user id. Off-thread (channel messages, or threads without a recipient)
 * the sink falls back to a {@code chat.update} draft preview (JCLAW-346): it posts
 * a placeholder on the first token, edits it with the accumulating raw text on a
 * throttle, then does one final edit with the mrkdwn-formatted reply at completion.
 * This streams progressively off-thread at the cost of the {@code (edited)} tag.
 * Only when no token ever arrives (or the draft post fails) does it post once via
 * {@link SlackChannel#sendMrkdwn}.
 *
 * <p>A reply longer than one Slack message holds goes on in further messages (JF-1825), which {@link SlackReplyParts}
 * breaks: on the native path as the text comes, off-thread at the seal.
 *
 * <p>One lock serializes every call (JF-197b). {@link agents.AgentRunner#runStreaming}
 * drives update/seal/error in sequence, but a stop comes from the turn's thread
 * while a token batch can still be in {@link #update} on the model stream's reader
 * thread, starting the stream: the stop then waits for it, and closes the stream
 * that start opened.
 */
public final class SlackStreamingSink implements ChannelStreamingSink {

    private static final String LOG_CATEGORY = "channel";
    private static final String LOG_SOURCE = "slack";
    private static final long APPEND_THROTTLE_MS = 500L;
    /** JCLAW-346: chat.update is more tightly rate-limited than the native
     *  appendStream, so the off-thread draft loop edits at most this often. */
    private static final long DRAFT_THROTTLE_MS = 1200L;
    /** Stop live draft edits past this length; the final seal edit still delivers
     *  the full text (avoids spamming huge chat.update calls). */
    private static final int DRAFT_PREVIEW_MAX = 3500;
    /** Below the 12,000 characters chat.startStream's reference gives a stream in all, in case Slack counts another way. */
    private static final int STREAM_MAX = 11_500;
    /** Past this a stream ends at the next blank line, so a reply breaks between paragraphs where it has any. */
    private static final int STREAM_ENOUGH = 10_000;
    /** chat.update refuses a longer {@code text}, by its reference. */
    private static final int MESSAGE_MAX = 4000;
    /** What chat.appendStream answers for a message that is full, and for one Slack closed after its 10 minutes. */
    private static final Set<String> STREAM_OVER = Set.of("msg_too_long", "message_not_in_streaming_state");
    private static final String STOPPED_IN_SLACK = "stopped_by_user";
    private static final String STATUS_TYPING = "is typing...";
    /** What a stop the person's own {@code /stop} answered leaves in a draft that showed only tool progress. */
    private static final String STOPPED_TEXT = "Stopped.";

    /**
     * The sink each thread's status line is shown for (JF-1454). Slack keeps one per thread, and several sinks of a
     * thread write it at once: a reply a newer message of the same person's took back, that message's own sink, and the
     * turn answering it. The newest to show the status owns it and only its owner clears it, so an older sink's end
     * never blanks a newer one's status.
     */
    private static final Map<String, SlackStreamingSink> STATUS_OWNERS = new ConcurrentHashMap<>();
    /** A thread's status writes go out one at a time under its stripe's lock, so Slack gets them in the order ownership
     *  changed; striped, so a slow call holds up only the threads sharing that lock. */
    private static final ReentrantLock[] STATUS_LOCKS =
            Stream.generate(ReentrantLock::new).limit(64).toArray(ReentrantLock[]::new);

    /** Slack streaming + fallback operations, injectable so tests don't hit the API. */
    public interface Slacker {
        /** Start a native stream carrying the first content; return its ts, or null. */
        @Nullable String startStream(String channelId, @Nullable String threadTs,
                                     @Nullable String recipientUserId, String initialMarkdown);
        /** Append a markdown delta to the stream; return null on success, else Slack's error code or the failure. */
        @Nullable String appendStream(String channelId, String ts, String markdownDelta);
        /** Finalize the stream; return true on success. */
        boolean stopStream(String channelId, String ts);
        /** Set (or clear, with "") the assistant-thread "is typing…" status line. */
        void setStatus(String channelId, @Nullable String threadTs, String status);
        /** Post a message of its own ({@code text} is mrkdwn); return true on success. */
        boolean postFallback(String channelId, String text, @Nullable String threadTs);
        /** JCLAW-346: post the draft-preview placeholder; return its ts, or null. */
        @Nullable String postMessage(String channelId, String text, @Nullable String threadTs);
        /** JCLAW-346: edit a message's text (chat.update); return true on success. */
        boolean editMessage(String channelId, String ts, String text);
        /** JF-1401: delete a message the bot posted (chat.delete); return true on success. */
        boolean deleteMessage(String channelId, String ts);
        /** Upload a file (the bot token is bound at construction); return true on success. */
        boolean uploadFile(String peerId, @Nullable String threadTs, File file, String displayName,
                           @Nullable String caption);
    }

    /** JCLAW-441: a live Slacker bound to one agent's bot token. The streaming +
     *  fallback calls all carry {@code botToken} so the reply posts as that
     *  binding's bot, not the legacy app-global identity. */
    private static Slacker live(String botToken, @Nullable String teamId) {
        return new Slacker() {
            @Override public @Nullable String startStream(String c, @Nullable String th,
                                                          @Nullable String u, String init) {
                return SlackChannel.startStream(c, th, u, teamId, init, botToken);
            }
            @Override public @Nullable String appendStream(String c, String ts, String d) {
                return SlackChannel.appendStream(c, ts, d, botToken);
            }
            @Override public boolean stopStream(String c, String ts) { return SlackChannel.stopStream(c, ts, botToken); }
            @Override public void setStatus(String c, @Nullable String th, String s) {
                SlackChannel.setAssistantStatus(c, th, s, botToken);
            }
            @Override public boolean postFallback(String c, String text, @Nullable String th) {
                return SlackChannel.sendMrkdwn(c, text, th, botToken);
            }
            @Override public @Nullable String postMessage(String c, String text, @Nullable String th) {
                return SlackChannel.postText(c, text, th, botToken);
            }
            @Override public boolean editMessage(String c, String ts, String text) { return SlackChannel.editMessage(c, ts, text, botToken); }
            @Override public boolean deleteMessage(String c, String ts) { return SlackChannel.deleteMessage(c, ts, botToken); }
            @Override public boolean uploadFile(String peer, @Nullable String th, File f, String name,
                                                @Nullable String cap) {
                return SlackFileUploader.upload(botToken, peer, th, f, name, cap);
            }
        };
    }

    private final String channelId;
    private final @Nullable String threadTs;
    private final @Nullable String recipientUserId;
    private final Slacker slacker;
    private final long throttleMs;
    // JCLAW-345: the workspace the reply's file links resolve in. Null disables their upload at seal.
    private final @Nullable String agentName;
    private final StringBuilder pending = new StringBuilder();
    private @Nullable String streamTs;  // the open stream's ts; null until the next token starts one (lazy start)
    private final StringBuilder streamText = new StringBuilder();  // what the open stream's message shows
    private final List<String> streamMessages = new ArrayList<>(); // every stream message of this reply, oldest first
    private @Nullable String loggedRefusal;  // the last append refusal logged, as a stream repeats one every throttle
    private boolean stoppedInSlack;  // the reader stopped the stream in Slack, so the reply gets nothing more
    private boolean canStream;   // assistant thread + recipient present
    private boolean startAttempted;  // for the message to come: a start that failed is not made again
    private boolean nativeMode;
    private boolean statusSet;   // true while the "is typing…" status is showing
    private long lastFlushMs;
    // JCLAW-346: off-thread draft-preview state (used when native streaming is
    // unavailable — channel messages / threads without a recipient).
    private @Nullable String draftTs;        // chat.update message ts; null until the first post
    private @Nullable String lastDraftText;  // dedup consecutive identical edits
    private boolean draftStopped;  // stop the live loop (length cap / post-or-edit failure)
    private final ReentrantLock lock = new ReentrantLock();
    private boolean turnStopped;   // JF-197b: a stop ended the turn, so every later call is a no-op
    private boolean finished;      // the reply or the error notice went out, so a later stop owes nothing
    private @Nullable String toolDraftText;  // the last tool-progress text the draft showed
    private final ToolProgressLines toolLines = new ToolProgressLines();
    // Uuids of this turn's tool-produced generated attachments (generate_image's image,
    // diarize voice clips, a finished generate_video clip), fed by the runner's
    // per-tool-call callback and uploaded at seal. A plain list: the lock guards it, as
    // it does every other field.
    private final List<String> generatedAttachmentUuids = new ArrayList<>();

    /** Production: stream as the binding's bot, in its workspace {@code teamId}; {@code agentName}
     *  drives the seal-time upload of any files the agent linked in its reply (JCLAW-345). */
    public SlackStreamingSink(String channelId, @Nullable String threadTs, @Nullable String recipientUserId,
                              String botToken, @Nullable String teamId, String agentName) {
        this(channelId, threadTs, recipientUserId, live(botToken, teamId), APPEND_THROTTLE_MS, agentName);
    }

    /** Test seam: inject the Slacker and append throttle (0 = flush every update). */
    public SlackStreamingSink(String channelId, @Nullable String threadTs, @Nullable String recipientUserId,
                              Slacker slacker, long throttleMs) {
        this(channelId, threadTs, recipientUserId, slacker, throttleMs, null);
    }

    /** Streams through {@code slacker}, appending at most every {@code throttleMs} (0 = every update); with an
     *  {@code agentName}, seal also uploads through it the files in that agent's workspace that the reply links. */
    public SlackStreamingSink(String channelId, @Nullable String threadTs, @Nullable String recipientUserId,
                              Slacker slacker, long throttleMs, @Nullable String agentName) {
        this.channelId = channelId;
        this.threadTs = threadTs;
        this.recipientUserId = recipientUserId;
        this.slacker = slacker;
        this.throttleMs = throttleMs;
        this.agentName = agentName;
    }

    /** Show the "is typing…" status (assistant thread). The stream message itself is
     *  created lazily on the first token (see {@link #update}) so it's never empty. */
    public void begin() {
        lock.lock();
        try {
            boolean thread = threadTs != null && !threadTs.isBlank();
            if (thread) {
                // Status line cue, set before the LLM runs so it shows during "thinking".
                showStatus(STATUS_TYPING, true);
                statusSet = true;
                canStream = recipientUserId != null && !recipientUserId.isBlank();
            }
            lastFlushMs = AppClock.now().toEpochMilli();
        } finally {
            lock.unlock();
        }
    }

    /** JCLAW-442: {@link ChannelStreamingSink} typing cue. Slack's is the
     *  assistant-thread status line set by {@link #begin()} — there is no
     *  background heartbeat thread (unlike Telegram). */
    @Override
    public void startTypingHeartbeat() {
        begin();
    }

    /** JCLAW-442: {@link ChannelStreamingSink} cancellation with no stop behind it
     *  — clear the "is typing…" status; a stop calls {@link #stop}. A draft that shows only tool progress is deleted,
     *  or reads "Stopped." when the delete fails (JF-1401): left, "Working…" would stay in the channel for good. */
    @Override
    public void cancel() {
        lock.lock();
        try {
            clearStatus();
            if (!turnStopped && !finished && draftShowsOnlyToolProgress()) retireToolProgressDraft(STOPPED_TEXT);
        } finally {
            lock.unlock();
        }
    }

    /** JF-197b: close the native stream with what it already shows, or leave the draft as it stood, then post
     *  {@code notice}, when there is one, in the reply's thread. Unflushed tokens are dropped, as Telegram's are.
     *  A draft that shows only tool progress becomes the notice, or "Stopped." for a stop that owes none, as an
     *  error's notice replaces it: left alone, "Working…" would stay in the channel for good. When that edit fails,
     *  the notice is posted as above. */
    @Override
    public boolean stop(@Nullable String notice) {
        lock.lock();
        try {
            if (turnStopped || finished) return false;
            turnStopped = true;
            clearStatus();
            if (nativeMode && streamTs != null) {
                slacker.stopStream(channelId, streamTs);
            } else if (draftShowsOnlyToolProgress()
                    && slacker.editMessage(channelId, Objects.requireNonNull(draftTs),
                            notice != null ? notice : STOPPED_TEXT)) {
                return notice != null;
            }
            // A rate-limited edit leaves the draft as it was: the notice still goes in the thread.
            return notice != null
                    && slacker.postFallback(channelId, SlackMarkdownFormatter.format(notice), threadTs);
        } finally {
            lock.unlock();
        }
    }

    /** Per-token-batch hook. Native (assistant thread + recipient) lazily starts a
     *  chat.startStream and appends throttled deltas; off-thread it drives a
     *  chat.update draft preview (JCLAW-346). */
    @Override
    public void update(String token) {
        lock.lock();
        try {
            if (turnStopped || token == null || token.isEmpty()) return;
            pending.append(token);
            if (canStream) {
                updateNative();
            } else {
                updateDraft();
            }
        } finally {
            lock.unlock();
        }
    }

    private void updateNative() {
        var starting = streamTs == null;
        if (starting && startAttempted) return; // start failed earlier → fall back at seal
        long now = AppClock.now().toEpochMilli();
        if (starting || now - lastFlushMs >= throttleMs) {
            lastFlushMs = now;
            var appended = false;
            try {
                appended = flush();
            } finally {
                // From when it returned, so an append that hung until a timeout is not made again by the very next token.
                if (starting || !appended) lastFlushMs = AppClock.now().toEpochMilli();
            }
        }
    }

    /** JCLAW-346: off-thread draft preview — post a placeholder on the first token,
     *  then throttled chat.update edits of the accumulated (raw) text. The final
     *  formatted text lands on {@link #seal}. */
    private void updateDraft() {
        if (draftStopped) return;
        long now = AppClock.now().toEpochMilli();
        if (draftTs == null || now - lastFlushMs >= draftThrottleMs()) {
            sendOrEditDraft(pending.toString());
            lastFlushMs = now;
        }
    }

    /** Honor the injected throttle (tests pass 0 → flush every update); in
     *  production raise to {@link #DRAFT_THROTTLE_MS} so chat.update stays under its
     *  tighter rate limit than the native appendStream path. */
    private long draftThrottleMs() {
        return throttleMs == 0 ? 0 : Math.max(throttleMs, DRAFT_THROTTLE_MS);
    }

    /** Post the draft placeholder (first call) or edit it (subsequent), with dedup
     *  + a length cap. Sets {@link #draftStopped} on overflow, or on a post or edit
     *  that fails or throws, so {@link #seal} does the final edit or falls back. */
    private void sendOrEditDraft(String text) {
        if (text == null || text.isBlank()) return;
        if (text.length() > DRAFT_PREVIEW_MAX) {
            draftStopped = true;
            return;
        }
        try {
            postOrEditDraft(text);
        } catch (RuntimeException e) {
            // As for a call that fails: else every later token makes it again, on the model stream's reader thread.
            draftStopped = true;
            throw e;
        }
    }

    private void postOrEditDraft(String text) {
        if (draftTs == null) {
            draftTs = slacker.postMessage(channelId, text, threadTs);
            lastDraftText = text;
            if (draftTs == null) draftStopped = true; // post failed → fall back at seal
            return;
        }
        if (text.equals(lastDraftText)) return;        // dedup
        if (slacker.editMessage(channelId, draftTs, text)) {
            lastDraftText = text;
        } else {
            draftStopped = true; // edit failed → stop; seal still attempts a final edit
        }
    }

    /** Completion: finalize the native stream, the draft preview (a last formatted
     *  edit), or — when neither posted anything — post the full reply once. What the
     *  stream or the draft's message could not take is posted after it. */
    @Override
    public void seal(String fullText) {
        lock.lock();
        try {
            if (turnStopped) return;
            finished = true;
            var draft = draftTs;
            if (nativeMode) {
                sealStream();
            } else if (draft != null && fullText.isBlank()) {
                // A turn that ran tools and wrote nothing, as one that yields to a subagent does: chat.update takes no
                // empty text (JF-1401). A draft that shows reply text keeps it.
                if (draftShowsOnlyToolProgress()) retireToolProgressDraft(null);
            } else if (draft != null) {
                sealDraft(draft, messages(fullText));
            } else if (!fullText.isBlank()) {
                // No native stream and no draft posted (no tokens / draft post failed):
                // post the full formatted reply once. Not attempted: a reply that never went out ends the turn through
                // its error path, which tells the reader. A blank one has nothing to post, as for a message that stopped
                // its sender's earlier turn and runs next (JF-1403).
                post(messages(fullText));
            }
            // In line, not on a thread of their own (JF-263): a channel turn keeps its conversation only until seal
            // returns, and a waiting message's reply must not reach the thread ahead of these files.
            uploadLinkedFiles(fullText);
            // Tool-generated media is delivered out-of-band, so the reply never links it.
            deliverGeneratedAttachments();
            clearStatus();
        } finally {
            lock.unlock();
        }
    }

    /** Sends what is pending and closes the stream; what Slack would not append is posted after it. */
    private void sealStream() {
        succeeds("appendStream", this::flush);
        var fence = streamTs == null ? null : SlackReplyParts.openFence(streamText.toString());
        stopStream();
        var rest = SlackReplyParts.next(pending.toString(), pending.isEmpty() ? null : fence);
        if (!rest.isBlank()) succeeds("postFallback", () -> post(messages(rest)));
    }

    /** Replaces the raw live preview with the reply's first message and posts the rest after it. */
    private void sealDraft(String draft, List<String> messages) {
        if (messages.isEmpty()) return;
        var first = messages.getFirst();
        if (!succeeds("editMessage", () -> slacker.editMessage(channelId, draft, first))) {
            if (!succeeds("postFallback", () -> slacker.postFallback(channelId, first, threadTs))) return;
            delete(draft); // the preview shows the reply's start at most, which now stands below it
        }
        succeeds("postFallback", () -> post(messages.subList(1, messages.size())));
    }

    /** {@code markdown} as the mrkdwn messages it takes, in order. */
    private static List<String> messages(String markdown) {
        return SlackReplyParts.split(SlackMarkdownFormatter.format(markdown), MESSAGE_MAX);
    }

    /** Posts each message in turn; false as soon as Slack refuses one, so none goes out past a gap. */
    private boolean post(List<String> messages) {
        return messages.stream().allMatch(text -> slacker.postFallback(channelId, text, threadTs));
    }

    /** Error: append a notice to the native stream, edit the draft in place, or
     *  post one — then finalize. */
    @Override
    public void errorFallback(Exception e) {
        lock.lock();
        try {
            if (turnStopped) return;
            finished = true;
            EventLogger.record("WARN", LOG_CATEGORY, null, LOG_SOURCE,
                    "Streaming error: %s".formatted(e != null ? e.getMessage() : "unknown"),
                    ChannelErrorTemplates.operatorDetail(e));
            // ErrorRendering.RICH emits CommonMark (**bold**), which a stream renders; a post or an edit takes
            // mrkdwn, whose bold is *single* asterisks, so there it goes through the converter seal() uses.
            var notice = "⚠️ " + ChannelErrorTemplates.render(ChannelErrorTemplates.forChannelReader(),
                    ErrorRendering.RICH, SlackOutboundPlanner.CAPTION_MAX);
            var msg = SlackMarkdownFormatter.format(notice);
            var draft = draftTs;
            if (nativeMode && streamTs != null) {
                pending.setLength(0);
                pending.append(SlackReplyParts.closed("", SlackReplyParts.openFence(streamText.toString())))
                        .append("\n\n").append(notice);
                sealStream();
            } else if (draft != null) {
                succeeds("editMessage", () -> slacker.editMessage(channelId, draft, msg));
            } else {
                succeeds("postFallback", () -> slacker.postFallback(channelId, msg, threadTs));
            }
            clearStatus();
        } finally {
            lock.unlock();
        }
    }

    /**
     * JF-1403: a newer message of the same person's stopped the turn. Ends it as a stop does and deletes its reply, the
     * native stream's messages once the last is closed or the draft, since the newer message is answered in its place
     * and no notice is owed. A message whose delete fails is left as it stood.
     */
    @Override
    public void retract() {
        lock.lock();
        try {
            if (turnStopped || finished) return;
            turnStopped = true;
            clearStatus();
            if (nativeMode) {
                stopStream();
                streamMessages.forEach(this::delete);
            } else if (draftTs != null) {
                delete(draftTs);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * In an assistant thread the notice replaces the "is typing..." status line, as "is compacting this conversation
     * (~85k tokens)..."; the next reply text or the seal clears it. Elsewhere it is a draft line like a tool's.
     */
    @Override
    public void compacting(String notice) {
        lock.lock();
        try {
            if (turnStopped || draftStopped) return;
            if (statusSet) {
                EventLogger.info(LOG_CATEGORY, agentName, LOG_SOURCE, "Compaction notice set as the assistant status");
                attempt("setStatus", () -> showStatus("is " + Character.toLowerCase(notice.charAt(0))
                        + notice.substring(1).replace("…", "..."), false));
                return;
            }
        } finally {
            lock.unlock();
        }
        EventLogger.info(LOG_CATEGORY, agentName, LOG_SOURCE, "Compaction notice posted as a draft line");
        toolProgress(notice);
    }

    /** JCLAW-346: off-thread tool-progress preview. Renders a "Working…" list of the
     *  last few completed tool calls into the draft message, until the assistant's
     *  text turn begins (pending non-empty). No-op in native mode / once text flows. */
    @Override
    public void toolProgress(@Nullable String toolName) {
        lock.lock();
        try {
            if (turnStopped || canStream || draftStopped || toolName == null || toolName.isBlank()) return;
            if (!pending.isEmpty()) return; // the real reply has started → it owns the draft
            var text = toolLines.add(toolName);
            // Not rethrown, as a token's is: no caller isolates this callback, so a throw would skip the tool round's
            // later frames, their media and watchers included, and fail a turn whose tools all ran.
            attempt("draft postMessage or editMessage", () -> sendOrEditDraft(text));
            // Only once the draft shows it: a failed edit leaves the draft reading the last text that went out.
            if (text.equals(lastDraftText)) toolDraftText = text;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void collectGeneratedAttachments(List<String> attachmentUuids) {
        lock.lock();
        try {
            generatedAttachmentUuids.addAll(attachmentUuids);
        } finally {
            lock.unlock();
        }
    }

    /**
     * JCLAW-345: upload each workspace file the agent linked in its reply, once per file. External URLs are left in
     * the prose, never fetched and re-uploaded, matching OpenClaw.
     */
    private void uploadLinkedFiles(String fullText) {
        if (agentName == null || fullText.isBlank()) return;
        for (var fs : SlackOutboundPlanner.fileSegments(fullText, agentName)) {
            upload(fs.file(), fs.sentName(), SlackOutboundPlanner.caption(fs));
        }
    }

    /**
     * Upload this turn's tool-generated attachments as Slack files. They are
     * persisted out-of-band and the generating tool tells the model NOT to link
     * them in prose (a fabricated URL would render broken on the web transport),
     * so {@link #uploadLinkedFiles}, which only sees text links, never sends them,
     * while the web UI still renders them from the DB/SSE. Slack renders each
     * file by type natively, so there's no per-kind routing as on Telegram.
     */
    private void deliverGeneratedAttachments() {
        for (var uuid : generatedAttachmentUuids) {
            try {
                var media = Tx.run(() -> AttachmentService.resolveGeneratedForSend(uuid));
                if (media != null) upload(media.file(), media.displayName(), null);
            } catch (RuntimeException e) {
                EventLogger.warn(LOG_CATEGORY, agentName, LOG_SOURCE,
                        "Generated media delivery failed for %s: %s".formatted(uuid, e.getMessage()));
            }
        }
    }

    // The reply has gone out by now: a failed file must not reach the turn, whose error path would post an error
    // notice after it.
    private void upload(File file, String displayName, @Nullable String caption) {
        try {
            slacker.uploadFile(channelId, threadTs, file, displayName, caption);
        } catch (RuntimeException e) {
            EventLogger.warn(LOG_CATEGORY, agentName, LOG_SOURCE,
                    "File upload failed for %s: %s".formatted(displayName, e.getMessage()));
        }
    }

    /**
     * Deletes the draft that shows only tool progress, which the bot posted, so Slack's {@code chat.delete} takes it;
     * when the delete fails, edits it to {@code fallback}, or leaves it with none.
     */
    private void retireToolProgressDraft(@Nullable String fallback) {
        var ts = Objects.requireNonNull(draftTs, "retired only while the draft shows tool progress");
        if (delete(ts)) {
            draftTs = null;
            lastDraftText = null;
            toolDraftText = null;
        } else if (fallback != null) {
            succeeds("editMessage", () -> slacker.editMessage(channelId, ts, fallback));
        }
    }

    /** Deletes the bot's message {@code ts} (chat.delete); false when Slack refused it or the call threw, logged. */
    private boolean delete(String ts) {
        return succeeds("deleteMessage", () -> slacker.deleteMessage(channelId, ts));
    }

    /** Whether the draft, as last written, shows tool progress and no reply text, whatever tokens wait unflushed. */
    private boolean draftShowsOnlyToolProgress() {
        return draftTs != null && toolDraftText != null && toolDraftText.equals(lastDraftText);
    }

    private void clearStatus() {
        if (statusSet) {
            statusSet = false;
            attempt("setStatus", this::releaseStatus);
        }
    }

    /** Sets the thread's status line to {@code status}: taken over when {@code claim}, else only while it is ours. */
    private void showStatus(String status, boolean claim) {
        var key = statusKey();
        var threadLock = statusLock(key);
        threadLock.lock();
        try {
            if (claim) {
                STATUS_OWNERS.put(key, this);
            } else if (STATUS_OWNERS.get(key) != this) {
                return;
            }
            slacker.setStatus(channelId, threadTs, status);
        } finally {
            threadLock.unlock();
        }
    }

    /** Clears the thread's status line if this sink still owns it; a newer sink's status is left as it shows. */
    private void releaseStatus() {
        var key = statusKey();
        var threadLock = statusLock(key);
        threadLock.lock();
        try {
            if (STATUS_OWNERS.remove(key, this)) slacker.setStatus(channelId, threadTs, "");
        } finally {
            threadLock.unlock();
        }
    }

    private String statusKey() {
        return channelId + " " + threadTs;
    }

    private static ReentrantLock statusLock(String key) {
        return STATUS_LOCKS[Math.floorMod(key.hashCode(), STATUS_LOCKS.length)];
    }

    /**
     * Makes a Slack call whose outcome the sink goes on without, so one that throws, which the live client does not
     * catch, counts as one that failed: logged, and the steps after it still run. A throw out of seal would also reach
     * the turn's error path, which posts an error notice under the reply.
     */
    private void attempt(String call, Runnable slackCall) {
        succeeds(call, () -> {
            slackCall.run();
            return true;
        });
    }

    /** {@link #attempt} for a call that tells whether it worked; false for one that threw. */
    private boolean succeeds(String call, BooleanSupplier slackCall) {
        try {
            return slackCall.getAsBoolean();
        } catch (RuntimeException e) {
            EventLogger.warn(LOG_CATEGORY, agentName, LOG_SOURCE, "Slack %s failed: %s".formatted(call, e));
            return false;
        }
    }

    /**
     * Sends what is pending to the open stream, starting one when there is none and going on in a new message where the
     * current one is full or Slack has closed it. False when a call failed; what it carried stays pending.
     */
    private boolean flush() {
        while (!pending.isEmpty()) {
            if (stoppedInSlack) {
                pending.setLength(0);
                return true;
            }
            int n = SlackReplyParts.fits(streamText, pending, STREAM_ENOUGH, STREAM_MAX);
            var text = pending.substring(0, n);
            var fence = n < pending.length() ? SlackReplyParts.openFence(streamText + text) : null;
            var out = SlackReplyParts.closed(text, fence);
            // Only the blank lines ahead of a break: nothing the message needs.
            var refusal = out.isBlank() && n < pending.length() ? null : sendToStream(out);
            if (refusal == null) {
                streamText.append(text);
                pending.delete(0, n);
                if (!pending.isEmpty()) endMessage(fence);
            } else if (STREAM_OVER.contains(refusal)) {
                endMessage(SlackReplyParts.openFence(streamText.toString()));
            } else if (STOPPED_IN_SLACK.equals(refusal)) {
                stoppedInSlack = true;
            } else {
                return false;
            }
        }
        return true;
    }

    /** Appends {@code text} to the open stream, or starts one with it; null once Slack took it, else why it did not. */
    private @Nullable String sendToStream(String text) {
        var ts = streamTs;
        if (ts != null) {
            var refusal = slacker.appendStream(channelId, ts, text);
            if (refusal != null && !refusal.equals(loggedRefusal)) {
                EventLogger.warn(LOG_CATEGORY, agentName, LOG_SOURCE, "appendStream not ok: %s".formatted(refusal));
            }
            loggedRefusal = refusal;
            return refusal;
        }
        startAttempted = true;
        ts = slacker.startStream(channelId, threadTs, recipientUserId, text);
        if (ts == null) return "startStream failed";
        streamTs = ts;
        streamMessages.add(ts);
        nativeMode = true;
        return null;
    }

    /** Closes the message the reply filled; what is pending starts the next, inside the code block {@code fence} opened. */
    private void endMessage(@Nullable String fence) {
        stopStream();
        streamTs = null;
        streamText.setLength(0);
        startAttempted = false;
        var rest = SlackReplyParts.next(pending.toString(), fence);
        pending.setLength(0);
        pending.append(rest);
    }

    private void stopStream() {
        var ts = streamTs;
        if (ts != null) succeeds("stopStream", () -> slacker.stopStream(channelId, ts));
    }
}
