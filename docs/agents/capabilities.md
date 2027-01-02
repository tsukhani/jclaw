# Capabilities

Java 25 cannot express a capability in a signature, and JEP 486 removed the
SecurityManager, so nothing confines one at runtime either — which class may spawn a
process or reach the database is invisible to both javac and the JVM. `ArchUnit`
stands in for that at test time: `test/CapabilityRulesTest.java` holds six
allowlists, one per authority the codebase actually exercises, and a class that picks
up an authority it was never granted fails the test suite with a `because` clause
naming the capability.

**Test-only seams** are the mirror image of a capability, and `CapabilityRulesTest`
holds them too: every method in its `TEST_SEAMS` map, none of which `app/` may call, enforced by
`noAppClassCallsATestOnlySeam`, with `everyScopedValueSeamInAppIsOnTheList` failing the build on a
`public static *ForTest` method that binds a `ScopedValue` and is not on it. Each binds a `ScopedValue` for the dynamic extent of
one call — `SsrfGuard.permitOriginForTest` (any http(s) IP-literal origin, so a
loopback fixture passes the SSRF check), `SsrfGuard.callWithHostsForTest` (hostnames
answered from IP literals instead of DNS, so the public-host paths run without a resolver),
`SsrfGuard.callWithUnknownHostsForTest` (hostnames that fail to resolve without asking a resolver, which
on some networks never answers a `.invalid` name and holds the lookup 30 s, JF-617),
`SsrfGuard.callWithUnansweredHostsForTest` (hostnames whose lookup gets no answer until a stand-in for the
resolver's timeout passes or the body returns, so a test of a bounded lookup needs no dropping resolver, JF-619),
`JevPage.callWithCallLimitForTest` (any
positive frozen-page bound, in place of the 30 s default), `McpElicitations.callWithWaitForTest`
(any positive wait before an unanswered MCP form is cancelled, in place of 5 minutes),
`RestartService.callWithTurnWaitForTest` (any positive wait an agent's restart gives the turn that asked for
it to end, in place of 60 s, JF-1188), `RestartService.callWithStopProbeForTest` (what such a restart asks whether
JClaw is stopping while it waits, in place of `JvmShutdown.inProgress`, which a test JVM cannot make true, JF-1209),
`RestartService.callWithHelperExitForTest` (what a hand-off waits on to learn that its helper ended with JClaw still up,
in place of the spawned process's own exit, JF-1766),
`TelegramChannel.callWithBackgroundCopyWaitForTest` (any positive wait a Telegram turn's send gives a photo's
document copy before returning, in place of 60 s, JF-263), `ToolImages.callWithLockWaitForTest` (any positive wait an
image write, or an agent delete's removal of its workspace, gives a write under way there, in place of 10 s, JF-944),
`WhatsAppCobaltSession.callWithConnectionForTest` (what
a WhatsApp-Web binding's connections go to in place of Cobalt, which a session in test mode never reaches:
the binding's first opened inside the call and its later ones on any thread, a request's or a retry's, until the call
returns, as Cobalt's own instance outlives the session that built it, JF-1265), `WhatsAppCobaltSession.builderForTest`
(a plain accessor, not a `ScopedValue`: the builder a real connection starts from, so a test reads the error handler it
gives Cobalt; it opens no connection, JF-1279), `JclawEditApprovals.callWithWaitForTest`
(any positive wait before an unanswered request to edit JClaw's own files lapses, in place of
`telegram.approval.timeout-seconds`, JF-339), `JclawEditApprovals.callWithPlayModeForTest` (the Play mode a
request to edit JClaw's own files is judged in, in place of `Play.mode`, which the test runner starts in DEV, where
every request is refused, JF-832), `JclawEditApprovals.callWithApplicationFolderForTest` (the folder such a request
and the recheck on its approval take for JClaw's, for the git check and the fence, in place of `Play.applicationPath`,
the test runner's checkout; an approved run still starts there, so a test must not let one start under this seam,
JF-1102, JF-877),
`HttpFactories.runWith` /
`callWith` (a canned transport), `AppClock.runWith` / `callWith` (a fixed clock),
`PlaywrightBrowserTool.callWithFailingScreenForTest` (every `BrowserScreenProxy` it opens fails to
start, the browser tool's and a stealth render's, JCLAW-1288), `EventLogger.captureForTest`
(the events the thread records, which a `clear()` or a table wipe cannot reach)
`EventLogger.captureMatchingForTest` (events any thread records that the caller's predicate
matches, for a background-thread logger; listener-based, not a `ScopedValue`),
`OperatorAlerts.captureMcpAlertsForTest`, `capturePersonaAlertsForTest` and `captureTaskAlertsForTest`
(the MCP protocol-switch, withheld persona-file and failed-task alerts any thread decides, with or
without a destination set; listener-based too), `OperatorAlerts.captureSentForTest` (each alert any thread sends
to a destination, and whether it marks a web conversation it lands in, JF-717; listener-based too), `ConversationTurnStream.observeTerminalFramesForTest` (each
turn's terminal frame, on the thread that publishes it just before it does, so a test reads what was committed before
a watcher can get it, JF-216, or what the queue holds there, JF-209; listener-based too),
`ConversationTurnStream.observeFramesForTest` (each frame a turn publishes before its terminal, the very array, so a
test tells a frame built once from two equal ones, JF-209; listener-based too),
`ConversationTurnStream.observeCuesForTest` (each `rows` or `queue` cue, on the thread that sends it, whether or not a
view follows the conversation, JF-208; listener-based too), and
`ConversationTurnStream.shutdownForTest` (the shutdown hook's close of every stream, for one conversation, so a test
closes no other class's streams, JF-209). `SubagentSpawnTool.callWithModelChoiceForTest` binds the
model choice a spawn reads, and `SubagentSpawnTool.callWithFailingWakeForTest` a failure each wake of a parent for its
run's announce throws before it reads the parent's conversation, so a test sees the notice released (JF-762), and
`SecretGrants.callWithUpstreamForTest` the client every grant it opens
reaches a service through, so a stub with its own certificate stands in (JF-324), and `SecretGrants.callWithChosenHookForTest`
a hook each grant runs once its command's secrets are read and before it is live, so a test can commit a capture in
between, and `SecretGrants.callWithCaptureFaultsForTest` what each grant runs where the proxy reads its capture rules and
stores a captured value, so a test can fail either (JF-374), and `SecretGrants.callWithJarFaultsForTest` the same where
the proxy reads the owner's cookie jars and stores a jar's cookies (JF-376); `SecretGrants.openForTest`,
`SecretProxy.portForTest` and `caForTest` open a grant with no agent and read the proxy's port and CA, and
`SkillLoader.callWithScanHookForTest` runs a hook in each skill scan once it has read the config, so a test can change
what a running scan read (JF-390); `KeptSkillFiles.callWithOpenHookForTest` and `AtomicDirSwap.callWithMoveHookForTest`
run a hook before each kept file opens and each swap's move (JF-389). `ConversationQueue.callWithBeforeLockHookForTest`
runs a hook in each acquire of a conversation, once it has its state from the queue's map and before it locks it,
`ConversationQueue.callWithReadHookForTest` one at the same point in each `holds` (JF-1261), and
`ConversationQueue.callWithSweepHookForTest` one in each idle sweep, with each conversation whose state it has read,
before it locks that state, so a test lands a sweep, or a delete and an acquire, in any of the gaps (JF-1233).
`SpeechEngines.callWithStubsForTest` binds the transcriber and synthesizer a voice turn uses, so a test drives
`VoiceController.runTurn` with no ASR or TTS sidecar (JF-221), and `WaitingBeat.callWithIntervalForTest` how often a
voice turn whose utterance waits in the queue tells the overlay it is still thinking, in place of every 30 s (JF-702),
and `VoiceTurnSpeaker.callWithBackstopForTest` how long a voice turn's speaker waits on a silent reply stream before
ending the turn, in place of 10 minutes (JF-702). `HarnessSandbox.callWithMainFenceProbeForTest` launches a stand-in
for the probes of the Main Agent's user namespace, so a test takes the refusal a host with user namespaces turned off
gets (JF-345), and, given one stand-in for the probe with `--perms` and one for the probe without it, the fence a bwrap
older than 0.5.0 gets (JF-684), and given a third for the probe loading its signal filter, the refusal where bwrap
cannot load one (JF-686); `HarnessSandbox.callWithDisplayEnvironmentForTest` stands in for JClaw's own environment and
the user's home where the fence looks for the X and session manager cookies (`XAUTHORITY`, `ICEAUTHORITY`, `HOME`, the
password database's home), so a test has it hide a cookie of its own rather than the operator's (JF-701); the files the
running session names still come from `/proc` (JF-782), unless its overload is given a `SessionCookieScan` of the
test's own, over a `proc` of its own whose reads a test can hold up (JF-826).
`HarnessSandbox.callWithSandboxProgramForTest` launches a stand-in for `sandbox-exec` or `bwrap` in the readiness
probes behind `availability`, whose bwrap success stays until `availabilityNow` outside it launches the host's own
again, and `UvProbe.callWithStandInForTest` runs a stand-in for `uv`, so a test has the sandbox or uv stop working and
work again under `DependencyHealth`'s checks (JF-1053).
`SidecarCapabilityProbe.callWithCommandForTest` runs a stand-in for a sidecar's capability probe, whose own first run
downloads its packages, and `PrinterDiscovery.setFoundForTest` sets what a printer browse finds, on any thread until it
is set back to `null`, as a request's browse runs on another thread than its test, and
`PwgRasterEncoder.callWithLimitForTest` how many bytes a rendered print job may take, in place of 256 MB (JF-1795).
`MainFenceSignalFilter.callWithSourceForTest` builds the fence's signal
filter for another architecture and writes it to another folder, so a test takes the fence's refusal where there is
no program or no file (JF-686). `MainFenceLandlock.callWithHelperForTest` has the fence's Landlock step use the helper,
Perl or JClaw's Java, and ask for the scopes a test names, and `callWithProbeForTest` launches a stand-in for its probe,
so a test takes a kernel without the scopes, or one that fails to apply them, on any kernel; both are bound to the
calling thread. `forgetKernelForTest` has the step ask the kernel, and log what it lacks, again, as the
first of a JVM does (JF-793).
`FfmpegProcess.callWithStandInsForTest` runs a stand-in for `ffmpeg` or `ffprobe` and
adds variables to the environment a run starts from, as if JClaw's parent had exported them, so a test sees what each
media run is given (JF-738). `LocalSidecarDaemon.callWithLaunchCommandForTest` launches a stand-in in place of a
sidecar's `uv run serve.py`, so a test has a sidecar fail, hang or come up while it starts (JF-1054); its overload
also starts the stand-in's environment with variables as if the JVM's own carried them (JF-1505).
`AcpCapabilityCatalog.setLaunchCommandForTest` sets the ACP launch command a coding run of a harness starts, or none, so
a test drives a run against a stand-in ACP agent or down the `claude -p` path whatever this host has installed;
process-wide, since the run starts on a thread of its own, and `clearLaunchCommandsForTest` undoes it (JF-1249).
`SubagentSpawnTool.setStopGraceForTest` sets how long a subagent run that spent a budget gets to stop before its spawn
goes on, in place of 3 s, or puts the 3 s back on null, so a test of a timeout does not wait it out; process-wide too,
since an async run is awaited on a thread of its own (JF-971).
`BackgroundProcesses.callWithLsofForTest` runs another program in place of macOS's
`lsof`, so a test has the listing of what agents' commands left running fail to start or outlast its timeout
(JF-799), a timeout it may also shorten (JF-1386). `ShellExecTool.callWithSentinelGraceForTest` shortens the second a
command's shell may take to let go of fd 3 before what it started counts as left running, for a test that starts a
background process only as a fixture (JF-1386). `SearchIndexRebuild.callWithBackfillPagesForTest` sets how many rows a search index rebuild
reads a query and reports each query's row count, so a test sees a rebuild page through a table of a few rows (JF-899),
and holds or fails it at a page; its overload also gives the rebuild its clock. `prepare()` reads the binding on the
start's thread and hands it to the rebuild's own, so one bound around the start reaches both (JF-900). A repair bound in
it also skips the seconds it otherwise gives open transactions to end before it reads (JF-1849).
`CompressionMetrics.callWithRebuildProbeForTest` reports each read of the compression rollup's reconcile, once its query
has run and again once its groups are set right, so a test sees which kind and hours each read covered and can write
beside it (JF-907).
`GraphLifecycle.callWithRetirementReadHookForTest` runs a hook in each read of a superseded memory's committed
retirement, in the read's own transaction before its query, so a test fails that read or interrupts the thread waiting
for it (JF-1201).
`BackgroundCompletion.callWithTakeHookForTest` runs a hook in each take of a background notice, once the notice is taken
and before its move to the end commits, and `SessionCompactor.callWithPlanHookForTest` one in each compaction plan, once
it has read the newest rows and before it reads which notices are held, so a test lands a compaction or a take in
either gap (JF-821). `ConversationSink.callWithReplyCommitHookForTest` runs a hook as each reply's commit on the binding
thread begins, so a test holds the write a turn's trace times as `persist`, and
`TurnCancellation.callWithThreadsRefusedForTest` refuses each thread a cancel action would start on the binding thread,
as the OS refuses one when the process is out of threads, so `register` throws on a flag already set (JF-805).
`SubagentSpawnTool.runWithParentWakeHookForTest` runs a hook each time a run that ends on the binding thread is about to
wake its parent, once the parent's conversation was found, so a test deletes that conversation in between (JF-805).
`AgentRunner.observeRequestSavesForTest` runs a hook on a streamed turn's thread each time the turn is about to save
its request, once it has found its conversation and holds its queue, so a test deletes the
conversation in between (JF-952; listener-based, since the turn runs on a thread of its own),
`AgentRunner.observeRequestCommitsForTest` one each time the commit of that request has returned or thrown, before the
turn settles its files, so a test stops the turn in between (JF-1047), and `AgentRunner.observeUnsavedRequestsForTest` one
each time a turn that did not save its request has settled that request's files, before it releases the conversation,
so a test stops the turn in between (JF-951), a drain whose read of its conversation failed included (JF-1017).
`LlmProvider.Fallback.observeRequestBuildsForTest` runs a hook each time a fallback's request is about to be built, so a
test fails one build by throwing, as a passing cause such as a database error fails one (JF-1445; listener-based, since
a streamed turn builds it on a thread of its own).
`TurnBroadcast.observeStopMarkerCommitsForTest` runs a hook on a frame's thread each time the frame found its canceled
turn open and is about to take the queue's lock to commit the turn's stop marker, so a test stops the turn and hands
its conversation on in between (JF-763; listener-based, since the frame arrives on the model stream's thread).
`QueueDrainOrchestrator.observeConversationReadsForTest` runs a hook on a drain thread each time it is about to read
the conversation it was handed, so a test stops the request in between or fails the read by throwing (JF-1017;
listener-based, since the drain runs on a thread of its own). `ApiChatController.heartbeatChatStreamsEveryForTest`
heartbeats each chat stream opened after it at the test's interval in place of 15 s, until its handle puts 15 s back, so
a test whose client drops sees the server notice within a few intervals rather than 30 s (JF-1046; process-global, since
the stream opens on the request's thread). `McpConnectionManager.failTurnOffWritesForTest` makes each save of an MCP
server JClaw turns off fail in the database, so a test sees what such a turn-off logs (JF-1198; a process-global setter,
listed since no hook in `app/` calls it). `SlackChannel.installForTest` and `WhatsAppChannel.installForTest` send
every Web API call made with a bot token, by `SlackChannel`, `SlackWebApi` or `SlackFileUploader`, and every Graph call
`WhatsAppChannel` makes for a phone number id, to a stand-in on loopback from any thread until `clearForTest`, as
`TelegramChannel.installForTest` does for the Bot API, so a test sees a sync turn's reply and a stop's notice on Slack
and WhatsApp (JF-763; process-global setters, listed since no hook in `app/` calls them). In test mode a Slack call
whose token has no stand-in, a Socket Mode connection's included, fails before it leaves the JVM and logs
`Slack's <method> refused in test mode` (JF-1456). `SlackChannel.installFileDownloadsForTest` answers every file
download `SlackFileDownloader` makes with a bot token, its redirect's included, with a stand-in's response once the
download's URL and host checks pass, until `clearForTest`; in test mode a download whose token has none fails the same
way, logging `Slack's file download from <host> refused in test mode` (JF-1458), and
`SlackChannel.installFileUploadsForTest` does the same for the bytes `SlackFileUploader` sends to a presigned upload URL,
once its host check passes, an upload whose token has none logging `Slack's file upload to <host> refused in test mode`
(JF-1459). `SlackChannel.drainRefusalsForTest`
hands each refusal to the suite's `SlackRefusalGuard`, which fails the test that made it (JF-1457).
`WhatsAppMediaDownloader` and `WhatsAppCloudApiProbe` still call graph.facebook.com under them.
`BotConnector.holdRetriesForTest` hands a test each retry of a Telegram or Slack bot, the end of a Slack connection its
SDK gave up (JF-1570), and each look at a WhatsApp-Web connection and replacement of one that ended (JF-45), with its
wait, in place of the scheduler, so the test reads the waits and runs a retry itself, through `HeldBotRetries` (JF-1613;
process-global, since a retry that fails asks for the next one on a thread of its own).
`WorkspaceFiles.failPersonaWritesForTest` makes the next persona files a workspace write reaches fail with an I/O
error, so a test sees a create whose own write fails after its folder exists (JF-1216; a process-global setter, listed
since no hook in `app/` calls it). `WorkspaceFiles.callWithPathHooksForTest` runs one hook before each path is looked up in
a workspace already judged and one once it is, so a test puts a link in the workspace's place in between (JF-1568).
`TaskExecutor.callWithRunCheckHooksForTest` runs one hook in a task fire once its run is open, before a delete can find
the fire, and one ahead of the fire's read of whether that run is still there, so a test deletes the task in between or
fails the read. `TaskWriteService.failFireChecksForTest` fails in the database each read of which fires a delete left
without a run (JF-945; a process-global setter, listed for the same reason).
`SubagentSpawnTool.failChildSetupStepForTest` makes the next n children to reach the named setup
step fail it in the database, `doomChildSetupForTest` dooms the next n children's setup transactions with a database
error caught outside every step, and `failChildDiscardForTest` fails the next n deletes of what a spawn whose run row
failed to record had made, so a test sees each child refused and a batch go on (JF-1215; process-global setters, listed
for the same reason). `ToolImages.failGoneChecksForTest` fails each tool image write's look for the conversation or task
run the image is for, and `failNameChecksForTest` each refused write's look for an agent that has the workspace's name,
so a test sees the image kept, or which folders the refusal takes back (JF-962; process-global setters, listed for the
same reason).
A binding reaches everything that runs inside it, which is why production never takes
one: every URL screened, every request sent, every time read. The rule also asserts
each named seam still exists, so a rename fails it rather than leaving it guarding
nothing. The list is explicit because these names carry no pattern to match —
`runWith` and `callWith` are ordinary names — and because the `*ForTest` setters are a
different problem: they flip process-global state, and several are called by other
test hooks in `app/`, so banning them needs a frozen store rather than this list
(JCLAW-1282).

| Capability | Holders |
| --- | --- |
| Spawn an OS process | 23 files — the sidecar supervisors, media transcoders (each ffmpeg and ffprobe run over media built by `services.transcription.FfmpegProcess`, which leaves JClaw's secrets out of its environment, as `services.ExecutableProbeSupport` does for the `ffmpeg -version` probe), harness runners, `tools.ShellExecTool`, `tools.ScriptProcess` (a script's interpreter, always inside `HarnessSandbox.wrapScript`), `mcp.transport.McpStdioTransport` (a stdio MCP server, whose argv `mcp.McpServerFence` puts behind the Main Agent's fence), `services.BackgroundProcesses` (`lsof`), `services.WireGuardReconnect` (`scutil`, to reconnect a WireGuard app tunnel whose server moved) and `tools.HarnessSandbox` (`getconf`, for the user's folders a run's own are made in on macOS); enumerated in `archunit_store/shell-process-spawners` |
| Resolve a model-controlled path | `tools.FsPaths` → `utils.WorkspacePathGuard`, or for the Main Agent's absolute paths under `allowGlobalPaths` `tools.FsGlobalPaths` against `HarnessSandbox.MainFence` (JF-394), or for a custom agent's folders `tools.AgentFolders` (JF-1684); the sites under `tools..` predating that seam are listed in `archunit_store/filesystem-tool-paths` |
| Open an outbound connection | `utils.HttpFactories`, plus `utils.SsrfGuard` and `channels.TelegramBotApiHttpClients` for their own tuned clients; raw sockets, `java.net` or NIO channels, only in `services.printing..`, `services.LocalSidecarDaemon`, `tools.BrowserScreenProxy`, `services.secrets.SecretProxy`'s loopback listener, `utils.SsrfGuard`'s provider-screen socket factory and `services.OwnAttachListener`'s probe of a JVM's local attach socket, which sends nothing |
| Reach the database | Everything except the subsystems `jobs.ShutdownJob` stops — teardown that needs a connection has no useful recovery when it cannot get one (JCLAW-1143) |
| Act as the agent principal | Every routed `/api` action declares `@AgentAccess`: `OPEN`, `OWN_ONLY` or `OPERATOR_ONLY`, with no annotation meaning `OPERATOR_ONLY` (JCLAW-1270) |
| Read raw memory-graph records | `memory.graph..` and `services.grapheval..` only: a raw record set reads former, denied, retracted and guest claims as current facts, which `memory.graph.GraphView` combines into one answer (JCLAW-1364) |

Shell and filesystem carry pre-existing holders, so they run as `FreezingArchRule`s
and the checked-in store under `archunit_store/` *is* the allowlist: a listed site
passes and a new one fails. Both store switches are pinned off in
`conf/archunit.properties`, so a listed site that stops matching fails too, until its
line is deleted by hand — deleting an entry is how the list shrinks; editing a rule is
not. The predicates match accesses, so a method reference such as `ProcessBuilder::start`
or `Path::of` counts the same as a call. Each frozen rule is paired with a floor on its
live match count, which guards the deliberate regeneration run: with the switches on, a
predicate that had silently stopped matching would prune the store to empty and pass
forever. The store is keyed by each rule's full description, `because(...)` text included, so
editing that text fails the next run, naming the regeneration: set both switches to `true`, run
that class alone, set them back, delete the old key from `stored.rules` (ArchUnit writes the new
one beside it), and diff the store file to confirm it lists the same sites.

The filesystem authority is deliberately the narrow one: it covers paths resolved from
tool arguments, since those are the only ones an operator does not control.
Application-internal file access — config, caches, sidecar working directories — is not
this capability and is not gated.

No class in `app/` may use a JDK XML parser, an XML signature or a Java object stream, or the framework's `XML` and
`XPath` helpers: `noXmlParserXmlSignatureOrJavaSerializationInApp` in the same class, with none to list (JF-1633). XML
from outside goes through Tika (`utils.DocumentText`) or, for a sitemap, crawler-commons, and `HostileXmlTest` checks
that neither reads a file, calls an address or expands an entity without end.

The agent-principal capability is the one rule that reads `conf/routes`. ArchUnit imports
bytecode and cannot see the routes file, so `everyRoutedApiActionDeclaresAnAgentAccessLevel`
parses it the way `WebhookControllerTest.webhookRoutes` does and checks the action each route
binds to. It is not frozen — every route is adjudicated, so the rule lands green and a new
route with no level fails immediately. The floor is on the route count rather than on matched
files, because a routes file that stopped parsing would otherwise adjudicate nothing and pass.
Reads are in scope: skipping them on the grounds that a leaky GET is a masking problem is what
left 91 of them answering to no rule at all until JCLAW-1270.

`@AgentAccess` is one declaration read in two places, which is the point of it. `AgentAccessGate`
enforces it at the request layer from `AuthCheck`, `LoadtestAuthCheck` and `ApiDatabaseController`'s loopback-secret branch — Play assigns
`Http.Request.invokedMethod` before it runs any `@Before`, so the interceptor reads the annotation
off the method about to run — and `JClawApiTool` derives its discover and call surface from the
same annotation. It replaced four mechanisms (`@ChatHidden`, `@AgentCallable`, `PATH_BLOCKLIST`
and the hand-written `requireOperator()` helpers) of which only the last refused anyone; the first
two were read inside one tool, so they hid a route without gating it and an agent holding the
internal bearer walked past both. **Do not add a guard to the body of an `OPERATOR_ONLY` action** —
the interceptor has already refused, and a second check is the drift the collapse removed.

The levels are not interchangeable. `OPEN` means the gate lets every agent's call through. A route
that serves the instance and not one agent's rows stays `OPEN` and refuses every agent but `main`
in its body, with `RequestPrincipal.requireOperatorOrMain`, and its `reason` says so (JF-292,
[trust](trust.md)). On a mutating route
its `reason` is mandatory and must name what bounds it instead (a scoped tool,
`DangerousActionGate`, `SsrfGuard`, `LoadtestAuthCheck`) — an empty reason there is worse than no
annotation, because it reads as adjudicated. `OWN_ONLY` means an agent reaches only rows its own
agent owns, and the rule matches the enforcement by the check it *reaches* — through
any chain of helpers on the same controller — not by a helper's name, so renaming one is safe and a
`requireOwner` that checks nothing does not pass. It accepts either
`RequestPrincipal.mayReachAgentScopedRow` or `callingAgent`, because an `OWN_ONLY` route has two
honest shapes: a row route refuses one it does not own, and a list route pins its query to the
caller — a list that 403s on another agent's rows would have had to read them first.
`OPERATOR_ONLY` refuses the agent principal outright, whatever tool it arrived through, so it
holds against a leaked internal bearer as well as against `jclaw_api`.

One consequence worth knowing before you reach for the old shape: there is no level meaning
"hidden from the tool but not refused". That state is what let JCLAW-1266's routes look protected
while refusing nobody, and collapsing it closed two reads that had been pinned open on the
reasoning that they carried nothing secret (`GET /api/tailscale`, `GET /api/bindings`). If a route
should be visible to an agent, it is `OPEN`; if not, it is refused.

New ArchUnit rules reuse `ArchitectureTest.APP_CLASSES`, which imports `build/classes/java/main` — never the running JVM's `CodeSource`, where stale precompiled bytecode under FirePhoque manufactures violations.
