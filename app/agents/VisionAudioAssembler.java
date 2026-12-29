package agents;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ModelInfo;
import models.Agent;
import models.ChannelType;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import play.Logger;
import services.AttachmentService;
import services.EventLogger;
import services.Tx;
import services.WorkspaceFiles;
import services.caption.CaptionRouter;
import services.caption.ImageCaptionService;
import services.transcription.LlmAudio;
import services.transcription.PendingTranscripts;
import services.video.VideoUnderstandingDispatcher;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.IntStream;

/**
 * Build-time assembly of a historical user turn into the OpenAI-style
 * {@link ChatMessage} shape, including the multipart content used for
 * images and audio (JCLAW-25 / JCLAW-132 / JCLAW-165). Extracted from
 * {@link AgentRunner} as part of JCLAW-299.
 *
 * <h2>Output shapes</h2>
 * Plain-text turns with no attachments emit the compact single-string
 * {@code {role,content:"..."}}. Turns with attachments emit the
 * content-parts array:
 * <ul>
 *   <li><b>Images</b> (JCLAW-25) ride as {@code image_url} parts using
 *   a {@code data:} URL from {@link AttachmentService#readAsDataUrl}.</li>
 *   <li><b>Audio</b> (JCLAW-132 / JCLAW-165) rides as {@code input_audio}
 *   parts on audio-capable models, or as transcript text inside the text
 *   part when the active model lacks {@code supportsAudio}.</li>
 *   <li><b>File attachments</b> show up as bracketed filename references
 *   inside the text part so the LLM can read them via the filesystem
 *   tool.</li>
 * </ul>
 *
 * <h2>JCLAW-165 capability handshake</h2>
 * The audio path has two modes: the audio-capable happy path (Gemini
 * accepting OGG Opus natively, GPT-4o accepting MP3) ships the bytes
 * inline; the no-audio fallback path awaits any in-flight transcripts
 * and rewrites the user messages to text-with-transcript via
 * {@link #applyTranscriptsForCapability}. {@link AudioBearer} records
 * the affected message slots so the rewrite can re-target them by
 * index without re-walking the whole history.
 *
 * <p>{@code userMessageFor} is intentionally pure with respect to
 * async work — it reads {@code MessageAttachment.transcript} as-is.
 * Callers using {@code supportsAudio=false} are responsible for
 * having awaited the relevant {@link PendingTranscripts} future
 * outside any JPA transaction first; {@link #applyTranscriptsForCapability}
 * is the orchestrator that does both phases together.
 */
public final class VisionAudioAssembler {

    /**
     * Bounded ceiling for awaiting a Whisper future during message
     * reassembly. The text-only branch normally awaits a future whose
     * VT has been running since {@code appendUserMessage} committed
     * (well before this point), so timeouts should be rare; the cap
     * is defensive against pathological transcription stalls (e.g. a
     * stuck ffmpeg). After timeout, the empty-string sentinel is used
     * and the fallback "could not be transcribed" note appears in the
     * prompt.
     */
    private static final long TRANSCRIPT_AWAIT_TIMEOUT_SECONDS = 60;

    // How much of a text this class built is the stored row's own text, by String instance: the notes after it are
    // not in the row, so ToolResultPruner shortens only that prefix, whose hash ccr_retrieve finds (JF-417).
    private static final Cache<String, Integer> STORED_TEXT = Caffeine.newBuilder().weakKeys().build();

    /**
     * Each user message built with images, audio or video as such, by instance: a model that does not take one of them,
     * such as a fallback, is sent it rebuilt without ({@link #forModel}).
     */
    private static final Cache<ChatMessage, WithMedia> WITH_MEDIA = Caffeine.newBuilder().weakKeys().build();

    /**
     * The note an agent that cannot take {@code kind} at all gets in place of such a file, the same whether the file
     * reached JClaw or not; {@code filename} names an attached file, or the file's kind when null.
     */
    public static String cannotTakeNote(MediaAccess.Kind kind, @Nullable String filename) {
        return switch (kind) {
            case PICTURE -> PICTURES_NOT_VIEWED;
            case AUDIO -> AUDIO_NOT_HEARD;
            case VIDEO -> VIDEO_NOT_VIEWED;
            case FILE -> FILE_NOT_OPENED.formatted(filename != null && !filename.isBlank() ? filename : "a document");
        };
    }

    /** Stands in for a message's images once its row is gone, as no caption can be read for them. */
    private static final String IMAGE_UNAVAILABLE =
            "[Image: auto-description unavailable — you cannot read the image contents directly]";
    /** {@link #IMAGE_UNAVAILABLE} for an agent that cannot view pictures at all. */
    private static final String PICTURES_NOT_VIEWED = "[Image: you cannot view pictures, so you cannot know what it "
            + "shows; tell the sender you cannot view pictures rather than asking for it again]";
    /** Opens the note on a picture sent to an agent that cannot view pictures at all; the file's path follows. */
    private static final String PICTURE_SENT_NOT_VIEWED = ": a picture was sent here, but you cannot view pictures, so "
            + "you cannot know what it shows; tell the sender you cannot view pictures rather than asking for it again. "
            + "The file is in your workspace at \"";
    /** Stands in for a message's frames or clip once its row is gone. */
    private static final String VIDEO_UNAVAILABLE =
            "[Video: description unavailable — you cannot watch the video directly]";
    /** Stands in for a message's audio once its row is gone, as no transcript can be read for it. */
    private static final String AUDIO_UNAVAILABLE =
            "[Voice note: transcription unavailable — you cannot hear the audio directly]";
    /** {@link #AUDIO_UNAVAILABLE} for an agent that cannot hear audio at all. */
    private static final String AUDIO_NOT_HEARD = "[Voice note: you cannot hear audio, so you cannot know what it "
            + "says; tell the sender you cannot hear audio rather than asking for it again]";
    /** Opens the note on a voice note sent to an agent that cannot hear audio at all; the file's path follows. */
    private static final String AUDIO_SENT_NOT_HEARD = ": a voice note or audio file was sent here, but you cannot hear "
            + "audio, so you cannot know what it says; tell the sender you cannot hear audio rather than asking for it "
            + "again. The file is in your workspace at \"";
    /** {@link #VIDEO_UNAVAILABLE} for an agent that cannot view videos at all. */
    private static final String VIDEO_NOT_VIEWED = "[Video: you cannot view videos, so you cannot know what it shows; "
            + "tell the sender you cannot view videos rather than asking for it again]";
    /** An attached file's note for an agent with no tool that can open it (JF-1162), in place of its workspace path. */
    private static final String FILE_NOT_OPENED = "[Attached file: %s — you have no tool that can open files, so you "
            + "cannot read it; tell the sender you cannot open files rather than asking for it again]";
    /** Closes an attached file's note: with the path alone, some models made up what the file says (JF-1680). */
    private static final String FILE_NOT_SEEN = ". You have not seen what is in it: open it with a tool before you "
            + "answer about it, or say that you have not opened it.]";
    private static final String VIDEO_UNINTERPRETED = "[A video was attached but could not be interpreted. To handle "
            + "videos, pick a video- or image-capable model, set a dedicated video model in Settings → Video "
            + "Interpretation, or enable Image Captioning.]";

