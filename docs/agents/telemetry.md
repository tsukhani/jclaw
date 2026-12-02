# Telemetry — OpenTelemetry in-process

Traces and metrics leave the process over OTLP from `app/services/telemetry/` (JCLAW-34), and
nothing leaves until an operator turns it on. `OtelRuntime.init()` builds the SDK once, from
`jobs.TelemetryBootstrapJob` rather than a plugin start hook: it reads the Config DB, and outside
a precompiled start a `conf/play.plugins` entry is compiled when Play loads it, before the app, with
every application class it reaches. Under ECJ a plugin that reached `OtelRuntime` failed the main
compile ("type … is already defined"). Under javac it does not (JF-596, fork 1.13.125): with the boot
moved into the plugin the early compile grew from 13 classes to 1,634, the telemetry tests passed,
and edits to a method body, a signature and the plugin itself each reloaded in dev mode. The split
stays for its cost: that graph took about 0.9 s more of every warm dev start (10.2–10.8 s without
it, 11.1–11.4 s with it, three runs each on the test server), with no consistent difference in cold
starts or reloads. So the plugin reads only `TelemetryState`, three volatile fields. Only three
leaves ever change — `DelegatingSampler`, `DelegatingSpanExporter`, `DelegatingMetricExporter` —
and `applyConfig()` swaps them from `ConfigService.setWithSideEffects` on every `otel.*` write,
force-flushing the meter and tracer providers to the exporter being replaced first (bounded at
2 s so a config write cannot hang a request thread on a dead collector). Export off is a sampler
that refuses every span plus empty exporter leaves, so the disabled cost is one volatile read per
span start. The keys — `otel.enabled`, `otel.exporter.endpoint` (default
`http://localhost:4318`), `otel.exporter.protocol` (`http/protobuf` | `grpc`),
`otel.exporter.secretHeaders` (masked by the API), `otel.traces.sampler.ratio`,
`otel.service.name` and `otel.metrics.interval.seconds`, the two read at init — are
documented in `conf/application.conf` and never seeded.

**Sources.** `OtelPlayPlugin` (`conf/play.plugins` slot 450) opens one SERVER span per action
invocation, bracketed by `beforeActionInvocation` / `onActionInvocationFinally` and named
`METHOD route`. `GenAiSpans` opens one CLIENT span per model call at the two `LlmProvider` chat
dispatch points and the embeddings one, following the GenAI semantic conventions — provider,
model, usage including cache reads, time to first chunk; prompt and completion text are never
recorded — plus the `gen_ai.client.*` histograms with semconv bucket advice. `LatencyTrace` owns
the `turn` span (marks become events, counters attributes, `bind()` makes it current);
`TurnMetrics` bridges `LatencyStats.record` into `jclaw.turn.segment.duration`;
`RuntimeTelemetry` registers `jvm.*`; `OtelRuntime.traced()` wraps the LLM driver's OkHttp
clients. JDBC rides `db.factory=services.telemetry.OtelHikariDataSourceFactory` (needs the
fork's PF-174 loader fix, 1.13.70): the pool stays a `HikariDataSource` drawing connections from
`TelemetryDataSource`, which switches between the raw datasource and a `JdbcTelemetry`-wrapped
one on each toggle with a soft-evict that holds one connection across the eviction — an H2
in-memory database is dropped with its last connection. A DEV restart keeps the pool and loads the
class anew, so the kept pool's is an instance of the older one: reach it with
`TelemetryDataSource.behind(pool)`, never by a cast or `unwrap` to the class, which fails from then
on (JF-647). `attach` walks Play's pools and switches each through `Consumer`, a type every loader
shares, so the toggle still reaches a kept pool (JF-648); an edit to the class itself takes a new
JVM. Its static initializer sets
`otel.semconv-stability.opt-in=database` unless already set.

**Propagation boundary.** OTel `Context` is a `ThreadLocal`, with exactly the boundary the
`ScopedValue` paragraph in [wall-clock.md](wall-clock.md) documents. `StreamingAgentRunner`'s `agent-stream` thread
and `TaskScope` wrap with `Context.current().wrap`, and `LlmProvider`'s `llm-stream` thread runs
under the call's context; a new thread hop needs the same.

**Agent mode.** With the OpenTelemetry Java agent attached (`javaagent.path` or
`JAVA_TOOL_OPTIONS`), `init()` adopts `GlobalOpenTelemetry`, the keys are read once at start,
the plugin renames the agent's server span from the route instead of opening its own,
`traced()` returns the raw client, and JDBC/JVM instrumentation stays off — the agent owns
those. Verified with agent 2.31.1 beside the framework's enhancer agent on Netty 4.2.

**Test seams.** `OtelRuntime.captureForTest(Runnable)` routes every span into an
`InMemorySpanExporter` with the sampler forced on; `captureMetricsForTest` does the same for
metrics; `agentAttachedForTest` flags agent mode without an agent. The runtime is
process-global, so a test that sets the `otel.*` keys puts them back with `TelemetryDefaults`. The closeables above are
covered by `ResourceLeakGateConformanceTest`.
