import agents.MediaAccess;
import agents.MediaSwitches;
import agents.ToolResultPruner;
import agents.VisionAudioAssembler;
import llm.LlmTypes.ChatMessage;
import llm.LlmTypes.ModelInfo;
import llm.LlmTypes.ToolDef;
import models.Agent;
import models.Conversation;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.db.jpa.JPA;
import play.test.Fixtures;
import services.AgentService;
import services.AttachmentService;
import services.transcription.PendingTranscripts;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Exercises {@code agents.VisionAudioAssembler.userMessageFor} — the content-part assembler
 * that lifts a stored user turn into an OpenAI-compatible
 * {@code content: [...]} array when attachments are present (JCLAW-25 for
 * images, JCLAW-132 for audio). Play 1.x pins tests to the default package,
 * which is why the assembler is exposed as {@code public} rather than
 * package-private.
 */
class VisionAudioAssemblyTest extends TransactionalUnitTest {

    private Agent agent;
    private Conversation conversation;
    private Message message;

    @BeforeEach
    void setUp() {
        Fixtures.deleteDatabase();
        agent = new Agent();
        agent.name = "assembly-agent-" + UUID.randomUUID().toString().substring(0, 6);
        agent.modelProvider = "openrouter";
        agent.modelId = "google/gemini-3-flash-preview";
        agent.save();

        conversation = new Conversation();
        conversation.agent = agent;
        conversation.channelType = "web";
        conversation.peerId = "tester";
        conversation.save();

        message = new Message();
        message.conversation = conversation;
        message.role = MessageRole.USER.value;
        message.content = "what's in these?";
        message.save();
    }

    @Test
    void audioAttachmentBecomesInputAudioContentPart() throws Exception {
        persistAttachment("clip.mp3", "audio/mpeg",
                MessageAttachment.KIND_AUDIO, new byte[]{1, 2, 3, 4, 5});

        // Re-fetch through Hibernate so the assembler exercises the same
        // code path production uses (buildMessages → Message.findRecent →
        // userMessageFor). The null-guard inside userMessageFor handles
        // Play's enhancer quirk where attachments lands as null rather than
        // a lazy PersistentList proxy; explicitly populating the collection
        // here would mask that production path.
        var fresh = Message.<Message>findById(message.id);

        var chatMsg = VisionAudioAssembler.userMessageFor(fresh);
        assertTrue(chatMsg.content() instanceof List,
                "multimodal turn must emit a content-parts list, not a string");
        var parts = (List<?>) chatMsg.content();

        var audioPart = firstPartOfType(parts, "input_audio");
        assertNotNull(audioPart, "an input_audio content part must be emitted for AUDIO kind");
        var inner = (Map<?, ?>) audioPart.get("input_audio");
        assertEquals("AQIDBAU=", inner.get("data"),
                "data field should be bare base64 of the five bytes on disk");
        assertEquals("mp3", inner.get("format"),
                "format should derive from audio/mpeg via Play's mime-types properties");

        // Was byte-equality, which held only because this branch appended nothing —
        // the !supportsAudio branch has always injected a transcript block with a path.
        // The real invariant is that the audio's own filename stays out of the text.
        var textPart = firstPartOfType(parts, "text");
        assertNotNull(textPart);
        var text = (String) textPart.get("text");
        assertTrue(text.startsWith("what's in these?"), text);
        assertFalse(text.contains("clip.mp3"),
                "audio attachments must NOT inject filename references into the text: " + text);
        // The workspace path is deliberately present: without it an audio-capable
        // model can hear the recording and cannot name the file for any tool.
        assertTrue(text.contains("The audio above is in your workspace at"), text);
    }

    @Test
    void audioFormatDerivesFromSniffedMime() throws Exception {
        // audio/wav -> wav; tests that the reverse-lookup delegates to
        // play.libs.MimeTypes + application.conf rather than a hardcoded
        // MIME string match.
        persistAttachment("voice.wav", "audio/wav",
                MessageAttachment.KIND_AUDIO, new byte[]{9, 8, 7});

        var fresh = Message.<Message>findById(message.id);

        var chatMsg = VisionAudioAssembler.userMessageFor(fresh);
        var parts = (List<?>) chatMsg.content();
        var audioPart = firstPartOfType(parts, "input_audio");
        assertNotNull(audioPart);
        var inner = (Map<?, ?>) audioPart.get("input_audio");
        assertEquals("wav", inner.get("format"));
    }