    /** The media a model takes as such, as its provider lists it; a model it does not list takes none. */
    private record Takes(boolean vision, boolean audio, boolean video) {
        static final Takes NONE = new Takes(false, false, false);

        static Takes of(@Nullable ModelInfo model) {
            return model == null ? NONE : new Takes(model.supportsVision(), model.supportsAudio(), model.supportsVideo());
        }

        boolean part(@Nullable Object part) {
            if (!(part instanceof Map<?, ?> map)) return true;
            return switch (String.valueOf(map.get("type"))) {
                case "image_url" -> vision;
                case "video_url" -> video;
                case "input_audio" -> audio;
                default -> true;
            };
        }

        boolean allOf(@Nullable Object content) {
            return !(content instanceof List<?> parts) || parts.stream().allMatch(this::part);
        }
    }

    /**
     * The row a message with media was built from, its image attachments and whether they went as pixels, its audio
     * attachments and whether they went as audio, its videos when it carries any, the stored-text length
     * {@link ToolResultPruner} shortened it past, 0 when it went whole, and whether that preview named its handle.
     */
    private record WithMedia(Long msgId, List<Long> imageAttachmentIds, boolean imagesAsPixels,
                             List<Long> audioAttachmentIds, boolean audioAsAudio, @Nullable Videos videos,
                             int previewChars, boolean previewRetrievable) {
        WithMedia shortenedPast(int chars, boolean retrievable) {
            return new WithMedia(msgId, imageAttachmentIds, imagesAsPixels, audioAttachmentIds, audioAsAudio, videos,
                    chars, retrievable);
        }

        /** This message's media as {@link #forModel} rebuilt it for {@code model}, its videos as {@code videoParts}. */
        WithMedia sentTo(Takes model, @Nullable Map<Long, List<Map<String, Object>>> videoParts) {
            return new WithMedia(msgId, imageAttachmentIds, imagesAsPixels && model.vision(), audioAttachmentIds,
                    audioAsAudio && model.audio(), videos == null || videoParts == null ? null : videos.sentAs(videoParts),
                    previewChars, previewRetrievable);
        }
    }

    /**
     * A message's videos, the parts its model was sent for each by attachment id, and those a model that does not take
     * them is sent in their place, each made at the turn's first failover that needs it and kept for the rest, by every
     * rebuild of the message too: a dedicated video model's interpretation is a whole-clip call each time it is asked.
     */
    private static final class Videos {
        private final Map<Long, List<Map<String, Object>>> sent;
        private final Map<Long, List<Map<String, Object>>> asText;
        private final Map<Long, List<Map<String, Object>>> asFrames;

        Videos(Map<Long, List<Map<String, Object>>> sent) {
            this(sent, new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
        }

        private Videos(Map<Long, List<Map<String, Object>>> sent, Map<Long, List<Map<String, Object>>> asText,
                       Map<Long, List<Map<String, Object>>> asFrames) {
            this.sent = sent;
            this.asText = asText;
            this.asFrames = asFrames;
        }

        /** These videos as a rebuilt message sent them, {@code sent} by attachment id, sharing what was made. */
        Videos sentAs(Map<Long, List<Map<String, Object>>> sent) {
            return new Videos(sent, asText, asFrames);
        }

        /**
         * Outside a Tx: each video's parts as {@code model} takes them, by attachment id. One sent as parts it takes is
         * sent the same; any other goes as a note when the agent's video interpretation is off, else to a model with
         * vision as {@link VideoUnderstandingDispatcher#dispatchAsFrames} gives it, and to any other as
         * {@link VideoUnderstandingDispatcher#dispatchAsText} gives it.
         */
        Map<Long, List<Map<String, Object>>> partsFor(Takes model, MediaAccess access) {
            var parts = new LinkedHashMap<Long, List<Map<String, Object>>>();
            sent.forEach((attId, sentParts) -> {
                if (sentParts.stream().allMatch(model::part)) {
                    parts.put(attId, sentParts);
                } else if (!access.switches().videoInterpretation()) {
                    parts.put(attId, videoNote(access));
                } else if (model.vision()) {
                    parts.put(attId, made(asFrames, attId, VideoUnderstandingDispatcher::dispatchAsFrames, access));
                } else {
                    parts.put(attId, made(asText, attId, VideoUnderstandingDispatcher::dispatchAsText, access));
                }
            });
            return parts;
        }

        private static List<Map<String, Object>> made(Map<Long, List<Map<String, Object>>> made, Long attId,
                                                      Function<MessageAttachment, List<Map<String, Object>>> dispatch,
                                                      MediaAccess access) {
            var parts = made.get(attId);
            if (parts == null) {
                parts = videoParts(attId, dispatch, access);
                made.put(attId, parts);
            }
            return parts;
        }
    }

    private VisionAudioAssembler() {
    }

    /** How many leading characters of {@code text} are its message row's stored text; -1 when this class did not build it. */
    static int storedTextLength(String text) {
        var length = STORED_TEXT.getIfPresent(text);
        return length != null ? length : -1;
    }

    /**
     * JCLAW-165: tracks which user messages in the assembled list carry
     * audio attachments, so the post-Tx orchestrator can rewrite them
     * as text-with-transcript when the active model lacks
     * {@code supportsAudio}.
     *
     * @param chatMessageIndex   position in the returned {@link ChatMessage}
     *                           list (which always begins with the system
     *                           prompt at index 0)
     * @param msgId              re-locates the persisted Message in a
     *                           fresh transaction at rewrite time
     * @param audioAttachmentIds the persisted audio attachment ids carried
     *                           on this user turn
     */
    public record AudioBearer(int chatMessageIndex, Long msgId, List<Long> audioAttachmentIds) {
        AudioBearer shiftedBy(int delta) {
            return new AudioBearer(chatMessageIndex + delta, msgId, audioAttachmentIds);
        }
    }

    /**
     * JCLAW-215: the vision analog of {@link AudioBearer}. Tracks which user
     * messages carry image attachments so the post-Tx caption rewrite can
     * re-target them when the active model lacks {@code supportsVision}: each
     * image's persisted {@link models.MessageAttachment#caption} (computed on
     * demand by {@link #applyCaptionsForCapability}) rides inside the text part
     * in place of the {@code image_url} part a vision model would receive.
     *
     * @param chatMessageIndex   position in the returned {@link ChatMessage} list
     * @param msgId              re-locates the persisted Message at rewrite time
     * @param imageAttachmentIds the persisted image attachment ids on this turn
     */
    public record ImageBearer(int chatMessageIndex, Long msgId, List<Long> imageAttachmentIds) {
        ImageBearer shiftedBy(int delta) {
            return new ImageBearer(chatMessageIndex + delta, msgId, imageAttachmentIds);
        }
    }

