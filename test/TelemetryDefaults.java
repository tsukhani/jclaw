import services.ConfigService;
import services.telemetry.OtelConfig;
import services.telemetry.OtelRuntime;

/**
 * Puts the OpenTelemetry runtime back to its shipped state (JCLAW-34): five of the {@code otel.*} keys deleted and
 * {@link OtelRuntime#applyConfig()} run on them. The runtime is process-global and the keys live in the JVM's
 * database, so a sampler or exporter one class installs would trace the classes its JVM runs after it. Call
 * {@link #reset()} in {@code @BeforeEach} and {@code @AfterEach}.
 */
public final class TelemetryDefaults {

    private TelemetryDefaults() {}

    public static void reset() {
        ConfigService.delete(OtelConfig.KEY_ENABLED);
        ConfigService.delete(OtelConfig.KEY_ENDPOINT);
        ConfigService.delete(OtelConfig.KEY_PROTOCOL);
        ConfigService.delete(OtelConfig.KEY_SECRET_HEADERS);
        ConfigService.delete(OtelConfig.KEY_SAMPLER_RATIO);
        OtelRuntime.applyConfig();
    }
}
