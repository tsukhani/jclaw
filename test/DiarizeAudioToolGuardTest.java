import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.ConfigService;
import tools.DiarizeAudioTool;

/**
 * The audio-capability guard (JCLAW-654): a configured diarization model
 * that the provider registry explicitly tags supportsAudio=false must be
 * rejected actionably BEFORE any model call or attachment resolution.
 * Regression test for the S2159 dead-guard bug (Boolean.FALSE compared
 * against the AudioCapability enum — never fired).
 */
class DiarizeAudioToolGuardTest extends UnitTest {

    @Test
    void nonAudioModelIsRejectedBeforeAnyCall() {
        ConfigService.set("transcription.diarization.provider", "guardtest");
        ConfigService.set("transcription.diarization.model", "text-only-model");
        ConfigService.set("provider.guardtest.baseUrl", "http://127.0.0.1:1");
        ConfigService.set("provider.guardtest.models",
                "[{\"id\":\"text-only-model\",\"supportsAudio\":false}]");
        try {
            assertEquals("Error: the configured diarization model 'text-only-model' (guardtest) is not audio-capable — it cannot "
                    + "listen to recordings. The operator picks an audio-capable model under Settings → Transcription → "
                    + "Diarization, or the main agent sets transcription.diarization.provider and "
                    + "transcription.diarization.model through jclaw_api with PATCH /api/config.",
                    new DiarizeAudioTool().execute("{}", null));
        } finally {
            ConfigService.set("transcription.diarization.provider", "");
            ConfigService.set("transcription.diarization.model", "");
        }
    }

    @Test
    void withNoModelSetTheErrorSaysWhoCanSetOneAndHow() {
        ConfigService.set("transcription.diarization.provider", "");
        ConfigService.set("transcription.diarization.model", "");

        assertEquals("Error: no diarization model is configured, so recordings cannot be speaker-labeled yet. The operator picks an "
                + "audio-capable model (or the local pyannote diarizer) under Settings → Transcription → Diarization, or the main "
                + "agent sets transcription.diarization.provider and transcription.diarization.model through jclaw_api with "
                + "PATCH /api/config.", new DiarizeAudioTool().execute("{}", null));
    }

    @Test
    void capabilityReadsRegistryTriState() {
        ConfigService.set("provider.guardtest.models",
                "[{\"id\":\"hears\",\"supportsAudio\":true},{\"id\":\"deaf\",\"supportsAudio\":false}]");
        assertEquals(DiarizeAudioTool.AudioCapability.AUDIO,
                DiarizeAudioTool.audioCapability("guardtest", "hears"));
        assertEquals(DiarizeAudioTool.AudioCapability.NOT_AUDIO,
                DiarizeAudioTool.audioCapability("guardtest", "deaf"));
        assertEquals(DiarizeAudioTool.AudioCapability.UNKNOWN,
                DiarizeAudioTool.audioCapability("guardtest", "unlisted-model"));
        assertEquals(DiarizeAudioTool.AudioCapability.UNKNOWN,
                DiarizeAudioTool.audioCapability("no-such-provider", "any"));
    }
}