    /**
     * JCLAW-224: the video analog of {@link ImageBearer}/{@link AudioBearer}. Tracks which user
     * messages carry video attachments so {@link #applyVideoForCapability} can splice the chosen
     * interpretation strategy's content parts (native video / multi-image / text summary) into the
     * exact slot. Unlike images and audio — whose raw-media part is cheap to build inline — every
     * video strategy samples frames (and text-summary also captions), so video is
     * NEVER emitted by {@link #userMessageFor}; it is always resolved in the post-assembly pass.
     *
     * @param chatMessageIndex   position in the returned {@link ChatMessage} list
     * @param msgId              re-locates the persisted Message at splice time
     * @param videoAttachmentIds the persisted video attachment ids on this turn
     */
    public record VideoBearer(int chatMessageIndex, Long msgId, List<Long> videoAttachmentIds) {
        VideoBearer shiftedBy(int delta) {
            return new VideoBearer(chatMessageIndex + delta, msgId, videoAttachmentIds);
        }
    }

    /**
     * Build the {@link ChatMessage} for a historical user turn, lifting
     * it into OpenAI-style content parts when the row has attachments.
     * Images ride as {@code image_url} parts (JCLAW-25); audio rides as
     * {@code input_audio} parts (JCLAW-132); other files fall through
     * as bracketed filename references inside the text part. Plain-text
     * turns without attachments still emit the compact
     * {@code {role,content:"..."}} shape; the provider registry's shared
     * serializer routes either form correctly.
     *
     * <p>Exposed as {@code public} so the unit test
     * {@code VisionAudioAssemblyTest} can exercise the content-part
     * assembly directly — Play 1.x pins tests to the default package,
     * so package-private access is unreachable from the test.
     */
    public static ChatMessage userMessageFor(Message msg) {
        // Default behavior preserves the pre-JCLAW-165 input_audio shape;
        // audio-capable models still go through this overload from
        // buildMessages and from any caller that wants the Telegram
        // happy-path (Gemini accepting OGG Opus natively).
        return userMessageFor(msg, true);
    }

    /**
     * JCLAW-165 capability-aware overload. {@code supportsAudio=true}
     * emits the OpenAI {@code input_audio} content part for each audio
     * attachment; {@code supportsAudio=false} emits a text part
     * containing the cached transcript (or a clear "could not be
     * transcribed" fallback note when the transcript field is
     * null/empty).
     *
     * <p>This method is pure with respect to async work: it reads the
     * {@link models.MessageAttachment#transcript} field as-is. The
     * caller is responsible for awaiting any in-flight
     * {@link PendingTranscripts} future and persisting the result
     * before calling with {@code supportsAudio=false} —
     * {@link #applyTranscriptsForCapability} handles that outside any
     * blocking JPA transaction.
     */
    public static ChatMessage userMessageFor(Message msg, boolean supportsAudio) {
        // Vision-capable by default: images ride as image_url parts, preserving
        // the pre-JCLAW-215 shape for every caller that doesn't opt into the
        // caption fallback.
        return userMessageFor(msg, supportsAudio, true);
    }

    /**
     * JCLAW-215 capability-aware overload covering both modalities.
     * {@code supportsVision=true} emits an {@code image_url} content part for
     * each image attachment (JCLAW-25); {@code supportsVision=false} emits the
     * image's cached {@link models.MessageAttachment#caption} as a text block
     * (or a clear "description unavailable" fallback note when the caption is
     * null/blank), exactly mirroring the audio transcript downgrade.
     *
     * <p>Like the audio path this method is pure with respect to async work: it
     * reads the {@code caption} field as-is. The caller is responsible for
     * having computed and persisted captions before calling with
     * {@code supportsVision=false} — {@link #applyCaptionsForCapability} runs
     * the (slow) caption model outside any blocking JPA transaction first.
     * For a turn with no agent ({@link MediaAccess#ALL}).
     */
    public static ChatMessage userMessageFor(Message msg, boolean supportsAudio, boolean supportsVision) {
        return userMessageFor(msg, supportsAudio, supportsVision, MediaAccess.ALL);
    }

    /** {@link #userMessageFor(Message, boolean, boolean)} for an agent that takes media as {@code access} says. */
    public static ChatMessage userMessageFor(Message msg, boolean supportsAudio, boolean supportsVision,
                                             MediaAccess access) {
        var atts = attachmentsOf(msg);
        if (atts.isEmpty()) {
            return ChatMessage.user(msg.content);
        }

        var text = msg.content == null ? "" : msg.content;
        var fileNotes = collectFileNotes(atts, access);
        // Transcript blocks for the !supportsAudio branch ride INSIDE the
        // text part so the LLM sees one cohesive prompt rather than fragmented
        // text + transcript. Append after the user's typed content (if any).
        var transcriptBlocks = supportsAudio ? "" : collectTranscriptBlocks(atts, access);
        // Caption blocks (JCLAW-215) ride in the text part the same way for the
        // !supportsVision branch, so a text-only model "sees" the image as a
        // description instead of an image_url part it can't accept.
        var captionBlocks = supportsVision ? "" : collectCaptionBlocks(atts, access);
        // Counterpart to the two blocks above, which carry the file's path but are
        // suppressed exactly when the model can consume that medium itself. A spoken
        // utterance's WAV dies with its voice session, so naming it would cite a path
        // that is about to vanish.
        var media = new ArrayList<Map<String, Object>>();
        var missingImages = addMediaParts(media, atts, supportsAudio, supportsVision);
        var mediaPaths = collectMediaPathNotes(atts, missingImages,
                supportsAudio && !(text.isBlank() && inVoiceSession(msg)), supportsVision, access);
        var combinedText = text + fileNotes + transcriptBlocks + captionBlocks + mediaPaths;
        STORED_TEXT.put(combinedText, text.length());

        var parts = new ArrayList<Map<String, Object>>();
        if (!combinedText.isBlank()) {
            parts.add(Map.of("type", "text", "text", combinedText));
        }
        parts.addAll(media);
        var message = new ChatMessage(MessageRole.USER.value, parts, null, null, null);
        if (msg.id != null && carriesMedia(message)) {
            WITH_MEDIA.put(message, new WithMedia(msg.id, imageIdsOf(atts), supportsVision, audioIdsOf(atts),
                    supportsAudio, null, 0, false));
        }
        return message;
    }

    /**
     * {@code msg}'s attachments. In most paths Play's enhancer installs a Hibernate lazy proxy on the field;
     * VisionAudioAssemblyTest saw it null after direct entity manipulation, so the explicit query is cheap insurance.
     */
    private static List<MessageAttachment> attachmentsOf(Message msg) {
        return msg.attachments != null ? msg.attachments : MessageAttachment.findByMessage(msg);
    }

    private static List<Long> imageIdsOf(List<MessageAttachment> atts) {
        return atts.stream().filter(MessageAttachment::isImage).map(a -> a.id).toList();
    }