    @Test
    void audioFormatResolvesTikaRegisteredWavAliases() throws Exception {
        // Tika sniffs WAV files as audio/vnd.wave (RFC 2361) or the legacy
        // audio/x-wav, never the de-facto audio/wav that Play's bundled
        // mime-types.properties uses. MimeExtensions.forMime must resolve
        // both Tika variants to the same "wav" format hint, otherwise the
        // OpenAI input_audio content part goes out without a format and
        // upstream providers silently drop the audio (JCLAW-132 live-bug
        // regression).
        persistAttachment("rfc.wav", "audio/vnd.wave",
                MessageAttachment.KIND_AUDIO, new byte[]{1, 2, 3});
        var fresh1 = Message.<Message>findById(message.id);
        var inner1 = (Map<?, ?>) firstPartOfType((List<?>) VisionAudioAssembler.userMessageFor(fresh1)
                .content(), "input_audio").get("input_audio");
        assertEquals("wav", inner1.get("format"),
                "audio/vnd.wave must alias to 'wav' format hint");

        // Reset the message's attachments for the legacy-x-wav case.
        setUp();
        persistAttachment("legacy.wav", "audio/x-wav",
                MessageAttachment.KIND_AUDIO, new byte[]{4, 5, 6});
        var fresh2 = Message.<Message>findById(message.id);
        var inner2 = (Map<?, ?>) firstPartOfType((List<?>) VisionAudioAssembler.userMessageFor(fresh2)
                .content(), "input_audio").get("input_audio");
        assertEquals("wav", inner2.get("format"),
                "audio/x-wav must alias to 'wav' format hint");
    }

    @Test
    void fileAttachmentStillRidesAsFilenameReference() throws Exception {
        persistAttachment("doc.pdf", "application/pdf",
                MessageAttachment.KIND_FILE, new byte[]{'p', 'd', 'f'});

        var fresh = Message.<Message>findById(message.id);

        var chatMsg = VisionAudioAssembler.userMessageFor(fresh);
        var parts = (List<?>) chatMsg.content();

        // No image_url or input_audio parts for a plain document.
        assertNull(firstPartOfType(parts, "image_url"));
        assertNull(firstPartOfType(parts, "input_audio"));

        var textPart = firstPartOfType(parts, "text");
        assertNotNull(textPart);
        var text = (String) textPart.get("text");
        assertTrue(text.contains("doc.pdf"),
                "FILE kind must surface the original filename in the text part: " + text);
        assertTrue(text.contains("[Attached file:"),
                "FILE kind must use the bracketed filename marker: " + text);
    }

    /** The model passes the note's path to the file tools, which look for it in the agent's workspace (JCLAW-1476). */
    @Test
    void theNoteOnAnAttachedFileGivesThePathTheFileToolsFindItAt() throws Exception {
        var att = persistAttachment("doc.pdf", "application/pdf", MessageAttachment.KIND_FILE, new byte[]{'p', 'd', 'f'});

        var text = fileTurnText(MediaAccess.ALL);

        assertEquals("what's in these?\n[Attached file: doc.pdf — in your workspace at \"" + workspacePath(att) + "\"]", text);
        var named = text.substring(text.indexOf('"') + 1, text.lastIndexOf('"'));
        assertEquals("pdf", Files.readString(AgentService.acquireWorkspacePath(agent.name, named)));
    }

