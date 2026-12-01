package services.telemetry;

import io.opentelemetry.api.OpenTelemetry;

/**
 * What {@link OtelPlayPlugin} reads on every request, published by {@link OtelRuntime}.
 *
 * <p>References nothing in {@code app/} beyond this package: a plugin listed in
 * {@code conf/play.plugins} is compiled when Play loads it, before the application compile,
 * with every application type it reaches. Reaching {@code OtelRuntime}, and through it
 * {@code ConfigService}, works under javac but compiles 1,634 classes early instead of 13 and
 * adds about 0.9 s to a warm dev start (JF-596); under ECJ it failed the main compile.
 */
final class TelemetryState {

    static volatile OpenTelemetry api = OpenTelemetry.noop();
    static volatile boolean enabled;
    static volatile boolean agentAttached;

    private TelemetryState() {}
}