    private static List<Long> audioIdsOf(List<MessageAttachment> atts) {
        return atts.stream().filter(MessageAttachment::isAudio).map(a -> a.id).toList();
    }

    /**
     * {@code request} as {@code model} is sent it: each user message this class built with images, audio or video that
     * {@code model} does not take, rebuilt as for {@code model}. Images go as their captions, audio as its transcript,
     * and a video as {@link VideoUnderstandingDispatcher#dispatchAsFrames} gives it to a model with vision, or as
     * {@link VideoUnderstandingDispatcher#dispatchAsText} gives it to one without; a missing caption, transcript or
     * summary is made or awaited first, and the message is shortened as {@link ToolResultPruner} shortened the one sent.
     * A message whose row is gone keeps its text and the parts {@code model} takes, each run of the others replaced by a
     * note saying what was lost. {@code request} itself when {@code model} takes all it holds.
     *
     * @param model as its provider lists it; null for a model it does not list, which is sent no media
     * @throws IllegalStateException when the thread is interrupted while it awaits a transcript
     */
    public static List<ChatMessage> forModel(List<ChatMessage> request, @Nullable ModelInfo model) {
        return forModel(request, model, MediaAccess.ALL);
    }

    /** {@link #forModel(List, ModelInfo)} for an agent that takes media as {@code access} says. */
    public static List<ChatMessage> forModel(List<ChatMessage> request, @Nullable ModelInfo model,
                                             MediaAccess access) {
        var takes = Takes.of(model);
        var found = new LinkedHashMap<Integer, WithMedia>();
        IntStream.range(0, request.size()).forEach(i -> {
            var withMedia = WITH_MEDIA.getIfPresent(request.get(i));
            if (withMedia != null && !takes.allOf(request.get(i).content())) found.put(i, withMedia);
        });
        if (found.isEmpty()) return request;
        // Phase 1 (no Tx): the transcripts in flight, and the caption and video models.
        if (!takes.audio() && access.switches().transcription() && !awaitPendingTranscripts(found.entrySet().stream()
                .filter(e -> e.getValue().audioAsAudio())
                .map(e -> new AudioBearer(e.getKey(), e.getValue().msgId(), e.getValue().audioAttachmentIds()))
                .toList())) {
            // A Tx on an interrupted thread can close the H2 file channel.
            throw new IllegalStateException("interrupted while awaiting a transcript");
        }
        if (!takes.vision() && access.switches().captions()) {
            ensureCaptions(found.entrySet().stream()
                    .filter(e -> e.getValue().imagesAsPixels())
                    .map(e -> new ImageBearer(e.getKey(), e.getValue().msgId(), e.getValue().imageAttachmentIds()))
                    .toList());
        }
        var videoParts = new HashMap<Integer, Map<Long, List<Map<String, Object>>>>();
        found.forEach((index, withMedia) -> {
            var videos = withMedia.videos();
            if (videos != null) videoParts.put(index, videos.partsFor(takes, access));
        });
        return Tx.run(() -> {
            var rewritten = new ArrayList<>(request);
            found.forEach((index, withMedia) -> rewritten.set(index,
                    rebuiltFor(takes, access, request.get(index), withMedia, videoParts.get(index))));
            return rewritten;
        });
    }

    /**
     * {@link #forModel}'s version of {@code sent}, which {@code withMedia} describes; inside a Tx. It is rebuilt again
     * for a later model that takes less, as a side question's fallback is sent the request refitted for its first model.
     */
    private static ChatMessage rebuiltFor(Takes model, MediaAccess access, ChatMessage sent, WithMedia withMedia,
                                          @Nullable Map<Long, List<Map<String, Object>>> videoParts) {
        var msg = (Message) Message.findById(withMedia.msgId());
        ChatMessage rebuilt;
        if (msg == null) {
            rebuilt = withMediaUnavailable(model, access, sent, withMedia);
        } else {
            rebuilt = spliceVideoParts(userMessageFor(msg, withMedia.audioAsAudio() && model.audio(),
                    withMedia.imagesAsPixels() && model.vision(), access),
                    videoParts == null ? null : flatten(videoParts));
            if (withMedia.previewChars() > 0) {
                rebuilt = ToolResultPruner.previewed(rebuilt, withMedia.previewChars(), withMedia.previewRetrievable());
            }
        }
        if (carriesMedia(rebuilt)) WITH_MEDIA.put(rebuilt, withMedia.sentTo(model, videoParts));
        return rebuilt;
    }

    /**
     * {@code sent} with each run of the parts {@code model} does not take replaced by one note saying whether an image,
     * a video or audio was lost: the upload's images lead its image parts, and its videos' frames follow.
     */
    @SuppressWarnings("unchecked")
    private static ChatMessage withMediaUnavailable(Takes model, MediaAccess access, ChatMessage sent,
                                                    WithMedia withMedia) {
        var uploadImages = withMedia.imagesAsPixels() ? withMedia.imageAttachmentIds().size() : 0;
        var imageNote = access.picturesAtAll() ? IMAGE_UNAVAILABLE : PICTURES_NOT_VIEWED;
        var audioNote = access.audioAtAll() ? AUDIO_UNAVAILABLE : AUDIO_NOT_HEARD;
        var videoNote = access.videoAtAll() ? VIDEO_UNAVAILABLE : VIDEO_NOT_VIEWED;
        var parts = new ArrayList<Map<String, Object>>();
        var images = 0;
        String lastNote = null;
        if (sent.content() instanceof List<?> list) {
            for (var p : list) {
                if (model.part(p)) {
                    parts.add((Map<String, Object>) p);
                    lastNote = null;
                    continue;
                }
                var note = switch (String.valueOf(((Map<?, ?>) p).get("type"))) {
                    case "image_url" -> images++ < uploadImages ? imageNote : videoNote;
                    case "input_audio" -> audioNote;
                    default -> videoNote;
                };
                if (!note.equals(lastNote)) parts.add(Map.of("type", "text", "text", note));
                lastNote = note;
            }
        }
        return new ChatMessage(MessageRole.USER.value, parts, null, null, null);
    }

    /** Whether {@code message} carries a part some model does not take: an image, a clip or audio. */
    private static boolean carriesMedia(ChatMessage message) {
        return !Takes.NONE.allOf(message.content());
    }

    /**
     * {@code copy}, {@code original} with its stored text shortened past {@code thresholdChars}, keeps its media, so
     * {@link #forModel} rebuilds it too, shortened alike and naming its handle only when {@code retrievable}.
     */
    static void carryMedia(ChatMessage original, ChatMessage copy, int thresholdChars, boolean retrievable) {
        var withMedia = WITH_MEDIA.getIfPresent(original);
        if (withMedia != null) WITH_MEDIA.put(copy, withMedia.shortenedPast(thresholdChars, retrievable));
    }