    /** The agent's own commands can put a link there. */
    @Test
    void aRecordingWhoseFileIsNowALinkOutOfTheWorkspaceIsLeftOutOfTheTurn(@TempDir Path outside) throws Exception {
        var att = persistAttachment("voice.mp3", "audio/mpeg", MessageAttachment.KIND_AUDIO, new byte[]{1, 2});
        var file = AgentService.workspacePath(agent.name).resolve(workspacePath(att));
        Files.delete(file);
        Files.createSymbolicLink(file, Files.writeString(outside.resolve("key.txt"), "not the agent's"));

        var turn = VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id), true, true);

        assertEquals(List.of("text"), partTypes(turn));
    }

    // JF-1162, JF-1167: a turn with no tool that can open a file is told it cannot, in place of a path it could not use.

    @Test
    void aFileForATurnOfferingNoToolThatOpensFilesBecomesANoteThatItCannotOpenIt() throws Exception {
        persistAttachment("doc.pdf", "application/pdf", MessageAttachment.KIND_FILE, new byte[]{'p', 'd', 'f'});

        assertEquals("what's in these?\n" + "[Attached file: doc.pdf — you have no tool that can open files, so you cannot read it; tell the sender you"
                + " cannot open files rather than asking for it again]",
                fileTurnText(MediaAccess.forTurn(agent, tools("web_search"))));
    }

    @Test
    void aFileForATurnOfferingAnyOneToolThatOpensFilesKeepsItsPath() throws Exception {
        var att = persistAttachment("doc.pdf", "application/pdf", MessageAttachment.KIND_FILE, new byte[]{'p', 'd', 'f'});
        for (var open : MediaAccess.FILE_TOOLS) {
            assertEquals("what's in these?\n[Attached file: doc.pdf — in your workspace at \"" + workspacePath(att) + "\"]",
                    fileTurnText(MediaAccess.forTurn(agent, tools(open))), "only " + open + " offered");
        }
    }

    @Test
    void aPictureBesideAFileTheAgentCannotOpenKeepsItsOwnPart() throws Exception {
        var shot = persistAttachment("shot.png", "image/png", MessageAttachment.KIND_IMAGE,
                new byte[]{(byte) 0x89, 'P', 'N', 'G'});
        persistAttachment("doc.pdf", "application/pdf", MessageAttachment.KIND_FILE, new byte[]{'p', 'd', 'f'});

        var parts = (List<?>) VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id), true, true,
                MediaAccess.forTurn(agent, List.of())).content();

        assertEquals(List.of("text", "image_url"), parts.stream().map(p -> ((Map<?, ?>) p).get("type")).toList());
        assertEquals("what's in these?\n" + "[Attached file: doc.pdf — you have no tool that can open files, so you cannot read it; tell the sender you"
                + " cannot open files rather than asking for it again]\n[The image above is in your workspace at \""
                + AttachmentService.workspaceRelativePath(shot) + "\"]", firstPartOfType(parts, "text").get("text"));
    }

    @Test
    void mediaOnATurnWithNoToolThatOpensFilesGetsItsPathAndNoWordOfThoseTools() throws Exception {
        var shot = persistAttachment("shot.png", "image/png", MessageAttachment.KIND_IMAGE, new byte[]{1, 2, 3});
        var note = persistAttachment("voice.mp3", "audio/mpeg", MessageAttachment.KIND_AUDIO, new byte[]{1, 2});
        var clip = persistAttachment("clip.mp4", "video/mp4", MessageAttachment.KIND_VIDEO, new byte[]{1, 2, 3, 4});

        assertEquals("what's in these?\n[The image above is in your workspace at \"" + workspacePath(shot)
                + "\"]\n[The audio above is in your workspace at \"" + workspacePath(note)
                + "\"]\n[The video sent here is in your workspace at \"" + workspacePath(clip) + "\"]",
                fileTurnText(MediaAccess.forTurn(agent, tools("web_search"))));
        assertEquals("what's in these?\n[The image above is in your workspace at \"" + workspacePath(shot)
                + "\" — use that path with the printer, documents or filesystem tools]"
                + "\n[The audio above is in your workspace at \"" + workspacePath(note)
                + "\" — use that path with the documents, filesystem or diarize_audio tools]"
                + "\n[The video sent here is in your workspace at \"" + workspacePath(clip)
                + "\" — use that path with the documents or filesystem tools]",
                fileTurnText(MediaAccess.forTurn(agent, tools("filesystem"))));
    }

    @Test
    void aVideoDeletedFromTheWorkspaceIsNotSaidToBeThere() throws Exception {
        var gone = persistAttachment("gone.mp4", "video/mp4", MessageAttachment.KIND_VIDEO, new byte[]{1, 2, 3, 4});
        var kept = persistAttachment("kept.mp4", "video/mp4", MessageAttachment.KIND_VIDEO, new byte[]{1, 2, 3, 4});

        assertTrue(AttachmentService.markDeleted(gone));

        assertEquals("what's in these?\n[The video sent here is in your workspace at \"" + workspacePath(kept)
                + "\" — use that path with the documents or filesystem tools]", fileTurnText(MediaAccess.ALL));
    }

    /** The agent may move or delete a picture with the tools its path is given for. */
    @Test
    void aPictureNoLongerInTheWorkspaceIsNamedMissingAndTheOthersAreStillSent() throws Exception {
        var gone = persistAttachment("gone.png", "image/png", MessageAttachment.KIND_IMAGE, new byte[]{1, 2, 3});
        var kept = persistAttachment("kept.png", "image/png", MessageAttachment.KIND_IMAGE, new byte[]{4, 5, 6});
        Files.delete(AttachmentService.resolveOnDisk(gone));

        var parts = (List<?>) VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id), true, true,
                MediaAccess.ALL).content();

        assertEquals(List.of(
                Map.of("type", "text", "text", "what's in these?\n[The image sent here as \"" + workspacePath(gone)
                        + "\" is no longer in your workspace, so you cannot see it]\n[The image above is in your workspace at \""
                        + workspacePath(kept) + "\" — use that path with the printer, documents or filesystem tools]"),
                Map.of("type", "image_url", "image_url", Map.of("url", AttachmentService.readAsDataUrl(kept)))), parts);
    }

    @Test
    void aMessageThatWasOnlyAPictureStillSaysSomethingOnceThePictureIsDeleted() throws Exception {
        var gone = persistAttachment("gone.png", "image/png", MessageAttachment.KIND_IMAGE, new byte[]{1, 2, 3});
        message.content = "";
        message.save();
        assertTrue(AttachmentService.markDeleted(gone));
        Files.deleteIfExists(AttachmentService.resolveOnDisk(gone));

        assertEquals(List.of(
                Map.of("type", "text", "text", "\n[The image sent here as \"" + workspacePath(gone)
                        + "\" is no longer in your workspace, so you cannot see it]")),
                VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id), true, true, MediaAccess.ALL)
                        .content());
    }

    @Test
    void nativelyCarriedMediaStillGetsItsWorkspacePath() throws Exception {
        // The caption and transcript blocks carry the path, and neither runs when the
        // model consumes the medium natively — leaving it unable to name either file.
        persistAttachment("shot.png", "image/png",
                MessageAttachment.KIND_IMAGE, new byte[]{(byte) 0x89, 'P', 'N', 'G'});
        persistAttachment("voice.mp3", "audio/mpeg",
                MessageAttachment.KIND_AUDIO, new byte[]{1, 2});

        var fresh = Message.<Message>findById(message.id);
        var parts = (List<?>) VisionAudioAssembler.userMessageFor(fresh).content();
        var text = (String) firstPartOfType(parts, "text").get("text");

        assertTrue(text.contains("The image above is in your workspace at"), text);
        assertTrue(text.contains("The audio above is in your workspace at"), text);
        // Workspace-root-relative: no {agentName}/ prefix for a tool to trip on.
        assertTrue(text.contains("attachments/" + conversation.id + "/"), text);
        // UUID leaf — what lets the path coexist with the filename invariant below.
        assertFalse(text.contains("shot.png"), text);
        assertFalse(text.contains("voice.mp3"), text);
    }

    @Test
    void aSpokenTurnGetsNoAudioPathBecauseItsFileIsSessionScoped() throws Exception {
        conversation.channelType = "voice";
        conversation.save();
        message.content = "";
        message.save();
        persistAttachment("voice.wav", "audio/wav",
                MessageAttachment.KIND_AUDIO, new byte[]{1, 2});
        // The gate is about spoken-audio lifetime, not paths wholesale — images still get one.
        persistAttachment("shot.png", "image/png",
                MessageAttachment.KIND_IMAGE, new byte[]{(byte) 0x89, 'P', 'N', 'G'});

        var fresh = Message.<Message>findById(message.id);
        var parts = (List<?>) VisionAudioAssembler.userMessageFor(fresh).content();
        var text = (String) firstPartOfType(parts, "text").get("text");

        assertFalse(text.contains("The audio above is in your workspace at"), text);
        assertTrue(text.contains("The image above is in your workspace at"), text);
        // The audio itself still reaches the model — only its path is withheld.
        assertNotNull(firstPartOfType(parts, "input_audio"),
                "the spoken audio must still ride as an input_audio part");
    }

    @Test
    void aVoiceNoteSentWithoutWordsOutsideAVoiceSessionGetsItsPath() throws Exception {
        message.content = "";
        message.save();
        var note = persistAttachment("voice.ogg", "audio/ogg", MessageAttachment.KIND_AUDIO, new byte[]{1, 2});

        var parts = (List<?>) VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id)).content();

        assertEquals(List.of("text", "input_audio"), parts.stream().map(p -> ((Map<?, ?>) p).get("type")).toList());
        assertEquals("\n[The audio above is in your workspace at \"" + workspacePath(note) + "\" — use that path with the "
                + "documents, filesystem or diarize_audio tools]", firstPartOfType(parts, "text").get("text"));
    }

    @Test
    void mixedAttachmentsEmitOrderedContentParts() throws Exception {
        // One of each kind. The text part must come first and must carry
        // the filename marker for the FILE-kind attachment but NOT for the
        // image or audio (those ride as their own structured parts).
        persistAttachment("shot.png", "image/png",
                MessageAttachment.KIND_IMAGE, new byte[]{(byte) 0x89, 'P', 'N', 'G'});
        persistAttachment("voice.mp3", "audio/mpeg",
                MessageAttachment.KIND_AUDIO, new byte[]{1, 2});
        persistAttachment("notes.pdf", "application/pdf",
                MessageAttachment.KIND_FILE, new byte[]{'p', 'd', 'f'});

        var fresh = Message.<Message>findById(message.id);

        var chatMsg = VisionAudioAssembler.userMessageFor(fresh);
        var parts = (List<?>) chatMsg.content();

        // Exactly one of each expected structured kind, plus one text part.
        var textCount = parts.stream()
                .filter(p -> p instanceof Map<?, ?> map && "text".equals(map.get("type")))
                .count();
        var imageCount = parts.stream()
                .filter(p -> p instanceof Map<?, ?> map && "image_url".equals(map.get("type")))
                .count();
        var audioCount = parts.stream()
                .filter(p -> p instanceof Map<?, ?> map && "input_audio".equals(map.get("type")))
                .count();
        assertEquals(1, textCount);
        assertEquals(1, imageCount);
        assertEquals(1, audioCount);

        // Text part references notes.pdf but not the image or audio filenames.
        var textPart = firstPartOfType(parts, "text");
        var text = (String) textPart.get("text");
        assertTrue(text.contains("notes.pdf"), "FILE filename belongs in text: " + text);
        assertFalse(text.contains("shot.png"),
                "image filename must NOT appear in text — it rides as image_url: " + text);
        assertFalse(text.contains("voice.mp3"),
                "audio filename must NOT appear in text — it rides as input_audio: " + text);

        // Text part is the first element so the LLM reads user intent before
        // the media parts. image and audio may appear in either order.
        assertEquals("text", ((Map<?, ?>) parts.getFirst()).get("type"),
                "text part must lead the content-parts array");
    }

    // --- a fallback without vision (JF-838) ---

    @Test
    void aMessageBuiltWithItsImagesAsPixelsIsSentToAModelWithoutVisionAsTheirCaptions() throws Exception {
        captioned(persistAttachment("shot.png", "image/png", MessageAttachment.KIND_IMAGE, new byte[] {1, 2, 3}));
        var fresh = Message.<Message>findById(message.id);
        var pixels = VisionAudioAssembler.userMessageFor(fresh, false, true);
        var request = List.of(ChatMessage.system("sys"), pixels, ChatMessage.assistant("seen"));

        var sent = VisionAudioAssembler.forModel(request, TEXT_ONLY);

        assertEquals(List.of(request.getFirst(), VisionAudioAssembler.userMessageFor(fresh, false, false), request.get(2)),
                sent);
        assertNull(firstPartOfType((List<?>) sent.get(1).content(), "image_url"));
        assertNotNull(firstPartOfType((List<?>) request.get(1).content(), "image_url"),
                "the request built with pixels keeps them");
    }

    @Test
    void anEarlierMessageThePrunerShortenedIsSentAsItsCaptionsShortenedAlike() throws Exception {
        message.content = "Describe this. " + "x".repeat(4_000);
        message.save();
        var shot = captioned(persistAttachment("shot.png", "image/png", MessageAttachment.KIND_IMAGE,
                new byte[] {1, 2, 3}));
        var fresh = Message.<Message>findById(message.id);
        var request = List.of(VisionAudioAssembler.userMessageFor(fresh, false, true), ChatMessage.assistant("seen"),
                ChatMessage.user("and now?"));
        var shortened = ToolResultPruner.previewEarlierUserMessages(request, 1_000, null, null, true);
        assertNotSame(request.getFirst(), shortened.getFirst(), "the fixture must have been shortened");

        var sent = VisionAudioAssembler.forModel(shortened, TEXT_ONLY);

        var captionBlock = "\n\n[Image description: " + CAPTION + " (auto-generated — you cannot read the image "
                + "contents directly, so treat this description as your own observation of the image and answer from "
                + "it; do not tell the user you cannot see images. The file is in your workspace at \""
                + workspacePath(shot) + "\", which you can move/copy/send with the documents or filesystem tools)]";
        var text = ToolResultPruner.preview(message.content + captionBlock, message.content.length(), 1_000, true);
        assertNotNull(text, "the caption version's stored text is as long as the one shortened");
        assertEquals(List.of(userParts(Map.of("type", "text", "text", text)), request.get(1), request.get(2)), sent);
        assertTrue(text.length() < message.content.length(), "the fallback is sent the shortened text, not the whole");
        assertTrue(text.endsWith(captionBlock), "the caption follows the stored text the preview kept");
    }

    @Test
    void anEarlierMessageShortenedForARequestWithoutTheRetrieveToolIsRebuiltWithNoHandle() throws Exception {
        message.content = "Describe this. " + "x".repeat(4_000);
        message.save();
        var shot = captioned(persistAttachment("shot.png", "image/png", MessageAttachment.KIND_IMAGE,
                new byte[] {1, 2, 3}));
        var fresh = Message.<Message>findById(message.id);
        var request = List.of(VisionAudioAssembler.userMessageFor(fresh, false, true), ChatMessage.assistant("seen"),
                ChatMessage.user("and now?"));
        var shortened = ToolResultPruner.previewEarlierUserMessages(request, 1_000, null, null, false);

        var sent = VisionAudioAssembler.forModel(shortened, TEXT_ONLY);

        var captionBlock = "\n\n[Image description: " + CAPTION + " (auto-generated — you cannot read the image "
                + "contents directly, so treat this description as your own observation of the image and answer from "
                + "it; do not tell the user you cannot see images. The file is in your workspace at \""
                + workspacePath(shot) + "\", which you can move/copy/send with the documents or filesystem tools)]";
        var text = ToolResultPruner.preview(message.content + captionBlock, message.content.length(), 1_000, false);
        assertNotNull(text);
        assertEquals(List.of(userParts(Map.of("type", "text", "text", text)), request.get(1), request.get(2)), sent);
        assertFalse(text.contains("ccr_retrieve"), text);
    }

    @Test
    void aRequestWithNoMessageBuiltWithPixelsIsLeftAsItIs() throws Exception {
        captioned(persistAttachment("shot.png", "image/png", MessageAttachment.KIND_IMAGE, new byte[] {1, 2, 3}));
        var fresh = Message.<Message>findById(message.id);
        var pixels = VisionAudioAssembler.userMessageFor(fresh, false, true);
        var captionsAlready = List.of(VisionAudioAssembler.userMessageFor(fresh, false, false));
        var lookalike = List.of(new ChatMessage(pixels.role(), pixels.content(), null, null, null));
        var empty = List.<ChatMessage>of();

        assertSame(captionsAlready, VisionAudioAssembler.forModel(captionsAlready, TEXT_ONLY));
        assertSame(lookalike, VisionAudioAssembler.forModel(lookalike, TEXT_ONLY),
                "a pictured message is the one this class built, not its parts");
        assertSame(empty, VisionAudioAssembler.forModel(empty, TEXT_ONLY));
    }

    @Test
    void aMessageBuiltWithItsAudioIsLeftAsItIsForAModelWithAudio() throws Exception {
        persistAttachment("clip.mp3", "audio/mpeg", MessageAttachment.KIND_AUDIO, new byte[] {1, 2, 3});
        var request = List.of(VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id), true, true));

        assertSame(request, VisionAudioAssembler.forModel(request, model(false, true, false)));
    }

    @Test
    void aMessageWhoseRowIsGoneLosesItsPixelsToANote() throws Exception {
        var shot = captioned(persistAttachment("shot.png", "image/png", MessageAttachment.KIND_IMAGE,
                new byte[] {1, 2, 3}));
        var request = List.of(VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id), false, true));
        MessageAttachment.delete("message.id = ?1", message.id);
        Message.delete("id = ?1", message.id);
        JPA.em().clear();

        assertEquals(List.of(userParts(
                Map.of("type", "text", "text", "what's in these?\n[The image above is in your workspace at \""
                        + workspacePath(shot) + "\" — use that path with the printer, documents or filesystem tools]"),
                Map.of("type", "text", "text",
                        "[Image: auto-description unavailable — you cannot read the image contents directly]"))),
                VisionAudioAssembler.forModel(request, TEXT_ONLY));
    }

    @Test
    void aMessageWhoseRowIsGoneTellsAnAgentThatCannotViewPicturesSo() throws Exception {
        var shot = captioned(persistAttachment("shot.png", "image/png", MessageAttachment.KIND_IMAGE,
                new byte[] {1, 2, 3}));
        var request = List.of(VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id), false, true));
        MessageAttachment.delete("message.id = ?1", message.id);
        Message.delete("id = ?1", message.id);
        JPA.em().clear();
        var cannotView = new MediaAccess(new MediaSwitches(false, false, true, true, true, true), false, true, true);

        assertEquals(List.of(userParts(
                Map.of("type", "text", "text", "what's in these?\n[The image above is in your workspace at \""
                        + workspacePath(shot) + "\" — use that path with the printer, documents or filesystem tools]"),
                Map.of("type", "text", "text", "[Image: you cannot view pictures, so you cannot know what it shows; "
                        + "tell the sender you cannot view pictures rather than asking for it again]"))),
                VisionAudioAssembler.forModel(request, TEXT_ONLY, cannotView));
    }

    // --- a fallback without audio (JF-852) ---

    @Test
    void aMessageBuiltWithItsAudioIsSentToAModelWithoutAudioAsItsTranscript() throws Exception {
        var clip = transcribed(persistAttachment("clip.mp3", "audio/mpeg", MessageAttachment.KIND_AUDIO,
                new byte[] {1, 2, 3}));
        var fresh = Message.<Message>findById(message.id);
        var request = List.of(ChatMessage.system("sys"), VisionAudioAssembler.userMessageFor(fresh, true, true),
                ChatMessage.assistant("heard"));

        var sent = VisionAudioAssembler.forModel(request, model(true, false, true));

        assertEquals(List.of(request.getFirst(), userParts(Map.of("type", "text", "text", "what's in these?"
                + transcriptBlock(clip))), request.get(2)), sent);
        assertNotNull(firstPartOfType((List<?>) request.get(1).content(), "input_audio"),
                "the request built with audio keeps it");
    }

    @Test
    void aMessageWithAnImageAndAudioIsSentToAModelWithVisionButNoAudioWithThePixelsAndTheTranscript() throws Exception {
        captioned(persistAttachment("shot.png", "image/png", MessageAttachment.KIND_IMAGE, new byte[] {1, 2, 3}));
        transcribed(persistAttachment("clip.mp3", "audio/mpeg", MessageAttachment.KIND_AUDIO, new byte[] {4, 5}));
        var fresh = Message.<Message>findById(message.id);
        var request = List.of(VisionAudioAssembler.userMessageFor(fresh, true, true));

        assertEquals(List.of(VisionAudioAssembler.userMessageFor(fresh, false, true)),
                VisionAudioAssembler.forModel(request, model(true, false, false)));
    }

    @Test
    void aMessageWithAnImageAndAudioIsSentToAModelWithAudioButNoVisionWithTheCaptionAndTheAudio() throws Exception {
        captioned(persistAttachment("shot.png", "image/png", MessageAttachment.KIND_IMAGE, new byte[] {1, 2, 3}));
        transcribed(persistAttachment("clip.mp3", "audio/mpeg", MessageAttachment.KIND_AUDIO, new byte[] {4, 5}));
        var fresh = Message.<Message>findById(message.id);
        var request = List.of(VisionAudioAssembler.userMessageFor(fresh, true, true));

        assertEquals(List.of(VisionAudioAssembler.userMessageFor(fresh, true, false)),
                VisionAudioAssembler.forModel(request, model(false, true, false)));
    }

    @Test
    void aMessageWithAnImageAndAudioIsSentToAModelWithNeitherAsTheCaptionAndTheTranscript() throws Exception {
        var shot = captioned(persistAttachment("shot.png", "image/png", MessageAttachment.KIND_IMAGE,
                new byte[] {1, 2, 3}));
        var clip = transcribed(persistAttachment("clip.mp3", "audio/mpeg", MessageAttachment.KIND_AUDIO,
                new byte[] {4, 5}));
        var request = List.of(VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id), true, true));

        assertEquals(List.of(userParts(Map.of("type", "text", "text", "what's in these?" + transcriptBlock(clip)
                        + captionBlock(shot)))),
                VisionAudioAssembler.forModel(request, TEXT_ONLY));
    }

    @Test
    void anEarlierShortenedMessageAModelWithVisionButNoAudioWasSentReachesAModelWithNeitherAsTextShortenedAlike()
            throws Exception {
        message.content = "Describe this. " + "x".repeat(4_000);
        message.save();
        var shot = captioned(persistAttachment("shot.png", "image/png", MessageAttachment.KIND_IMAGE,
                new byte[] {1, 2, 3}));
        var clip = transcribed(persistAttachment("clip.mp3", "audio/mpeg", MessageAttachment.KIND_AUDIO,
                new byte[] {4, 5}));
        var fresh = Message.<Message>findById(message.id);
        var request = List.of(VisionAudioAssembler.userMessageFor(fresh, true, true), ChatMessage.assistant("seen"),
                ChatMessage.user("and now?"));
        var shortened = ToolResultPruner.previewEarlierUserMessages(request, 1_000, null, null, true);
        assertNotSame(request.getFirst(), shortened.getFirst(), "the fixture must have been shortened");
        var promoted = VisionAudioAssembler.forModel(shortened, model(true, false, false));
        assertEquals(List.of("text", "image_url"), partTypes(promoted.getFirst()),
                "the model with vision but no audio keeps the picture and gets the transcript");

        var sent = VisionAudioAssembler.forModel(promoted, TEXT_ONLY);

        var text = ToolResultPruner.preview(message.content + transcriptBlock(clip) + captionBlock(shot),
                message.content.length(), 1_000, true);
        assertNotNull(text, "the text version's stored text is as long as the one shortened");
        assertEquals(List.of(userParts(Map.of("type", "text", "text", text)), request.get(1), request.get(2)), sent);
    }

    @Test
    void aMessageBuiltWithItsTranscriptIsLeftAsItIsForAModelWithoutAudio() throws Exception {
        transcribed(persistAttachment("clip.mp3", "audio/mpeg", MessageAttachment.KIND_AUDIO, new byte[] {1, 2, 3}));
        var request = List.of(VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id), false, true));

        assertSame(request, VisionAudioAssembler.forModel(request, TEXT_ONLY));
    }

    @Test
    void aMessageWhoseRowIsGoneLosesTheAudioAModelWithoutAudioCannotTakeToANoteAndKeepsThePixels() throws Exception {
        var shot = persistAttachment("shot.png", "image/png", MessageAttachment.KIND_IMAGE, new byte[] {1, 2, 3});
        var clip = persistAttachment("clip.mp3", "audio/mpeg", MessageAttachment.KIND_AUDIO, new byte[] {4, 5});
        var request = List.of(VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id), true, true));
        MessageAttachment.delete("message.id = ?1", message.id);
        Message.delete("id = ?1", message.id);
        JPA.em().clear();

        assertEquals(List.of(userParts(
                Map.of("type", "text", "text", "what's in these?\n[The image above is in your workspace at \""
                        + workspacePath(shot) + "\" — use that path with the printer, documents or filesystem tools]"
                        + "\n[The audio above is in your workspace at \"" + workspacePath(clip) + "\" — use that path "
                        + "with the documents, filesystem or diarize_audio tools]"),
                Map.of("type", "image_url", "image_url", Map.of("url", "data:image/png;base64,AQID")),
                Map.of("type", "text", "text",
                        "[Voice note: transcription unavailable — you cannot hear the audio directly]"))),
                VisionAudioAssembler.forModel(request, model(true, false, false)));
    }

    @Test
    void aMessageWhoseRowIsGoneTellsAnAgentThatCannotHearAudioSo() throws Exception {
        var clip = persistAttachment("clip.mp3", "audio/mpeg", MessageAttachment.KIND_AUDIO, new byte[] {4, 5});
        var request = List.of(VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id), true, true));
        MessageAttachment.delete("message.id = ?1", message.id);
        Message.delete("id = ?1", message.id);
        JPA.em().clear();
        var cannotHear = new MediaAccess(new MediaSwitches(true, true, false, false, true, true), true, false, true);

        assertEquals(List.of(userParts(
                Map.of("type", "text", "text", "what's in these?\n[The audio above is in your workspace at \""
                        + workspacePath(clip) + "\" — use that path with the documents, filesystem or diarize_audio "
                        + "tools]"),
                Map.of("type", "text", "text", "[Voice note: you cannot hear audio, so you cannot know what it says; "
                        + "tell the sender you cannot hear audio rather than asking for it again]"))),
                VisionAudioAssembler.forModel(request, model(true, false, false), cannotHear));
    }

    @Test
    void aThreadInterruptedWhileItAwaitsATranscriptBuildsNoRequest() throws Exception {
        var clip = persistAttachment("clip.mp3", "audio/mpeg", MessageAttachment.KIND_AUDIO, new byte[] {1, 2, 3});
        var request = List.of(VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id), true, true));
        PendingTranscripts.register(clip.id, new CompletableFuture<>());
        try {
            var thrown = new AtomicReference<Throwable>();
            // A thread of its own, holding no transaction: an interrupt must never reach one that touches H2.
            Thread.ofVirtual().start(() -> {
                Thread.currentThread().interrupt();
                try {
                    VisionAudioAssembler.forModel(request, TEXT_ONLY);
                } catch (RuntimeException e) {
                    thrown.set(e);
                }
            }).join();

            assertInstanceOf(IllegalStateException.class, thrown.get());
            assertEquals("interrupted while awaiting a transcript", thrown.get().getMessage());
        } finally {
            PendingTranscripts.consume(clip.id);
        }
    }

    // --- helpers ---

    private static final String CAPTION = "A red bicycle leaning on a brick wall";
    private static final String TRANSCRIPT = "Meet me at the harbor at noon.";
    private static final ModelInfo TEXT_ONLY = model(false, false, false);

    /** A listed model that takes these media. */
    private static ModelInfo model(boolean vision, boolean audio, boolean video) {
        return new ModelInfo("m", "M", 100000, 4096, false, vision, audio, video, true, -1, -1, -1, -1, null, false);
    }

    private static MessageAttachment transcribed(MessageAttachment att) {
        att.transcript = TRANSCRIPT;
        att.save();
        return att;
    }

    private String transcriptBlock(MessageAttachment clip) {
        return "\n\n[Voice note transcription: " + TRANSCRIPT + " (the audio file \"clip.mp3\" is in your workspace at \""
                + workspacePath(clip) + "\" — manage it with the documents/filesystem tools, or use diarize_audio to "
                + "identify speakers or enroll this voice)]";
    }

    private String captionBlock(MessageAttachment shot) {
        return "\n\n[Image description: " + CAPTION + " (auto-generated — you cannot read the image contents directly, "
                + "so treat this description as your own observation of the image and answer from it; do not tell the "
                + "user you cannot see images. The file is in your workspace at \"" + workspacePath(shot) + "\", which "
                + "you can move/copy/send with the documents or filesystem tools)]";
    }

    private static MessageAttachment captioned(MessageAttachment att) {
        att.caption = CAPTION;
        att.save();
        return att;
    }

    private String workspacePath(MessageAttachment att) {
        return "attachments/" + conversation.id + "/" + att.uuid
                + att.originalFilename.substring(att.originalFilename.lastIndexOf('.'));
    }

    private static List<String> partTypes(ChatMessage message) {
        return ((List<?>) message.content()).stream().map(p -> String.valueOf(((Map<?, ?>) p).get("type"))).toList();
    }

    @SafeVarargs
    private static ChatMessage userParts(Map<String, ?>... parts) {
        return new ChatMessage(MessageRole.USER.value, List.of(parts), null, null, null);
    }

    private MessageAttachment persistAttachment(String filename, String mimeType,
                                                 String kind, byte[] bytes) throws Exception {
        var uuid = UUID.randomUUID().toString();
        var ext = filename.contains(".")
                ? filename.substring(filename.lastIndexOf('.') + 1)
                : "";
        var relPath = "attachments/" + conversation.id + "/" + uuid
                + (ext.isEmpty() ? "" : "." + ext);
        var full = AgentService.acquireWorkspacePath(agent.name, relPath);
        Files.createDirectories(full.getParent());
        Files.write(full, bytes);

        var att = new MessageAttachment();
        att.message = message;
        att.uuid = uuid;
        att.originalFilename = filename;
        att.storagePath = agent.name + "/" + relPath;
        att.mimeType = mimeType;
        att.sizeBytes = (long) bytes.length;
        att.kind = kind;
        att.save();
        return att;
    }

    private static List<ToolDef> tools(String... names) {
        return Arrays.stream(names).map(n -> ToolDef.of(n, "", Map.of())).toList();
    }

    /** The text the agent's model is sent for {@link #message} on a turn that takes media as {@code access} says. */
    private String fileTurnText(MediaAccess access) {
        var parts = (List<?>) VisionAudioAssembler.userMessageFor(Message.<Message>findById(message.id), true, true,
                access).content();
        return (String) firstPartOfType(parts, "text").get("text");
    }

    private static Map<?, ?> firstPartOfType(List<?> parts, String type) {
        return parts.stream()
                .filter(p -> p instanceof Map<?, ?> map && type.equals(map.get("type")))
                .map(p -> (Map<?, ?>) p)
                .findFirst()
                .orElse(null);
    }
}