    /**
     * FILE-kind attachments are surfaced to the LLM as a filename +
     * workspace path it can read via the filesystem tool. Images, audio,
     * and video ride as structured content parts elsewhere (video via
     * {@link #applyVideoForCapability}, JCLAW-224), so they skip this branch.
     */
    private static String collectFileNotes(List<MessageAttachment> atts, MediaAccess access) {
        var fileNotes = new StringBuilder();
        for (var a : atts) {
            if (a.isImage() || a.isAudio() || a.isVideo()) continue;
            if (!access.filesOpenable()) {
                fileNotes.append('\n').append(FILE_NOT_OPENED.formatted(a.originalFilename));
                continue;
            }
            fileNotes.append("\n[Attached file: ")
                    .append(a.originalFilename)
                    .append(" — in your workspace at \"")
                    .append(AttachmentService.workspaceRelativePath(a))
                    .append('"').append(FILE_NOT_SEEN);
        }
        return fileNotes.toString();
    }

    /**
     * Build the {@code [Voice note transcription: ...]} blocks for the
     * !supportsAudio branch. Missing/blank transcripts fall back to a
     * "transcription unavailable" note that preserves the user's
     * original filename.
     *
     * <p>Both shapes carry the audio's workspace-relative path (JCLAW-561),
     * symmetric with {@link #collectCaptionBlocks}: without it the model has
     * no way to know the audio exists as a file, and answers "I only receive
     * the transcribed text" to any file-management request about it.
     *
     * <p>With transcription off, or no engine set, an agent whose model does not hear audio is told plainly that it
     * cannot, so it tells the sender rather than asking for the file again (JF-1159); that note leaves out
     * {@code diarize_audio}, which would transcribe it.
     */
    private static String collectTranscriptBlocks(List<MessageAttachment> atts, MediaAccess access) {
        var transcriptBlocks = new StringBuilder();
        for (var a : atts) {
            if (!a.isAudio()) continue;
            var transcript = a.transcript;
            var path = AttachmentService.workspaceRelativePath(a);
            var fileNote = " (the audio file"
                    + (a.originalFilename != null ? " \"" + a.originalFilename + "\"" : "")
                    + " is in your workspace at \"" + path
                    + "\" — manage it with the documents/filesystem tools, or use diarize_audio to "
                    + "identify speakers or enroll this voice)";
            // A transcript stored on the row, made for another agent or before transcription went off, is not this one's.
            if (access.switches().transcription() && transcript != null && !transcript.isBlank()) {
                transcriptBlocks.append("\n\n[Voice note transcription: ")
                        .append(transcript.trim())
                        .append(fileNote)
                        .append("]");
            } else if (!access.audioAtAll()) {
                transcriptBlocks.append("\n\n[Voice note")
                        .append(a.originalFilename != null ? " \"" + a.originalFilename + "\"" : "")
                        .append(AUDIO_SENT_NOT_HEARD)
                        .append(path)
                        .append("\", which you can move/copy/send with the documents or filesystem tools]");
            } else {
                transcriptBlocks.append("\n\n[Voice note ")
                        .append(a.originalFilename != null ? a.originalFilename : "unnamed")
                        .append(": transcription unavailable")
                        .append(fileNote)
                        .append("]");
            }
        }
        return transcriptBlocks.toString();
    }

    private static boolean inVoiceSession(Message msg) {
        return msg.conversation != null && ChannelType.VOICE.value.equals(msg.conversation.channelType);
    }

    /**
     * Workspace paths for the images and audio the model receives natively, and for every video: no form a video is sent
     * in says where its file is, so a model could not name it to a tool, {@code subagent_spawn} included (JF-1006).
     * Never the original filename — {@code mixedAttachmentsEmitOrderedContentParts} pins that a
     * natively-carried file's name stays out of the text part; the stored leaf is a
     * UUID, so the path itself is safe.
     *
     * <p>A turn with no tool that opens files gets the path alone, which the owner's can still hand to a subagent. A
     * file deleted from the workspace keeps its row, and gets no note, but for one of {@code missingImages}: without a
     * word on it, a message that was only that picture would be sent empty.
     */
    private static String collectMediaPathNotes(List<MessageAttachment> atts, List<MessageAttachment> missingImages,
                                                boolean includeAudio, boolean includeImage, MediaAccess access) {
        var notes = new StringBuilder();
        for (var a : atts) {
            if (missingImages.contains(a)) {
                notes.append("\n[The image sent here as \"").append(AttachmentService.workspaceRelativePath(a))
                        .append("\" is no longer in your workspace, so you cannot see it]");
                continue;
            }
            if (a.deleted) continue;
            String file;
            String tools;
            if (a.isImage() && includeImage) {
                file = "image above";
                tools = "printer, documents or filesystem";
            } else if (a.isAudio() && includeAudio) {
                file = "audio above";
                tools = "documents, filesystem or diarize_audio";
            } else if (a.isVideo()) {
                file = "video sent here";
                tools = "documents or filesystem";
            } else {
                continue;
            }
            notes.append("\n[The ").append(file).append(" is in your workspace at \"")
                    .append(AttachmentService.workspaceRelativePath(a)).append('"');
            if (access.filesOpenable()) notes.append(" — use that path with the ").append(tools).append(" tools");
            notes.append(']');
        }
        return notes.toString();
    }

    /**
     * Build the {@code [Image description ...]} blocks for the !supportsVision branch (JCLAW-215).
     * Each block carries the auto-generated caption (the only representation a non-vision model can
     * use — it can't read the raw bytes) <b>plus the image's workspace-relative path</b>, so the
     * agent can still file-manage it (move / copy / forward via the documents or filesystem tools)
     * with a path that actually resolves — instead of guessing one and tripping the containment
     * guard. Missing/blank captions fall back to a note that preserves the original filename and
     * the same workspace path — symmetric with {@link #collectTranscriptBlocks}. With captions off, or
     * no caption model set, that note says the agent cannot view pictures, so it tells the sender rather
     * than asking for the picture again; a caption the set model failed to make leaves it free to ask.
     */
    private static String collectCaptionBlocks(List<MessageAttachment> atts, MediaAccess access) {
        var captionBlocks = new StringBuilder();
        for (var a : atts) {
            if (!a.isImage()) continue;
            var path = AttachmentService.workspaceRelativePath(a);
            var caption = a.caption;
            // A caption stored on the row, made for another agent or before captions went off, is not this agent's.
            if (access.switches().captions() && caption != null && !caption.isBlank()) {
                captionBlocks.append("\n\n[Image description: ")
                        .append(caption.trim())
                        .append(" (auto-generated — you cannot read the image contents directly, so treat this description as your own observation of the image and answer from it; do not tell the user you cannot see images. The file is in your workspace at \"")
                        .append(path)
                        .append("\", which you can move/copy/send with the documents or filesystem tools)]");
            } else if (!access.picturesAtAll()) {
                captionBlocks.append("\n\n[Image")
                        .append(a.originalFilename != null ? " \"" + a.originalFilename + "\"" : "")
                        .append(PICTURE_SENT_NOT_VIEWED)
                        .append(path)
                        .append("\", which you can move/copy/send with the documents or filesystem tools]");
            } else {
                captionBlocks.append("\n\n[Image: auto-description unavailable")
                        .append(a.originalFilename != null ? " for \"" + a.originalFilename + "\"" : "")
                        .append(" — you cannot read the image contents directly; the file is in your workspace at \"")
                        .append(path)
                        .append("\", which you can move/copy/send with the documents or filesystem tools]");
            }
        }
        return captionBlocks.toString();
    }

    /**
     * Append {@code image_url} parts for every image attachment when the active
     * model supports vision (else the image rode as a caption text block via
     * {@link #collectCaptionBlocks}), plus {@code input_audio} parts for every
     * audio attachment when the active model supports audio.
     *
     * @return the images left out because their file can't be read
     */
    private static List<MessageAttachment> addMediaParts(List<Map<String, Object>> parts,
                                                         List<MessageAttachment> atts,
                                                         boolean supportsAudio, boolean supportsVision) {
        var missingImages = new ArrayList<MessageAttachment>();
        for (var a : atts) {
            if (a.isImage() && supportsVision) {
                try {
                    parts.add(Map.of(
                            "type", "image_url",
                            "image_url", Map.of("url", AttachmentService.readAsDataUrl(a))));
                } catch (WorkspaceFiles.WorkspaceRefusedException e) {
                    Logger.warn("VisionAudioAssembler: image part skipped for %s (%s)",
                            a.uuid, e.getMessage());
                } catch (UncheckedIOException | SecurityException e) {
                    // The agent can move or delete the file, and every later turn builds this message again.
                    Logger.warn("VisionAudioAssembler: image part skipped for %s (%s)",
                            a.uuid, e.getMessage());
                    missingImages.add(a);
                }
            } else if (a.isAudio() && supportsAudio) {
                // JCLAW-654 follow-up: NEVER ship raw PCM — a multi-minute
                // WAV as base64 exceeds provider request limits and the
                // call just retries out. LlmAudio transcodes once to mono
                // MP3 and caches beside the attachment.
                try {
                    var prepared = LlmAudio.prepare(a);
                    var inner = new LinkedHashMap<String, Object>();
                    inner.put("data", prepared.base64());
                    if (!prepared.format().isEmpty()) inner.put("format", prepared.format());
                    parts.add(Map.of("type", "input_audio", "input_audio", inner));
                } catch (IOException | SecurityException e) {
                    Logger.warn("VisionAudioAssembler: audio part skipped for %s (%s)",
                            a.uuid, e.getMessage());
                }
            }
        }
        return missingImages;
    }

    /**
     * JCLAW-165 outside-Tx helper: when the active model lacks
     * {@code supportsAudio}, await any in-flight transcripts for the
     * messages identified by {@code audioBearers}, then rebuild those
     * user messages as text-with-transcript via
     * {@link #userMessageFor(models.Message, boolean) userMessageFor(msg, false)}.
     *
     * <p>Awaits run on the calling (typically virtual) thread with a
     * bounded timeout per future. The dispatcher in
     * {@link services.ConversationService} also persists the transcript
     * to {@link models.MessageAttachment#transcript} on success, so the
     * fresh re-fetch inside {@code userMessageFor} sees the field
     * populated. Failed/timed-out futures leave the field NULL and the
     * fallback note carries the user's original filename.
     *
     * <p>Returns {@code messages} unchanged when {@code supportsAudio}
     * is true or {@code audioBearers} is empty — the audio-capable
     * happy path keeps zero added latency.
     */
    static List<ChatMessage> applyTranscriptsForCapability(
            List<ChatMessage> messages, List<AudioBearer> audioBearers, boolean supportsAudio, MediaAccess access) {
        if (supportsAudio || audioBearers == null || audioBearers.isEmpty()) return messages;

        // Phase 1 (no Tx): await each in-flight future. Bounded timeout
        // protects against a stuck Whisper from blocking the LLM call
        // indefinitely. With transcription off no transcript is read, so none is waited for.
        if (access.switches().transcription() && !awaitPendingTranscripts(audioBearers)) return messages;

        // Phase 2 (fresh Tx): refetch each affected message + rebuild.
        return Tx.run(() -> {
            var rewritten = new ArrayList<>(messages);
            for (var b : audioBearers) {
                if (!holdsUserTurn(rewritten, b.chatMessageIndex())) continue;
                var msg = (Message) Message.findById(b.msgId());
                if (msg == null) continue;
                rewritten.set(b.chatMessageIndex(), userMessageFor(msg, false, true, access));
            }
            return rewritten;
        });
    }

    /**
     * JCLAW-1232: a bearer's slot is only writable while it still holds a USER turn. Compaction and
     * the context-window trim rebuild the list after hydration computed the index, so an unrebased
     * bearer would otherwise throw or overwrite an assistant/tool row.
     */
    private static boolean holdsUserTurn(List<ChatMessage> messages, int slot) {
        return slot >= 0 && slot < messages.size()
                && MessageRole.USER.value.equals(messages.get(slot).role());
    }

    /**
     * JCLAW-215 outside-Tx helper, the vision analog of
     * {@link #applyTranscriptsForCapability}: when the active model lacks
     * {@code supportsVision}, ensure every image attachment on the
     * {@code imageBearers} turns has a caption (computing + persisting any that
     * are missing via {@link services.caption.CaptionRouter}), then rebuild
     * those user messages as text-with-caption.
     *
     * <p>{@code supportsAudio} is threaded through so a message that carries
     * <i>both</i> a downgraded voice note and an image is rebuilt once with
     * both modalities resolved — the caption rewrite never clobbers a transcript
     * rewrite that {@link #applyTranscriptsForCapability} applied earlier in the
     * same chain.
     *
     * <p>The caption model call (cloud round-trip or in-JVM ONNX pass) runs in
     * {@link #ensureCaptions} with <b>no JPA transaction held</b>, matching the
     * codebase rule that slow model calls never occupy a pooled connection.
     * Returns {@code messages} unchanged when {@code supportsVision} is true or
     * {@code imageBearers} is empty — the vision-capable happy path pays zero
     * added latency.
     *
     * <p>Exposed as {@code public} (like {@link #userMessageFor}) so
     * {@code CaptionPipelineTest} can exercise the compute → persist → rewrite
     * orchestration directly — Play 1.x pins tests to the default package, so
     * package-private access is unreachable from the test.
     */
    public static List<ChatMessage> applyCaptionsForCapability(List<ChatMessage> messages,
                                                               List<ImageBearer> imageBearers, boolean supportsVision,
                                                               boolean supportsAudio) {
        return applyCaptionsForCapability(messages, imageBearers, supportsVision, supportsAudio, MediaAccess.ALL);
    }

    /** {@link #applyCaptionsForCapability(List, List, boolean, boolean)} for an agent that takes media as {@code access} says. */
    public static List<ChatMessage> applyCaptionsForCapability(List<ChatMessage> messages,
                                                               List<ImageBearer> imageBearers, boolean supportsVision,
                                                               boolean supportsAudio, MediaAccess access) {
        if (supportsVision || imageBearers == null || imageBearers.isEmpty()) return messages;

        // Phase 1 (no Tx during the model call): compute + persist any missing
        // caption so Phase 2's pure rebuild can read MessageAttachment.caption
        // as-is.
        if (access.switches().captions()) ensureCaptions(imageBearers);

        // Phase 2 (fresh Tx): refetch each affected message + rebuild as
        // text-with-caption (supportsVision=false), preserving the real
        // supportsAudio so a co-attached transcript downgrade survives.
        return Tx.run(() -> {
            var rewritten = new ArrayList<>(messages);
            for (var b : imageBearers) {
                if (!holdsUserTurn(rewritten, b.chatMessageIndex())) continue;
                var msg = (Message) Message.findById(b.msgId());
                if (msg == null) continue;
                rewritten.set(b.chatMessageIndex(), userMessageFor(msg, supportsAudio, false, access));
            }
            return rewritten;
        });
    }

    /**
     * JCLAW-224 outside-Tx orchestrator: for every user turn carrying a video attachment, route it
     * through {@link VideoUnderstandingDispatcher} (native-video / multi-image / text-summary,
     * chosen from {@code model}'s capabilities) and splice the resulting content parts into that turn.
     * {@code model} is the one the request goes to, as its provider lists it, null for one it does not
     * list; its audio and vision decide the rest of each rebuilt message too. {@code agent}'s own model
     * writes a new text summary's overview, and null writes one without.
     *
     * <p>Every strategy samples frames (ffmpeg) and text-summary additionally captions + summarizes, so the
     * dispatch runs in Phase 1 with NO JPA transaction held — matching the codebase rule that slow
     * subprocess/model calls never occupy a pooled connection. Phase 2 rebuilds the affected user
     * messages in a fresh Tx, re-deriving any caption/transcript downgrade (so a video co-attached
     * with a downgraded image / voice note survives) and appending the video parts.
     *
     * <p>Returns {@code messages} unchanged when {@code videoBearers} is empty — the no-video path
     * pays zero added latency. A per-attachment dispatch failure degrades to a short text note
     * rather than failing the whole turn.
     *
     * <p>Exposed as {@code public} (like {@link #applyCaptionsForCapability}) so the routing
     * functional test can drive it directly from the default test package.
     */
    public static List<ChatMessage> applyVideoForCapability(List<ChatMessage> messages,
                                                            List<VideoBearer> videoBearers, @Nullable Agent agent,
                                                            @Nullable ModelInfo model, MediaAccess access) {
        if (videoBearers == null || videoBearers.isEmpty()) return messages;
        var supportsAudio = model != null && model.supportsAudio();
        var supportsVision = model != null && model.supportsVision();

        // Phase 1 (no Tx during sampling/captioning): dispatch each video attachment to its strategy.
        var partsByMessage = dispatchVideoParts(videoBearers, att -> videoFor(att, model, agent, access), access);

        // Phase 2 (fresh Tx): rebuild each affected user message and append the video parts.
        return Tx.run(() -> {
            var rewritten = new ArrayList<>(messages);
            for (var b : videoBearers) {
                if (!holdsUserTurn(rewritten, b.chatMessageIndex())) continue;
                var msg = (Message) Message.findById(b.msgId());
                if (msg == null) {
                    rewritten.set(b.chatMessageIndex(), withVideosLost(rewritten.get(b.chatMessageIndex()), access));
                    continue;
                }
                var base = userMessageFor(msg, supportsAudio, supportsVision, access);
                var byVideo = partsByMessage.get(b.msgId());
                var spliced = spliceVideoParts(base, byVideo == null ? null : flatten(byVideo));
                if (byVideo != null && spliced != base && carriesMedia(spliced)) {
                    var atts = attachmentsOf(msg);
                    WITH_MEDIA.put(spliced, new WithMedia(msg.id, imageIdsOf(atts), supportsVision, audioIdsOf(atts),
                            supportsAudio, new Videos(byVideo), 0, false));
                }
                rewritten.set(b.chatMessageIndex(), spliced);
            }
            return rewritten;
        });
    }

    /**
     * {@code sent}, whose row is gone, with a note for its videos: it never held them, so {@link #forModel}, which leaves
     * the note a lost picture or recording gets, has none to replace.
     */
    private static ChatMessage withVideosLost(ChatMessage sent, MediaAccess access) {
        var noted = spliceVideoParts(sent, videoNote(access));
        var withMedia = WITH_MEDIA.getIfPresent(sent);
        if (withMedia != null) WITH_MEDIA.put(noted, withMedia);
        return noted;
    }

    /**
     * Phase 1 (no Tx held): dispatch every bearer's video attachments to their interpretation
     * strategy, accumulating each attachment's content parts keyed by the bearer's message id. Keyed by id rather
     * than slot index so dispatch and splice stay paired when the list was rebuilt under the bearers
     * (JCLAW-1232).
     */
    private static Map<Long, Map<Long, List<Map<String, Object>>>> dispatchVideoParts(
            List<VideoBearer> videoBearers, Function<MessageAttachment, List<Map<String, Object>>> dispatch,
            MediaAccess access) {
        var partsByMessage = new HashMap<Long, Map<Long, List<Map<String, Object>>>>();
        for (var b : videoBearers) {
            var byVideo = new LinkedHashMap<Long, List<Map<String, Object>>>();
            for (var attId : b.videoAttachmentIds()) byVideo.put(attId, videoParts(attId, dispatch, access));
            partsByMessage.put(b.msgId(), byVideo);
        }
        return partsByMessage;
    }

    /**
     * No Tx held: {@code video}'s parts for {@code model}. With the agent's video interpretation off, only a model that
     * takes the clip whole is sent it, any other a note, and neither the clip nor its frames reach the video or caption
     * model (JF-1160).
     */
    private static List<Map<String, Object>> videoFor(MessageAttachment video, @Nullable ModelInfo model,
                                                      @Nullable Agent agent, MediaAccess access) {
        if (access.switches().videoInterpretation()) return VideoUnderstandingDispatcher.dispatch(video, model, agent);
        var whole = VideoUnderstandingDispatcher.wholeClipOrNull(video, model);
        return whole != null ? whole : videoNote(access);
    }

    /** A video the model is not sent: the agent's video interpretation is off, or the video's message is gone. */
    private static List<Map<String, Object>> videoNote(MediaAccess access) {
        return List.of(Map.of("type", "text", "text", access.videoAtAll() ? VIDEO_UNAVAILABLE : VIDEO_NOT_VIEWED));
    }

    /**
     * No Tx held: {@code dispatch}'s parts for the video attachment {@code attId}, none when its row is gone. A failure
     * degrades to a short text note rather than failing the turn, which tells an agent that cannot view videos at all
     * so.
     */
    private static List<Map<String, Object>> videoParts(Long attId,
                                                        Function<MessageAttachment, List<Map<String, Object>>> dispatch,
                                                        MediaAccess access) {
        var att = Tx.run(() -> (MessageAttachment) MessageAttachment.findById(attId));
        if (att == null) return List.of();
        try {
            return dispatch.apply(att);
        } catch (RuntimeException e) {
            EventLogger.warn("video", "Video understanding failed for attachment %d: %s".formatted(attId, e.getMessage()));
            return List.of(Map.of("type", "text", "text", access.videoAtAll() ? VIDEO_UNINTERPRETED : VIDEO_NOT_VIEWED));
        }
    }

    private static List<Map<String, Object>> flatten(Map<Long, List<Map<String, Object>>> byVideo) {
        return byVideo.values().stream().flatMap(List::stream).toList();
    }

    /**
     * Append the dispatched video content parts to a base user message.
     *
     * <p>The dedicated-model and text-summary strategies produce pure <b>prose</b> (text parts); the
     * native-video and multi-image strategies produce {@code video_url}/{@code image_url} parts. When
     * EVERY part (base + spliced) is text — the dedicated-model / text-summary case onto a text-only
     * turn — the result is flattened to a plain {@code content} STRING: a text-only chat model (e.g.
     * kimi via ollama-cloud) reads string content reliably but silently ignores an all-text
     * content-parts array, dropping the interpretation. A single non-text part keeps the parts-array
     * form (which the video/vision-capable models that produce those parts do handle). Note the base
     * of a text-only turn is itself an all-text parts array, so the discriminator is "are all parts
     * text", not "is the base a String".
     */
    @SuppressWarnings("unchecked")
    private static ChatMessage spliceVideoParts(ChatMessage base,
                                                @Nullable List<Map<String, Object>> videoParts) {
        if (videoParts == null || videoParts.isEmpty()) return base;

        var parts = new ArrayList<Map<String, Object>>();
        if (base.content() instanceof List<?> list) {
            parts.addAll(list.stream().map(p -> (Map<String, Object>) p).toList());
        } else if (base.content() instanceof String s && !s.isBlank()) {
            parts.add(Map.of("type", "text", "text", s));
        }
        parts.addAll(videoParts);

        if (parts.stream().allMatch(p -> "text".equals(p.get("type")))) {
            var sb = new StringBuilder();
            for (var p : parts) {
                if (!sb.isEmpty()) sb.append("\n\n");
                sb.append(p.get("text"));
            }
            var merged = sb.toString();
            // The video text is no row's, so only a first part this class recorded leaves a stored prefix.
            STORED_TEXT.put(merged, parts.getFirst().get("text") instanceof String first
                    ? Math.max(storedTextLength(first), 0) : 0);
            return new ChatMessage(MessageRole.USER.value, merged, null, null, null);
        }
        return new ChatMessage(MessageRole.USER.value, parts, null, null, null);
    }

    /**
     * For each image attachment lacking a caption, fetch its bytes inside a
     * short Tx, run the configured caption backend outside any Tx, then persist
     * the result. No-op when no caption backend is configured — the assembler's
     * "description unavailable" fallback note then carries the filename.
     */
    private static void ensureCaptions(List<ImageBearer> imageBearers) {
        var svc = CaptionRouter.configuredService().orElse(null);
        if (svc == null) return;
        for (var b : imageBearers) {
            for (var attId : b.imageAttachmentIds()) {
                captionOne(svc, attId);
            }
        }
    }

    /**
     * Caption a single attachment: skip if already captioned; otherwise read its
     * data URL in a short Tx, run the (slow) model with no connection held, and
     * persist. Any failure is logged and swallowed — the fallback note covers it.
     */
    private static void captionOne(ImageCaptionService svc, Long attId) {
        String dataUrl;
        try {
            dataUrl = Tx.run(() -> {
                var att = (MessageAttachment) MessageAttachment.findById(attId);
                if (att == null || (att.caption != null && !att.caption.isBlank())) return null;
                return AttachmentService.readAsDataUrl(att);
            });
        } catch (WorkspaceFiles.WorkspaceRefusedException e) {
            EventLogger.warn("caption", "Captioning skipped for attachment %d: %s".formatted(attId, e.getMessage()));
            return;
        }
        if (dataUrl == null) return; // missing row, or already captioned

        String caption;
        try {
            caption = svc.captionDataUrl(dataUrl);
        } catch (RuntimeException e) {
            EventLogger.warn("caption", "Captioning failed for attachment %d: %s".formatted(attId, e.getMessage()));
            return;
        }
        if (caption == null || caption.isBlank()) return;

        final var resolved = caption.trim();
        Tx.run(() -> {
            var att = (MessageAttachment) MessageAttachment.findById(attId);
            if (att != null) {
                att.caption = resolved;
                att.save();
            }
            return null;
        });
    }

    /**
     * Await each in-flight transcript future; the dispatcher resolves a failed transcription with the empty-string
     * sentinel, not an exception. A timeout, an {@link ExecutionException} caused by {@link TimeoutException}, is
     * logged and leaves the entry in {@link PendingTranscripts}; any other exceptional completion consumes it. Returns
     * {@code false} when interrupted, which leaves the entry too, so the caller can bail out without rewriting.
     */
    private static boolean awaitPendingTranscripts(List<AudioBearer> audioBearers) {
        for (var b : audioBearers) {
            for (var attId : b.audioAttachmentIds()) {
                if (!awaitOneTranscript(attId)) return false;
            }
        }
        return true;
    }

    /**
     * Await one transcript future. Returns {@code false} on interrupt.
     */
    private static boolean awaitOneTranscript(Long attId) {
        var future = PendingTranscripts.lookup(attId);
        if (future.isEmpty()) return true;
        try {
            // A resolved value (transcript or the empty-string failure
            // sentinel) has now been read under the single-reader
            // contract, so evict the entry to bound heap growth
            // (JCLAW-405). Timeout leaves the still-unresolved future in
            // the map; interrupt bails before consuming.
            // orTimeout's delay runs on the JDK's scheduler, so this thread parks untimed (JDK-8373224); the copy
            // keeps the timeout off the future the dispatcher completes.
            future.orElseThrow().copy().orTimeout(TRANSCRIPT_AWAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS).get();
            PendingTranscripts.consume(attId);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof TimeoutException) {
                EventLogger.warn("transcription",
                        "Transcript await timeout for attachment %d after %ds"
                                .formatted(attId, TRANSCRIPT_AWAIT_TIMEOUT_SECONDS));
            } else {
                // The dispatcher's silent-failure contract means this
                // shouldn't fire, but treat any surprise as "use the
                // fallback note." The future resolved exceptionally, so
                // it is safe to evict here too.
                PendingTranscripts.consume(attId);
            }
        }
        return true;
    }
}
