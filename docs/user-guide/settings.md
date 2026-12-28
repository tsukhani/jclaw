# Settings

The [Settings](/settings) page is the operator's control panel. Configuration is split into sections you reach from a grouped table-of-contents rail: **System**, **Providers**, **Audio**, **Image**, **Video**, **Agents & Automation**, **Memory**, and **Security**. Selecting a section shows just that panel. Most knobs apply live. Sections that need a JVM restart say so inline.

This page summarizes each section. The settings page itself is the source of truth for current defaults and available knobs; hover any field's info icon for an inline tooltip.

Every list of models opens with a box that says **Type to filter models**. Type part of a model's name, its ID or its provider, and the list keeps only the models that match. Pick one with the mouse, or with the arrow keys and Enter. Enter alone picks the first match, and Esc closes the list without changing anything.

A saved secret (an API key, token, password or secret header) is never shown back, in Settings or on the channel pages. It appears as `••••••••` with a pencil. The pencil opens an empty field for a whole new value; saving it blank keeps the one already saved, and where a secret can be removed, the editor's **Remove** button does it. JClaw refuses a value that is only the saved one's mask, as the API reads it back, rather than saving it over the saved value.

JClaw stores these secrets encrypted, with a key it makes from the secret in `certs/.env`. If a stored secret does not decrypt, a red banner at the top of Settings says how many ("2 stored credentials do not decrypt") and lists each one with an **Enter it again** link to the page that takes it. JClaw treats each one as missing until you enter it again. This happens when the database came from an installation with a different `certs/.env`. Put that `certs/.env` back and restart, and every one of them decrypts again. See [Encrypted credentials](#settings-encrypted-credentials).

## Timezone

Operator-wide settings.

| Key | Default | Meaning |
|-----|---------|---------|
| `app.timezone` | server JVM zone | The IANA timezone the assistant treats as the current wall-clock time ("now") in its system prompt. It is also the zone `CRON`/`SCHEDULED` tasks follow unless the Tasks `defaultTimezone` is set to a different one. It takes a name from the list, such as `Asia/Kuala_Lumpur` or `UTC`. JClaw refuses an offset such as `UTC+8` or `+08:00`. |

## Logging

Per-logger log-level overrides for the running JVM, the operator counterpart to the [Logs](/logs) page. Add a row naming a logger and the level you want; the change applies **live** (no restart) and persists across restarts.

- **Logger**: any dotted name: a single class (`controllers.ApiChatController`) or a whole subtree (`play`). The alias **`root`** targets the root logger (the global floor). An autocomplete list suggests loggers that have already emitted a line; JClaw accepts a name that has not logged yet with a soft amber hint, and does not reject it.
- **Level**: one of `OFF`, `FATAL`, `ERROR`, `WARN`, `INFO`, `DEBUG`, `TRACE`, `ALL` (least to most verbose).

JClaw applies the overrides through log4j2 *after* Play's own logging init, so a row here **wins over both `conf/log4j2.xml` and `application.conf`**. Deleting a row reverts that logger to its inherited (parent) level; deleting the `root` override restores the baseline captured before you first changed it (falling back to `INFO`). The overrides are stored under reserved `logging.level.<logger>` config keys.

### Event log retention

`logs.retentionDays` (default 30) sets how long entries on the [Logs](/logs) page are kept. A cleanup runs at startup and then daily, deleting anything older. The minimum is 1 day.

### Compression metrics retention

`compression.metrics.retentionDays` (default 30) sets how long each compression event is kept. A cleanup runs at startup and then daily, and deletes older events in whole hours. The **Chat Compression** panel on the [Dashboard](/) keeps its totals in every window, **All** included, because it reads hourly sums that the cleanup keeps. `0` keeps every event. Any other value must be from 30 to 3650 days, because below 30 days the panel's **30d** window can miss events from its first hour.

### Disk used by logs

At the foot of the same section, a **Logs** block reports what the levels above are costing you on disk: the current log file, how many archives exist and what they occupy, and a total for the whole directory. The total covers every file in `logs/`, not just those two categories, so an ad-hoc file left behind by a test run cannot hide from it.

The current file is capped and rolled over automatically, so it is never the thing that grows; the archives are. JClaw deletes them once they pass 30 days, at the next daily rollover, which means an instance that built up a backlog carries it until each file individually ages out. **Delete archives** clears them now.

That button removes only the rolled-over `.gz` archives. The file currently being written is kept: log4j2 holds it open, and deleting it would leave the instance logging into a file nothing can read until the next rollover. The confirmation says so, because "delete logs" is otherwise ambiguous about exactly that file. Nothing here is required maintenance. It only reclaims disk sooner than retention would.

## Performance

### Runtime

Live state of the JVM serving the page, refreshed every few seconds while the section is open, above the caps you would tune against it.

Memory appears as three separate figures, because they measure different things and only one of them answers "how much RAM is this using?":

- **Heap**: used, currently held, and the ceiling. What the JVM allocates inside its own arena.
- **Non-heap**: metaspace (the loaded classes' metadata) and the code cache (compiled code), each shown beneath the total. Invisible to every heap figure. When metaspace has a cap (`-XX:MaxMetaspaceSize`), a bar draws it against that cap. Direct buffers are in neither figure; they count only in process memory.
- **Process memory**: what the operating system charges JClaw, and the figure to compare against the machine's RAM. On macOS this is the physical footprint Activity Monitor shows, which counts compressed memory. It sits **well above** the heap, because the JVM also holds non-heap memory and keeps memory it committed for the heap but has not filled. A large gap is normal and is not a leak. On a platform with no supported way to read it, this shows a dash rather than a substituted heap number.

Alongside those: processor share and core count, garbage collections (both the running total and how many happened since the last sample; the total alone says little), **LLM calls in flight** with how many are queued behind the dispatcher cap below, uptime, **platform threads** with their high-water mark, and the **JVM** itself: the Java version, with the vendor and its build string beneath it. The platform-threads label is deliberate. It excludes virtual threads, which is where chat turns and tool calls actually run, so a low flat count here does not mean the instance is idle.

OkHttp dispatcher concurrency caps for outbound LLM calls:

| Key                                  | Default                | Meaning                                                              |
|--------------------------------------|------------------------|----------------------------------------------------------------------|
| `dispatcher.llm.maxRequestsPerHost`  | `clamp(8 × cores, 64, 256)` | In-flight calls allowed to a single provider.                   |
| `dispatcher.llm.maxRequests`         | `2 × maxRequestsPerHost`    | Total in-flight calls across all providers.                     |

Auto-tuned at first start; transiently bumped during loadtest if `--concurrency` would otherwise saturate. Changes apply live.

## Uploads

Per-MIME-bucket attachment size caps and per-message file count. The sniffed MIME decides which limit applies: images, audio, or everything else.

| Key                | Default | Bound                                                          |
|--------------------|---------|----------------------------------------------------------------|
| `maxImageBytes`    | 20 MB   | Image uploads (most vision models accept up to 20 MB).         |
| `maxAudioBytes`    | 100 MB  | Audio uploads (~1 hour at 128 kbps).                           |
| `maxFileBytes`     | 100 MB  | Every other attachment type (PDFs, text, archives, etc.).      |
| `maxFiles`         | 5       | Max files per chat message. System-wide ceiling is 5.          |

The panel only lowers a cap: you enter each size in MB from 1 up to its default, and a larger number is saved as the default. The server also holds `maxFiles` between 1 and 5, but a byte cap above its default written with `POST /api/config` is not refused, and uploads are then checked against it.

A change here takes effect without a restart; raise `play.netty.maxContentLength` in `conf/application.conf` if you need over the bundled 512 MB transport-layer ceiling.

## Printers

The default printer the `printer` tool targets, and the job options that default carries. Per-agent enable/disable lives on the [Agents](/agents) page; printing is off for every agent until you turn it on. See [Skills, Tools & MCP Servers](/guide#skills-tools-mcp) for the tool itself.

Under **Find printers**, **Scan** runs an mDNS browse of the local network and lists what answers; choose **Set default** on one to make it the default. Discovery is an explicit action rather than something the page does on open. A browse takes seconds, and opening Settings to change the timezone should not pay for it. You can also enter a host and port directly. That is the fallback when mDNS is blocked (it is link-local, so VPNs and containers without a multicast route routinely drop it).

A reachability badge probes the saved default and reports whether it still answers. This matters because a default outlives the DHCP lease it was saved under; without the probe, the only symptom of a moved printer is a print that times out with no hint why.

JClaw reads the **Job options** from the selected printer, not from a list JClaw carries. The page offers `sides`, `media`, `copies`, quality and whatever else the device announces, with its own default preselected. Leave any of them blank to use the printer's default. JClaw re-asks for the options whenever you change the selected printer, so a device that reports one-sided-only never lets you save a duplex default it would have to reject.

## Telemetry

JClaw exports traces and metrics to an OpenTelemetry collector over OTLP. Off by default; nothing leaves the process until you turn it on. Found under **System → Telemetry** in the rail.

| Key | Default | Meaning |
|-----|---------|---------|
| `otel.enabled` | `false` | Master switch. |
| `otel.exporter.endpoint` | `http://localhost:4318` | Collector base URL; `/v1/traces` and `/v1/metrics` are appended for http/protobuf. |
| `otel.exporter.protocol` | `http/protobuf` | `http/protobuf` or `grpc`. |
| `otel.exporter.secretHeaders` | (empty) | Comma-separated `name=value` pairs sent with every export (vendor auth goes here). Shown as dots once saved; **Remove** clears them. |
| `otel.service.name` | `jclaw` | How this instance is named in the collector. Takes effect at the next restart. |
| `otel.traces.sampler.ratio` | `1.0` | Share of root spans recorded, 0–1. |
| `otel.metrics.interval.seconds` | `60` | Seconds between metric exports. Has no row in the panel and is **read at JVM start only**: set it through `POST /api/config` and restart. |

Changes to the endpoint, headers, protocol and sampling ratio apply live: JClaw swaps the exporter for the next span and the next metric collection, no restart. **Send test span** emits one span and waits for the collector's verdict, so you can tell "saved" from "reaching the collector": it reports **Delivered** with the trace id, or the exporter's own error.

Beside the export switch, the panel shows where export is going, `→ <endpoint> (<protocol>)`, or **not exporting**. When a background export has failed, **Last export failed:** with the exporter's error appears beside **Send test span** until a test result replaces it. The error is kept until the next export setting is saved or a test span is sent, so a later successful export does not clear it.

What leaves the process once enabled: an HTTP server span per request, named from the route (`GET /api/config/{key}` is one name however many keys are read); a `turn` span per agent turn, with each model call beneath it as a GenAI-convention client span carrying provider, model, token counts and cache reads; HTTP-client and JDBC spans under those; the `gen_ai.client.*` histograms (operation duration, token usage, time to first chunk) and `jclaw.turn.segment.duration`, the per-segment turn timings behind the Dashboard's Chat Performance panel; and the `jvm.*` runtime metrics. Prompt and completion text are never exported.

When the OpenTelemetry Java agent is attached to the JVM, the panel says so and disables the export toggle: the agent's own `OTEL_*` settings decide where telemetry goes, and JClaw reads the keys here once at start rather than live.

## Alerts

JClaw sends you a message on a channel you choose when work that runs without you fails. Off by default. Found under **System → Alerts** in the rail.

| Key | Default | Meaning |
|-----|---------|---------|
| `alerts.delivery` | (unset) | Where alerts go, as `channel:target`: `telegram:<chat id>`, `slack:<channel id>`, `whatsapp:<phone number>` or `web:<conversation id>`. Unset means no alerts. **Turn off** removes it. |

Alerts are sent through the `main` agent's channel connections, so the channel you pick must be connected to `main` (or, for `web`, the conversation must exist). You are told when:

- **An LLM provider, MCP server or decision provider stops answering.** Its circuit breaker opened, and the message says why: the failure rate, slow calls or failures in a row. You get one message per outage, however many times the breaker retries in between, and at most one every 15 minutes for a provider that keeps dropping out and coming back, even when JClaw restarts during an outage. An outage still going when those 15 minutes are up is reported then.
- **It recovers**, but only if you were told it went down. This holds when JClaw restarts during the outage too. For a provider, you are then told it works again at the first call to it that works, or, for a local LLM provider, at the first 15-minute check that reaches it. For an MCP server, you are told it reconnected when JClaw connects to it again, usually as JClaw starts. A provider or MCP server deleted in the meantime sends nothing. Editing, turning off or deleting an MCP server while it is down ends its outage without this message too.
- **A run of a recurring task fails for good**, after its retries. The message names the task, the error and when it runs next. The task keeps its schedule unless it is paused for failing too often (see [Tasks](/guide#tasks)).
- **A task's run is cut off when JClaw stops**, before the run ends. The run is not started again, so nothing it already did happens twice. The message names the task. For a one-off task, it says to retry it from the Tasks page. For a recurring task, it says when the task runs next.
- **JClaw moves an MCP server to the Handshake protocol**, because it failed MCP v2 while MCP v1 still worked. It stays on Handshake until you set its Protocol back to Automatic on the MCP Servers page.
- **JClaw turns an MCP server off** because it failed to connect too many times in a row (20 by default, set under **Reconnects** on the MCP Servers page). The message names the server and its last error. The server is turned off only once this message reaches you. While it cannot be delivered, for example because the same outage cuts off the channel, the server keeps trying to connect, and the message is sent again after each failure.
- **An agent's workspace file has a change that waits for your approval.** The agent, or something outside JClaw, changed `SOUL.md`, `IDENTITY.md`, `USER.md`, `BOOTSTRAP.md` or `AGENT.md`, and the change did not apply on its own. The message names the file and the agent, and the prompt-injection rule the change matches, if any. Approve or reject it on the agent's page. You are told once for each version of the file.
- **A local sidecar or the browser tool's Chromium fails to start.** JClaw starts its Python sidecars (speech-to-text, speaker labels, spoken replies, local image and video generation, and the two web-scraping helpers) and the browser tool's Chromium when a feature first needs them. The message names what failed, why, and which feature fails until it starts. When a sidecar stops while it is starting, the message also quotes the last error line it printed. You get one message per outage, however many times JClaw tries again, and one more when it starts again. A sidecar that stops because it sat idle sends nothing.
- **JClaw cannot connect a Telegram or Slack bot.** You are told when a bot that uses Telegram polling or Slack Socket Mode fails to connect twice in a row, so one short network problem sends nothing. The message names the agent, says since when its bot is offline and why, and whether JClaw keeps trying. When Telegram or Slack refuses the bot, for example because its token is wrong, you are told at the first failure, because JClaw does not try again. You get one message per outage, and one more when the bot is online again. That one also says since when it was offline, because the first message may not have reached you if alerts go to the same channel. Turning the binding off or changing its token ends the outage without a message.
- **A model your provider stopped listing is still in use.** The nightly price refresh has missed it on three nights running, but an agent, a live task or a setting still uses it, so JClaw keeps it. The message names each use, so you can point it at another model. You are told once. When the refresh removes a model that chats had chosen, the message says how many chats now use their agent's model.
- **Stored credentials do not decrypt at startup.** The message says how many. Put back the `certs/.env` they were saved under and restart, or enter them again in Settings.
- **A program or service outside JClaw that a feature you turned on needs stops working.** Every 15 minutes JClaw checks each one in use: ffmpeg, ffprobe and `uv` (which starts voice mode's speech-to-text and the local sidecars) always, tesseract while OCR is on, the OS sandbox while an agent can run shell commands, a sandbox setting is on or a coding harness is set, Tailscale while Funnel is on, and each local LLM provider in use. A local provider is in use when one of these uses it: an enabled agent; a task that has not ended; the [Model Router](#settings-model-router)'s model lists and classifier, while its Chat list has a model; memory embeddings (the Primary Provider when none is set for them), while vector search is on; memory reranking, while vector search and reranking are both on; image captioning, for a provider captioning can use; subagents; coding-agent runs; finding page elements in Chrome; skill promotion; speaker labels in transcripts; or video interpretation. It checks the WireGuard address every minute while WireGuard is on. You are told when one that worked fails two checks in a row, so one failed check between good ones sends nothing. The message names it, says why it failed and which features fail until it is fixed. You are told once more when it works again. One JClaw has never seen working sends nothing. A local provider whose breaker is open is left to the breaker's own message, and so is one whose breaker told you it went down before JClaw restarted. A new WireGuard address starts afresh.

An alert sent to a `web` conversation becomes a message in it. Most alerts count as text from outside JClaw, because they name something an agent can name, such as a task, an agent or an MCP server, or they quote an error. After one arrives, a change an agent makes to its own workspace files from that conversation waits for your approval (see [Workspace file contents](/guide#agents-workspace-file-contents)). Only five kinds of alert do not count: stored credentials that do not decrypt, an LLM provider or decision provider that stops answering or recovers, a sidecar or the browser tool's Chromium that starts again, a program or service outside JClaw that works again, and a model the price refresh removed.

Isolating a provider yourself (tripping its breaker by hand) sends nothing. When you save a destination that is not `channel:target` with one of those four channels, JClaw refuses it. It does not check then that the channel is connected to `main` or that the conversation exists. An alert that cannot be delivered at the time is written to the event log under `OPERATOR_ALERT` instead.

## Database

Everything on this instance (conversations, agents, tasks, memories, config) lives in one H2 data file, `data/jclaw.mv.db`, except each agent's memory graph, which is kept beside it under `data/memory-graph/`. This section is the place to see how that file is doing and to keep a copy of it. It sits beside Maintenance because two of its actions, restore and repair, take the instance down the way a restart does.

:::gotcha
A hard stop can lose the most recent changes. A hard stop is one that gives JClaw no chance to close the data file: a crash, a power cut, the system running out of memory, `kill -9`, or `docker kill`. JClaw has H2 write each change to the data file as it is saved, so when only JClaw's process dies (a crash, the system running out of memory, `kill -9`, or `docker kill`), every saved change survives. A power cut or a crash of the whole system can still lose the latest changes, because H2 does not wait for the disk to confirm each write. If you have edited `conf/application.conf`, an upgrade keeps your copy, so add `;WRITE_DELAY=0` to the end of its `db.url` line yourself.

A normal stop or restart, such as **Restart** under Maintenance or `jclaw stop`, closes the data file first and loses nothing, unless `jclaw stop` has to kill an instance that is still stopping after 60 seconds. PostgreSQL does not have these limits: with its default settings, it writes each change to disk before it reports the change as saved.
:::

### The health strip

The top of the panel is one line: the **verdict**, the **size** of the data file (with the trace file, a pre-restore copy and any repair remnants added up beside it), how much a **compaction would free**, **free space** on that volume, how long ago the **last backup** was taken, the **H2 version**, and how long a probe query took. Below it is the reason for the verdict, in words, and under that the line that sets when the panel flags a compaction (see [Compaction](#settings-compaction)).

When JClaw has to rebuild its search index, a **search index** line between those two shows how far it has got. JClaw works as usual meanwhile, but text searches can miss matches until it ends. If the line says **Rebuild failed**, fix the cause it names and restart JClaw. The line stays until the next start.

| Verdict | What it means |
|---------|---------------|
| **Healthy** | Queries answer and H2's trace file shows no read failures in the last seven days. |
| **Attention** | The trace file has logged read failures (`File corrupted`, `Unable to read the page`) in the last day or week. Pages are going bad. Back up now, then consider Repair. |
| **Critical** | The probe query failed: the database is closed or unreadable and every request is failing with it. Repair or Restore. |

Attention is the state worth knowing about. The verdict reads that file, so the warning arrives before the outage does.

### Backups

**Back up now** writes an H2 online backup, a zip containing the data file and the memory graph, to `data/backups/` without stopping anything. The list shows each backup with its date and size; each can be downloaded, restored, or deleted.

Every backup is checked as soon as it is written. JClaw unpacks a copy of its database beside the data file, writes a test row to the copy, closes it, opens it again and looks for the row; then it deletes the copy. A backup can fail this check if H2 copied the file while writes were landing in it: such a copy opens normally, but when it is opened again it goes back to an older state and loses what was written to it. When a backup fails the check, JClaw takes it again once. If the second copy fails too, JClaw keeps it, renamed to end in `.check-failed.zip`, and the list marks it **Check failed**. Restoring it here still works, because a restore rewrites the database first (see [Restore](#settings-restore)). After **Back up now**, the status line at the bottom of the panel says what the check found: **Checked**, **Not checked** with the reason, or, in red, that the backup failed its check. A scheduled backup that fails its check says so under **Schedule**, and so does one that could not be checked.

**Schedule** sits under the list and takes a time of day, in this instance's timezone (the one set under Timezone, or the server's when none is), for a daily backup. The times in the backup list are shown in that same zone, whatever zone the browser is in. Pick a time and **Save**, and the line beneath says what will happen and when the last scheduled backup ran; **Turn off** goes back to no automatic backup, which is the default. A scheduled backup that fails says so there and is logged to the event log. The schedule counts a day as done once a backup has been written at or after its time, so restarting the instance later that day does not write another; an instance that was down at the scheduled time catches up once, on its first minute back up.

**retention**: how many of the panel's own backups to keep; JClaw prunes the oldest after each new one (default 7). Uploaded backups and the copies the upgrade takes are not counted.

A backup that holds the stored credentials in plaintext is marked **Unencrypted** in the list. Above the list, a line says how many there are, and **Delete them** deletes them all after you confirm. The database copies that `jclaw upgrade` keeps in `data/backups/` are counted there too. See [Encrypted credentials](#settings-encrypted-credentials) for which backups these are.

Backups are plain zips: `unzip -l` lists the `jclaw.mv.db` inside, with the memory graph under `memory-graph/`, and H2's own tools open it.

### Restore

Restore replaces the database with a backup: one from the list, or a zip you pick with **Restore from a file…**. JClaw checks the file first. Anything that is not an H2 backup is refused with the reason, and nothing on disk changes. The confirmation names the backup (its date, for one from the list), because everything written since it is lost.

Then the panel hands off to `jclaw.sh restore`, exactly as Restart hands off to `jclaw.sh restart`: the instance stops, the file is swapped, the instance starts. The backup's database is not put in place as it is. JClaw writes its data into a fresh file, checks that every table has the same number of rows as in the backup, and checks that a copy of the new file keeps a test write when it is opened again. Only then does the new file replace the data file. If any of this fails, the data file is left as it was. This is why a backup marked **Check failed** restores whole. The page reconnects on its own. For 15 minutes, a line under the backups then says which backup it restored from. The memory graph is swapped with it. JClaw keeps the displaced file as `data/jclaw.mv.db.pre-restore`, and the displaced graph as `data/memory-graph.pre-restore`, until the next successful backup, so a restore is itself reversible until you have moved on.

### Repair

Repair runs H2's recovery for you rather than by hand. H2's recovery tool reads the damaged file into a script; the file and its trace are moved aside; a fresh database is rebuilt from the script in the app's mode, with each ENUM column cast back from the ordinals the recovery tool writes; every table's row count is checked against what the damaged file reported before the repair and against what the script staged; the result is compacted; and `data/repair-<stamp>.json` records what was created. The instance restarts around it, and when the page reconnects the panel shows the per-table result.

Two limits are worth knowing:

- **Rows on pages that cannot be read are lost.** The report names the tables that came back short, with how many rows were expected. Back up first if the database still answers.
- **A loss H2 has already rolled back is invisible.** When the newest chunk of the file is damaged, H2 falls back to an older version silently, and the recovery tool sees that older version too. The repair reads the damaged file read-only before it starts so it can compare; when the file will not open at all, there is no reference to compare against, and the report says so.

JClaw shows Repair prominently when the verdict is Attention or Critical. Repair is available at any time. On a healthy file, Repair rebuilds and compacts, which is how a file grown large after a hand rebuild is brought back to size.

### Cleaning up after a repair

Everything a repair creates stays in `data/` (the damaged file, its trace, the recovery script and dump) because the damaged file is the only route to a second attempt. The panel shows their total size and offers **Clean up repair files** once the repair succeeded and the verdict is Healthy, with no read failure logged since and every restored table readable. Until then the button is disabled with the reason. Cleanup deletes exactly what the manifest lists, after checking each file's checksum, and the manifest last; the live file, the lock, the trace and `backups/` are never touched.

### Compaction

H2 does not make its data file smaller when rows change or are deleted. It writes the new data somewhere else in the file, and uses the old space again later. In normal running, about a fifth of the file is unused space. A compaction rewrites the file with only its live data, so the file gets smaller, and so does every backup taken after it.

The health strip shows **Compaction would free** with an estimate. JClaw works it out from H2's own figures for the open file, and it is usually within a few percent of what a compaction then frees.

The panel flags a compaction when it would free at least half the file and at least 100 MB. The top of the panel then shows **Space to reclaim**, with the size and the share it would free, and a **Compact** button. The share is what decides, because a healthy file of any size has about a fifth unused: the flag stays off in normal running and comes on when something has left the file mostly unused. The minimum keeps a small file from asking for a restart to free a few MB. To change either value, click **flag at 50% of the file and 100 MB** under the health strip's reason, enter the share and the minimum, and press **Save**. A share of 0 turns the flag off. A minimum of 0 lets the share decide alone.

JClaw never compacts on its own: not on a schedule, and not when it starts or restarts. A compaction stops the instance and starts it again, so you choose when, with **Compact** or `jclaw compact`. How a compaction runs is described under [Encrypted credentials](#settings-encrypted-credentials).

### Where the space goes

Below the health strip, **Where the space goes** shows what the data file holds and how each part has grown. Once a day, shortly after it starts and then in each new day, JClaw records the size and the number of rows of every table, and the size of the file. The card compares the newest of these with older ones.

Three figures lead the card: the size of the **Data file**, how much of it is **In use**, and its **Free space**, which a compaction would remove. Under each is its share of the file or its change since the chart's first day; **In use** shows both.

The chart shows the file over the last 30 days, one column a day: the part in use at the bottom, and the free space outlined above it. Point at a column to see that day's figures, or move to the chart with Tab and use the arrow keys. **Columns** and **Area** switch between the columns and an area, and JClaw remembers your choice in this browser. The area joins the days with straight lines, so a compaction, which happens at one moment, shows as a slope across its day. If the free space grows quickly, something is leaving the file mostly unused (see [Compaction](#settings-compaction)).

Below the chart, one bar splits today's file into its parts: the four largest tables, each in a color of its own, **All other tables**, **Indexes and other** and the free space. Each row of the table has a square in its part's color. Point at a part or a row to see which is which; you can also tap a part, or move to it with Tab.

In the table, each row is a table, largest first, with its **Size**, its **Share** of the data file, its **Rows**, and how much it grew or shrank over the last **1 day** and **7 days**, with the change in rows beneath. The last column shows how much each table grew over the last **30 days**, as a figure and as a bar. All the bars use one scale, so the longest bar is the table that grew the most, and a table that shrank draws to the left of the line. Until JClaw has 30 days of history, this column is headed **Since** and the day the history starts. A dash means JClaw has no record that old yet. The ten largest tables are listed by name; the rest are added up in one row, which you can click to list them. After the tables come **Indexes and other**, the live data no table's size counts, which is mostly indexes, and **Free space a compaction would remove**. Together with the tables they add up to **The data file**, the last row.

The history starts the day JClaw first records it, so the chart and the **7 days** column fill in over the following month. JClaw keeps a year of it. The history is part of the database, so restoring a backup brings back the history the backup holds, and the days after it go. A compaction keeps it.

### Encrypted credentials

JClaw encrypts the third-party credentials it stores: the provider, search and scanner keys and the other secret settings, the Slack, Telegram and WhatsApp channel tokens, the secret values of each MCP server, and the secrets you store for an agent's skills. The key comes from the secret in `certs/.env`. A copy of the database alone does not reveal them.

This has four consequences:

- **Keep `certs/.env` with your backups.** A backup restored onto an installation with a different `certs/.env` opens, but none of its credentials decrypt. Settings then lists each one for you to enter again (see the top of this page).
- **Rotate with `jclaw secret`.** It keeps the old value as `PLAY_SECRET_PREVIOUS` in `certs/.env`. On the next start, JClaw encrypts every credential again under the new secret and logs when you can remove the `PLAY_SECRET_PREVIOUS` line. Do not delete `certs/.env` to rotate: that makes every stored credential unreadable. A backup taken before the rotation is still encrypted under the old secret, so keep that value with those backups. To restore one of them, first put the old value back in `certs/.env` as `PLAY_SECRET_PREVIOUS`. The next start then encrypts its credentials again under the current secret.
- **Old copies stay in the file until it is compacted.** When JClaw first encrypts the credentials, H2 keeps the plaintext they replaced in the file's free space. A rotation leaves the copies under the old secret in the same way. While this is so, the top of the panel shows **Old credential copies**, with a **Compact** button.
- **An older version cannot read them.** To go back to a JClaw version from before the encryption, restore a backup taken before it. Keep one until you are sure you will stay on this version, because **Delete them** deletes those backups too.

**Compact** hands off to `jclaw.sh compact`, the way Repair does. The instance stops. JClaw writes a copy of the data file that holds only its live data, checks that every table has the same number of rows, and then puts the copy in place of the file in one step. If the compaction stops partway, the data file is left as it was. The instance then starts again. Compaction never runs while JClaw shuts down, because `jclaw stop` kills an instance that is still stopping after 60 seconds, and that could cut it short.

A backup copies the whole file, free space included. So every backup taken before the credentials were encrypted, and every backup taken after that but before the compaction, holds them in plaintext. These are the ones marked **Unencrypted**. JClaw records when the credentials were first encrypted and when the file was compacted, and dates each backup by the time inside it, so an uploaded backup keeps the date it was taken. A restore writes the backup's data into a fresh file, so the old copies in a backup's free space do not come back with it. A backup taken before the credentials were encrypted still holds them as plaintext rows: the next start encrypts them, and the panel then asks for a compaction.

H2 also writes a value it refuses into its trace file, `data/jclaw.trace.db`. JClaw replaces every quoted value in that file with `*` at each start and at each compaction. It keeps the file, because the health strip reads it.

### From the command line

```bash
jclaw backup                     # online through the running instance, or from the closed file
jclaw backup --list              # what is in data/backups/, marking the backups that hold credentials in plaintext
jclaw restore <zip | backup id>  # validate, stop, swap, start
jclaw repair                     # stop, recover, rebuild, verify, compact, start; then offer cleanup
jclaw compact                    # stop, rewrite the data file with its live data alone, start
jclaw db-clean                   # delete what the last successful repair left behind
jclaw db-status                  # the health strip as text
```

The CLI and the panel share one implementation. With the instance running, `backup` and `db-status` go through the API, the button's code path, so retention and the health verdict come from the running JVM. With the instance stopped, the same engine runs directly against the file on the H2 and Gson jars and JClaw's compiled classes alone, which is what makes `repair` usable when the database will not open. Helper output goes to `logs/database.log`.

## Maintenance

The operator actions that change this instance, ordered by how often one is wanted: upgrading JClaw, and the Java it runs on, is the reason to open this page, restarting is the follow-up, and a password reset is rare enough that it sits last.

The addresses `?section=password`, `?section=upgrade` and `?section=restart` also open this section.

### Upgrade and restart

Installs the newest JClaw release over this one, without a shell. The button hands off to `jclaw.sh upgrade`, the same command you would run by hand, so the CLI and the UI take exactly the same path.

The panel shows the version you are running and the newest published release. **Check again** forces a fresh lookup; otherwise the answer is cached for an hour, because GitHub allows only 60 unauthenticated API calls an hour per address and this panel is polled on every visit.

**What's new in** opens the newest release's notes: those of the release on offer, or, once it is installed, of the version you are running. A checkout running ahead of the newest published release shows none, because those notes describe an older version.

When JClaw is served from a git checkout, the panel also names the commit it is running, marked when the working tree has uncommitted changes. A checkout keeps the same version number across many commits, so the version alone cannot tell you which build is live. A packaged install has no repository and shows nothing here.

**The download happens while JClaw keeps serving.** The release (~190 MB for a bundle install) is fetched, checked against the release's signature and unpacked before anything is stopped, so a network failure, a download that fails verification or a full disk costs no downtime at all. You are told about it with the instance still running. Only once the new version is staged and verified is the instance stopped, the tree replaced, and JClaw started again. You can navigate away during the download and come back.

### What is kept

JClaw carries across everything the release does not ship, so an upgrade never resets your instance:

| Kept | What's in it |
|------|--------------|
| `data/` | the database, uploaded attachments, the search index |
| `workspace/` | the agent workspace, including per-skill credentials |
| `certs/` | the application secret (your sessions survive) and any TLS cert+key |
| `public/apps/` | apps you have installed |
| `logs/` | the existing application, GC and upgrade logs |
| `sidecar/*/.venv` | Python environments and downloaded models |
| skills you installed | bundled skills are updated; yours are left alone |

The rule is inverted on purpose. Rather than listing directories to preserve, a list that goes stale the moment a release adds one, the upgrade keeps *anything the new release does not ship*. The exceptions are build outputs (`precompiled/`, `lib/`, `framework/`, `public/spa/`), which must come from the release verbatim: merging those would leave a deleted class on the classpath or two versions of a jar side by side.

There is one more exception. Each release records the files it ships. When a newer release stops shipping one of them, such as a bundled skill it removes, the upgrade leaves it out, as long as it is still the copy the old release installed. If you changed it, it is kept, and the upgrade's output names it. The workspace, a skill's `credentials/` folder, `data/`, `logs/` and `certs/` are always yours and always kept. After an upgrade from a release that recorded no list, the first start of the new version removes the files it left behind in the same way, and names any it kept.

`conf/application.conf` is handled separately. If you never edited it, the release's copy is installed so new settings take effect. If you did, **your file is kept** and the release's copy is written beside it as `conf/application.conf.new-<version>` so you can see what changed. The upgrade's output in `logs/upgrade.log` says when this happens.

### If it goes wrong

JClaw copies the database to `data/backups/` before the swap. This matters because the new version migrates the schema on first boot, and putting the old files back does not undo that. The three most recent backups are kept.

If the new version does not answer within four minutes of starting, the upgrade **rolls itself back**: the old tree is restored, the pre-upgrade database is restored over it, and the previous version is started again. The panel then reports the rollback rather than showing an unchanged version number with no explanation. Helper output goes to `logs/upgrade.log`.

### When the button is not there {#when-the-button-isn-t-there}

Upgrade only applies to installs made by the one-line installer or from an unzipped release archive. In these cases the panel explains itself instead of offering a button:

- **A source checkout**: update it with `git pull`.
- **A container**: run `install-docker.sh` again on the host, in the folder that holds `docker-compose.yml`. The panel shows the command. The script pulls the newest signed image, pins it in `.env`, and asks before it restarts JClaw on that image. `docker compose pull` alone does not upgrade, because it pulls the image that is already pinned. A tree swap inside the container would be thrown away on the next start.
- **No shell to run `jclaw.sh`**: on Windows, install Git for Windows (which provides Git Bash), or run JClaw under WSL.
- **`jclaw.sh` missing or not executable** in the install directory: the installation is not managed by `jclaw.sh`.
- **The install directory is not writable**: the upgrade keeps the old files in a folder inside it, `.jclaw-upgrade`, until the new version answers, and puts the new ones in their place.

Whatever the reason, the release check still runs, and the explanation only appears when there is a newer release to explain. An install already on the newest release reports just that, **up to date**, with nothing to do.

### From the command line

```bash
jclaw upgrade --check                    # report versions, change nothing
jclaw upgrade                            # install the newest release
jclaw upgrade --version v0.17.48 --yes   # pin a release (also how you step back)
```

Re-running the one-line installer over an existing install delegates here too, so it upgrades rather than replacing your data.

### Java runtime

Shows the Java version JClaw runs on and its vendor, **Zulu** or **Temurin**, and checks that vendor's catalog for the newest patch of the same version, for example 25.0.5 when you run 25.0.4: Azul's catalog for Zulu, and Adoptium's for Temurin. It never offers a new major version. Like the release check, the answer is kept for an hour.

Azul sometimes ships a fix as a new build that keeps the Java version. The panel offers that build too and names it by its Zulu build number, for example **Zulu 25.38.107 is available to replace Zulu 25.38.105 (Java 25.0.5).**

JClaw updates only its own Java: the `jre` folder in the JClaw folder, such as `~/.jclaw/jclaw/jre`, which the one-line installer sets up. On a Java you installed yourself, JClaw can switch to its own. In a container or a source checkout, the panel only tells you what is available:

- **On the installer's Java**, a newer patch shows **Download Java 25.0.5**. JClaw downloads it from the vendor it runs, Azul or Adoptium, while it keeps running, checks it against the SHA-256 that the vendor publishes, and keeps it waiting in `data/`. The panel then says **Java 25.0.5 will be installed at the next restart.**
- **On a Java you installed yourself**: **Java 25.0.5 is available from your JDK's vendor.** Update it the way you installed it, or use **Switch to Zulu** or **Switch to Temurin**. This downloads that vendor's newest JRE 25 and checks it in the same way, and the next start installs it as the `jre` folder in the JClaw folder. JClaw runs on it from then on and keeps it patched. Your own Java stays installed. JClaw switches only to Java 25, the version it is tested on, and it never switches to an older patch of the version you run. A source checkout shows no switch, because its Java belongs to its developer. Neither does a WSL install made by `install.ps1`, which runs from your Windows folder: for a Java that JClaw keeps patched there, run the `install.sh` one-liner inside the distro instead.
- **In a container**: **The runtime comes with the Docker image.** Pull a newer image instead.
- When there is nothing newer, the panel says **Up to date.** If the catalog cannot be reached, it says **Couldn't check for a newer Java.** and offers **Check again**.

A newer Zulu patch also says what kind of release it is, for example **Java 25.0.5 is a security and bug-fix release.**, followed by an **Azul's latest release notes** link. That page always shows Azul's newest release. This is the patch the panel offers, except for a short time after Azul ships a new one. A security-fix release carries only security fixes. When Azul's catalog does not say, only the link shows. A newer Temurin patch links to its own notes on Adoptium's site, for example **Release notes for Temurin 25.0.5.1**.

#### Zulu or Temurin

The installers put Azul's Zulu in the `jre` folder. On that Java the panel also offers **Switch to Temurin**, Eclipse Temurin from the Adoptium Working Group, and on Temurin it offers **Switch to Zulu**. Both are builds of the same OpenJDK under the same license, so JClaw runs the same on either. What differs is who builds the Java and stands behind it.

A switch downloads the other vendor's newest Java of the same version and checks it against the SHA-256 that vendor publishes, while JClaw keeps running. The next start installs it, and the Java it replaces is kept as `jre.previous`. From then on, every patch, from the panel and from the daily check, comes from the vendor JClaw runs on. The panel names a waiting switch by its vendor, for example **Temurin 25.0.5.1 will be installed at the next restart.**

A switch to the same version is allowed. A switch to an older version is not, because it would take fixes away, and the panel says so in place of the button, for example **No switch to Temurin. Temurin 25.0.5 is older than the Zulu 25.0.5.1 JClaw runs on, so switching to it would undo fixes.** The panel also offers no switch where Adoptium has no Temurin JRE for your system, its operating system, processor and C library, and says that instead. A container and a source checkout show no switch.

There is no switch either to a vendor whose Java does not start on your system. The panel says why, for example **No switch to Zulu. Zulu cannot run on this system (Linux aarch64): it did not start when JClaw tried it here.** JClaw learns this in two ways. The one-line installer may find that the Zulu it downloaded does not start, and then it sets JClaw up on your own Java. Or a start may find that a downloaded Java does not start. That start keeps the current Java, and **Last start:** says so, for example `kept the host's Java 25.0.3: Zulu 25.0.5.1 cannot run on this system (Linux aarch64)`. JClaw remembers each vendor on its own, because Zulu and Temurin are built differently: when one does not start, the other may, and the panel still offers it. It keeps this in `data/java-runtime.unrunnable` in the JClaw folder, for example `~/.jclaw/jclaw/data/java-runtime.unrunnable`. If you change your system so that it can run that Java, delete this file, and the panel offers the switch again.

JClaw also checks on its own, each time it starts and then once a day, with no page open, in the catalog of the vendor it runs. On the installer's Java it downloads a newer patch the same way as **Download Java 25.0.5**, and a notification says so, for example **Java 25.0.5, a security and bug-fix release, is downloaded and installs the next time JClaw restarts. Restart from Settings > Maintenance > Java runtime when it suits you.** On a Java you installed yourself, the notification only says that the patch is available and that you update that Java the way you installed it. Each build is downloaded and announced once: if you **Cancel** a download, JClaw does not download that build again, only a newer one. If a newer patch comes out while an older one waits for the restart, JClaw downloads the newer one in its place, and the notification says so. A switch to the other vendor that waits for the restart is never replaced this way. A container and a source checkout are not checked. If the download fails, JClaw tries again at the next check. If the same build fails on two daily checks in a row, a notification says why, for example **Java 25.0.5.1 could not be downloaded on two daily checks in a row: the download came from objects.githubusercontent.com, and JClaw downloads Temurin only from github.com/adoptium or release-assets.githubusercontent.com. JClaw tries again at each daily check, or try it now from Settings > Maintenance > Java runtime.** If JClaw cannot check the vendor's catalog on three daily checks in a row, a notification says so, for example **JClaw couldn't check Azul's catalog for a newer Java on three daily checks in a row, so it cannot tell whether Java 25.0.4 has a newer patch.** Checks less than 20 hours apart, such as one at a restart soon after another, count as one daily check. Each comes only once: once for each build, and once for each time the catalog is out, until a check works again. On a Java you installed yourself, only the catalog notification comes. Until a check works again, the panel shows the last failure after **Last daily check:**, with the time it happened. To keep the notification but stop the download, set `javaRuntime.autoDownload` to `false` with `POST /api/config`; the notification then says **Download it from Settings > Maintenance > Java runtime; it installs the next time JClaw restarts.**

The new Java is installed the next time JClaw starts, whatever starts it. Nothing restarts on its own, not even after a download JClaw started itself: use **Restart now** when it suits you, or **Cancel** to throw the download away. The first start on the new Java takes longer, because JClaw rebuilds its startup cache (the AOT cache under **Restart**). On Windows there is no cache, so the panel does not mention it.

At that start, `jclaw.sh` checks the download's SHA-256 again, unpacks it, and runs the new `java` before it swaps the folders. The Java it replaces is kept as `jre.previous`, one copy, replaced at the next update. If any check fails, JClaw keeps the current Java, starts normally and drops the download. **Last start:** in the panel shows what happened, for example `upgraded 25.0.4 → 25.0.5`, `upgraded Zulu 25.38.105 → Zulu 25.38.107 (Java 25.0.5)` for a new build of the same version, or `kept Java 25.0.4: Java 25.0.5 failed its SHA-256 check`. After a switch between vendors it shows, for example, `switched Zulu 25.0.5.1 → Temurin 25.0.5.1`, and the new Java must report the vendor and version the download named, or JClaw keeps the current one. After a switch from your own Java it shows, for example, `switched from the host's Java 25.0.3 to Zulu 25.0.5 at /home/me/.jclaw/jclaw/jre`, and if a check fails, JClaw keeps running on your own Java and says why, for example `kept the host's Java 25.0.3: Java 25.0.5 failed its SHA-256 check`. On Windows the download is a zip, which `jclaw.sh` unpacks with `unzip` or, without it, Windows' own `tar.exe`.

To go back to the previous Java by hand, after an update or a switch between vendors, stop JClaw, then in the JClaw folder rename `jre` to something else and `jre.previous` to `jre`, and start JClaw again. A switch from your own Java keeps no `jre.previous`: to go back to your own Java after one, stop JClaw, rename `jre` to something else, and start JClaw again.

Up to version 1.1.22, JClaw kept its Java beside its folder, such as in `~/.jclaw/jre`. The first start of a newer version copies that Java into the JClaw folder, and runs on the copy. After it, JClaw no longer uses `~/.jclaw/jre`, `~/.jclaw/jre.previous` or `~/.jclaw/jre.staged`, and you can delete them. JClaw starts on no Java that appears beside its folder later, because a command that an agent runs can write there. In the JClaw folder, no such command can change the Java. If you put a Java there yourself and want JClaw to run on it, copy it to the `jre` folder in the JClaw folder, and start JClaw again.

### Restart

Reboots this JClaw instance without a shell. The **Restart** button hands off to `jclaw.sh restart`, the same command you would run by hand, so the stop/start sequencing, stale-lock cleanup and port checks are identical either way.

Before it acts, the panel shows what the reboot will interrupt: task runs and subagent runs currently in flight. Restart is deliberately **not** blocked when work is running, because the moment you most want to reboot is usually the moment something is stuck. So the counts are there to inform the confirmation, not to veto it. In-flight chat streams are cut as well.

The Main Agent can restart JClaw for you too. Ask it in a conversation. It first checks what the restart would interrupt and tells you, then asks for the restart. JClaw waits for the agent to finish that reply, for up to a minute, and then stops, so the reply is kept. If JClaw is stopped another way during that wait, for example with `jclaw.sh stop`, the restart is dropped and JClaw stays stopped. The agent can only say the restart was requested. Once JClaw is back, the conversation where you asked gets a message that begins "JClaw is back after the restart you asked for." It says when JClaw went down, when it was back, and how the restart went. If it worked, it also gives the time the whole restart took. That can be longer than the time between the two, because JClaw first finishes the requests still open. The agent sees this message in the conversation on its next turn. It does not check on the restart by itself: it tells you that you can ask it how the restart went. Messages that were waiting in that conversation, and any you send before JClaw stops, run after it, in the order you sent them. The restart is a write through its `jclaw_api` tool, which [Tool Approvals](#settings-tool-approvals) decides. A scheduled task cannot restart JClaw, because the restart would cut off its own run, which then never runs again. No other agent can restart JClaw.

Once JClaw is back after a restart, an upgrade, or a database restore, repair or compaction started from JClaw, it also tells you in your own direct message on each agent's channel that has one: the Telegram owner (**telegramUserId**), the Slack **owner user id**, and the WhatsApp-Web **owner number**. Each message comes from the agent on that channel. It says what stopped JClaw and who asked for it, when JClaw went down and when it was back, in the [Timezone](#settings-timezone) set here, and whether it worked or what failed. For a restart that worked, it also gives the time the whole restart took. It never goes to anyone else, or to a group. A WhatsApp Cloud API binding gets no message, because its default target may not be you. If a message cannot be sent, JClaw tries again three more times over about two minutes. If JClaw stops again before every message is sent, the next start sends only the ones still missing. When JClaw stops several times before one of these messages goes out, you get one message, about the last stop. A JClaw page in your browser shows the message in a bar at the top, and so does a page you open, or one that reconnects, up to 10 minutes later. If it worked, the bar fades away by itself after 8 seconds. It waits while your mouse pointer is on it, while the keyboard focus is in it, or while its tab is hidden, and then counts the 8 seconds again from the start. If something failed, or JClaw could not tell whether it worked, the bar stays until you close it with the **X** at its right end. You can close a bar that would fade the same way. A bar you closed, or one that faded, stays closed, even after you reload the page.

The page reconnects on its own: it waits for the backend to go down, then polls until it answers again, then reloads. While it waits, the panel lists each step of the restart as it happens, with the seconds each one took:

- **Stopping JClaw**
- **Installing Java** followed by the version being installed, for example **Installing Java 25.0.5**, only when a downloaded Java is waiting (see **Java runtime**)
- **Precompiling** and **Building the web app**, only in a source checkout. One that is not needed reads **(skipped, up to date)**.
- **Rebuilding the startup cache**, only when the AOT cache has to be built again. This never appears on Windows, where there is no cache.
- **Starting JClaw (connecting channels)…**, until JClaw answers

Once JClaw answers, the panel shows the channels it runs, for example **Channels running: Telegram, Slack**, and **MCP servers: 2 of 4 connected…** until every MCP server has connected or given up. It waits at most 30 seconds for them, then reloads. If the restart fails, the panel says so instead of waiting, for example **The restart failed: JClaw did not start. See logs/restart.log.** If **Building the web app** fails its HTML check, the message names the page and the problem, for example **The restart failed: the built web app failed its HTML check: index.html breaks the HTML standard (no-dup-id). See logs/restart.log.** The log lists every problem the check found, and the web app built before stays in place. After a failed restart JClaw is not running, so start it again from the shell with `jclaw.sh start`, which also takes the port back from the stand-in (otherwise the stand-in keeps the port for up to 5 minutes to show the failure). The **Restart now** button under **Java runtime** shows the same steps.

While no JClaw is running, `jclaw.sh` runs a small stand-in on JClaw's own port (and on 9443 when HTTPS is on). It answers only this list of steps, and only to your signed-in session. Every other request gets an error until JClaw is back. When the stand-in cannot run, for example in Docker or when Java cannot start it, the panel shows **Waiting for the backend to come back… (12s)** instead, and the restart itself is not affected.

In a container, Restart stops the container, and the panel says it **starts again only if the container has a restart policy**: the Docker Compose file sets `restart: unless-stopped`, and a plain `docker run` needs `--restart unless-stopped`.

Two details worth knowing:

- **In dev mode** only the Play backend is restarted. The Nuxt dev server on port 3000 keeps running; bouncing it would kill the very server that rendered the page you clicked from.
- **In a source checkout** a production restart may recompile Java sources and rebuild the SPA. Each step is skipped when nothing it builds from changed, so this is usually quick. On one Mac in December 2026, two restarts with nothing to build took about **7 s** each. Rebuilding the SPA added about 6 s, and recompiling the Java sources 24 s, or 47 s while the Mac was busy; a recompile can take a few minutes. The panel errs long when sizing how long it waits for the backend to return (15 minutes for a source checkout), so a genuinely slow restart is still survivable.

The **AOT cache** switch below the button decides whether JClaw starts from a cache of the Java classes it loads. With the cache, a start is about a second faster. To build the cache, JClaw runs once: the first start after you switch it on, after an upgrade, or after Java or the JVM settings change starts and stops JClaw one extra time before the real start. The switch takes effect at the next start or restart. It does not change the instance that is running now.

**Last start:** shows what the most recent start did with the cache, for example `in use` or `off (switched off in Settings)`. The cache needs Java 25.0.4, 26.0.2 or 27 or later, and it does not work on Windows. In those cases JClaw starts without it, and **Last start:** says why. From a shell, `JCLAW_AOT=off ./jclaw.sh start` starts once without the cache.

If this install has no `jclaw.sh` that can run, or no shell to run it, the button is disabled and says why; there is nothing to hand off to. Helper output goes to `logs/restart.log`, which is the first place to look if the app does not come back.

### Password

JClaw stores the admin password as a PBKDF2-SHA256 hash in the Config DB. The **Reset** button wipes the stored hash and signs you out. On the next access you will be routed to the setup screen to choose a new password.

When you choose a password it must be **at least 12 characters** (longer passphrases beat added symbols; length matters most), and the setup screen shows a live strength meter as you type. JClaw rejects passwords found in a known public breach: the check uses [Have I Been Pwned](https://haveibeenpwned.com/) via k-anonymity (only a short prefix of the password's hash leaves the host, never the password itself) and falls back to a bundled common-password list when that lookup is unavailable. Repeated failed logins from the same source are temporarily throttled.

## Auto-update model prices

A **Pricing** subsection at the top of LLM Providers, with one opt-in toggle: **Auto-update model prices nightly**. When on, JClaw keeps your configured models' prices current once a night. A provider that publishes prices in its own model list, as OpenRouter and Together do, sets them from that list; any price it leaves out, and every price of a provider that publishes none, comes from the community-maintained `model_prices_and_context_window.json` at `github.com/BerriAI/litellm`. A price you enter or change in a model's form is kept as you entered it, and the form says which ones those are; clear a price to let the refresh update it again. A model its provider no longer lists keeps the prices it has, and once the refresh has missed it on three nights running, JClaw removes it from the provider's models. Two kinds stay: a model whose name before a colon is still listed, such as an OpenRouter `:floor` variant, which no list names; and a model an agent, a live task or a setting still uses, which JClaw alerts you about once so you can point each use at another model. A chat that had chosen a removed model goes back to its agent's model, and JClaw alerts you to that too. **Refresh now** names the models it removed. If a provider's model list cannot be read on a night, that provider only gets its missing prices filled, and **Refresh now** names it. The refresh also reads Ollama's published per-model rates (input, cached input and output, and the off-peak rates where Ollama lists them) from `ollama.com/pricing`, which the Dashboard's Chat Cost prices Ollama Cloud turns at (see [Chat Cost](/guide#logs-and-dashboard-chat-cost)); until it has read them once, Ollama Cloud shows there as a plain chip. Each read updates every model the page lists. A model the page leaves out keeps its last rates until three reads spanning two days have missed it, and is then dropped. A page that lists no models, or fewer than half of those JClaw has, looks broken, so JClaw keeps the rates it has, unless the same short list comes back on three reads spanning two days; then it replaces them. **Refresh now** reports how many models' rates it read from Ollama, and any Ollama Cloud warnings, such as a broken page or a change to its off-peak hours. Off by default; the toggle is explicit so the outbound calls are a deliberate opt-in. A **Refresh now** button runs the refresh immediately; it is disabled while the toggle is off.

## LLM Providers

The most important section. Each row is a model provider JClaw can talk to:

- **Ollama (local or cloud)**: runs models on your hardware or on Ollama's cloud. Set the base URL; no API key needed for local.
- **LM Studio, vLLM, llama.cpp**: other self-hosted, OpenAI-compatible servers running on your own hardware. Set the base URL (vLLM defaults to `http://localhost:8000/v1`, llama.cpp to `http://localhost:8080/v1`); no API key needed. With Ollama Local these make up the **Local** group of the provider list.
- **OpenRouter, TogetherAI**: aggregators serving many vendors' models. Same shape: base URL + API key.

Those are the rows a new install starts with. To add another provider, click **Add provider** at the top of the section and fill in the form:

- **name**: lowercase letters, digits and hyphens, at most 64 characters. Settings and agents refer to the provider by it, so it cannot change later, and a name already in use is refused.
- **displayName**: optional, the name to show instead.
- **type**: **OpenAI-compatible**, which most providers are, **Anthropic-compatible** or **Ollama**.
- **baseUrl**: the address of the provider's API.
- **local**: tick it only for a server you host yourself. It puts the card in the **Local** group and lets memory features send text there.
- **apiKey**: you can leave it empty and add it on the card later, but the provider stays inactive until it has one. If you tick **local** and leave the key empty, JClaw saves the provider's name as the key, so a server that needs none works at once.

**Save** adds the card and scrolls to it, and **Cancel** adds nothing. Then add the provider's models on its card, with **Discover models** or one at a time.

To delete a provider you added, click the trash icon at the top of its card and confirm. The provider goes with its API key, its models and its billing settings, and you cannot undo it. The providers a new install starts with have no trash icon and cannot be deleted: turn off the ones you do not use. While an agent, a task that can still run, or a setting uses the provider, the delete is refused and the card lists each one, so switch them to another provider first. The primary provider counts as such a setting, and so do memory embeddings and reranking while they are on. A chat that picked one of its models goes back to its agent's model.

The Main Agent can add a provider for you too, and delete one that was added, under the same rules. It adds one with `POST /api/providers`, which takes the billing and the models in the same call, and deletes one with `DELETE /api/providers/<name>`. Writing a provider's `provider.<name>.baseUrl` and `provider.<name>.apiKey` with `POST /api/config` gives it a card too.

For each provider you can:

- Set the **API key**: stored encrypted in the Config DB (see [Encrypted credentials](#settings-encrypted-credentials)), and never shown back once saved.
- Set the **base URL** (most providers ship with a sensible default).
- Mark **Enabled / disabled** to hide the provider from the agent picker.
- Edit **local**: the provider's Remote/Local classification (`provider.<name>.local`). It decides which section the card appears under, and it is what lets a provider serve memory embeddings and reranking. Seeded `true` for Ollama Local, LM Studio, vLLM and llama.cpp, so only their cards have a **local** row; absent means remote, and a remote card has no row, so declaring one local takes `POST /api/config`. Declare a provider local only when you host it yourself: memory text is sent there whenever it serves those features.
- See the **paymentModality**: how the provider bills you. `PER_TOKEN` estimates cost per turn from model pricing; `SUBSCRIPTION` ignores per-token pricing and pro-rates a flat monthly fee instead. The providers a new install starts with support one each, so theirs shows locked; any other provider supports both and lets you pick, unless it is declared local, which leaves it with no row.
- Set **subscriptionMonthlyUsd**: shown only when the modality is `SUBSCRIPTION`: the monthly USD you pay the provider, which the Dashboard's Chat Cost **Subscription** block pro-rates to the selected window (`monthly × window_days / 30`).
- Set **subscriptionStartedAt**: shown only when the modality is `SUBSCRIPTION`: the day the subscription began, picked as a date. Chat Cost counts every window's fee from it at the earliest (or from the last Chat Cost reset, if that is later), so the **All** window's fee is `monthly × days since it / 30` and its money's-worth verdict weighs what you have paid. Left empty, **(not set)**, the last 7 and 30 days keep their full length and **All** counts from the provider's first turn. A date after today, or before 2020, is refused, and the card says why; so is Save with the date cleared or only partly typed. To clear the date, open the row and use **Remove**. Once it is set, **Measure from** on Chat Cost's Ollama Cloud card on the Dashboard picks whether the money's-worth verdicts count from this date or from the last reset (`provider.<name>.subscriptionMeasureFrom`: `start-date` or `reset`, the default); the fees in Chat Cost's tables count from the later of the two either way.
- Set **displayName** (`provider.<name>.displayName`): the name the provider is shown by on its card, in every model list, on the Agents page and on Chat Cost, at most 64 characters on one line, and not a name, built-in label or display name another provider already goes by, case ignored. Empty, a provider a new install starts with shows its own label (OpenRouter, Ollama Cloud) and any other its name. The provider's own name, the one routes, settings and agents use, never changes, and wherever a display name could hide it, it shows too: under the display name on the card, and beside it wherever you pick a provider or a model, as "Team Claude (anthropic-direct)". The Main Agent can set it too, with `PUT /api/providers/<name>/display-name`.
- See **type** (`provider.<name>.type`): how JClaw talks to the provider, `openai-compatible`, `ollama` or `anthropic-compatible`, which decides its chat requests, how **Discover models** reads its catalog, and whether its card offers **useNativeApi**. A provider created with `POST /api/providers` has this row, `openai-compatible` unless it was created with another type; the providers a new install starts with have none, and their name decides.
  An `anthropic-compatible` provider, such as Anthropic's own API at `https://api.anthropic.com/v1`, sends its chats to the Anthropic Messages API (`/messages`), caches the system prompt and the conversation so far, and reads its catalog from `/models`, which fills each model's context window, output limit, vision and thinking levels but no prices, so enter those yourself. A model that cannot turn thinking off is marked always-thinking and, with thinking off, runs at its lowest level. Image captions, video interpretation and speaker diarization still send `/chat/completions` requests, so a provider picked for one of them must also serve that path.
- Set **keepAlive**: Ollama Local only (`provider.ollama-local.keepAlive`, default `5m`): how long a model stays loaded between requests. `-1` keeps it loaded for good; longer values hold GPU memory per model.
- Toggle **useNativeApi**: Ollama providers only (`provider.<name>.useNativeApi`, default off): send chat requests to the daemon's native `/api/chat` instead of the OpenAI-compatible endpoint. The request semantics are the same; the response adds the daemon's own timings (loading the model, reading the prompt, writing the reply), shown in each message's [usage popover](/guide#chat-per-message-usage) and as histograms on the Chat Performance dashboard. A local daemon reports all of them; Ollama Cloud reports the model time only. If the address serves no `/api/chat` (a gateway that exposes only the OpenAI surface), the request falls back to the OpenAI-compatible endpoint and the event log says so.
- **Cloud usage**: Ollama Cloud only, shown once its API key is set. At the top, **Session usage** and **Weekly usage** bars show how much of each limit you have used and when it resets, as the Usage page of your ollama.com settings does. A bar turns amber at the Model Router's **Downshift at** and red at **Exhausted at**. A monthly plan has no session or weekly limit, so instead a **Credit usage** bar shows how much of this period's included credit you have used, the share the budget guard reads, colored at the same thresholds, and **Included credit** shows what is left of the allowance and when it renews. **Purchased credit** shows what is left of credit you bought, on either kind of plan. If JClaw does not answer, the block says "Could not read quota from Ollama Cloud." with a **Retry** button.
  Below them, pick **24h**, **7d** or **30d** to see how many requests your account made. Each bar is one period as Ollama reports it, such as one day, with its request count. The longest bar is the busiest period. The period still running is marked "in progress". **Total** is the count for the whole range. **Requests by model** lists the models you used most in the range, up to ten, and **Other models** counts the rest. Ollama's days are UTC days. If JClaw gets no answer, the block says "Could not read usage from Ollama Cloud." with a **Retry** button.
  JClaw asks ollama.com at most once a minute for each range and for your limits or, on a monthly plan, your credit. The Model Router reads the same answers, so one request serves both. Ollama allows 10 requests a minute. If it answers that there were too many, JClaw waits as long as Ollama asks before it asks again, up to an hour.
- **Manage models**: expand the row to see every model you have registered for the provider, with its prompt/completion/cached/cache-write prices, thinking-mode classification (always-thinks / capable / off), and capability pills (thinking, vision, audio, video, and **no tools** for a model that cannot call tools). A model's ID is fixed once it is added: to change it, delete the model and add it again. **Delete model** is refused while an agent, a task that can still run, or a setting uses the model. The message lists each one, so switch them to another model first. A chat that picked the model goes back to its agent's model. Editing or adding a model also sets:
  - **Context Window**: the model's context in tokens. `0` means unknown and is flagged, because compaction and `/usage` depend on it; enter it from the provider's docs. When llama.cpp refuses a request as too long, JClaw tries the agent's fallback model, if it has one, then resends the request once, shortened to fit the context the server reported. When that context is smaller than this value, JClaw uses it in place of this value for the model until JClaw restarts, you save or clear the provider's **baseUrl**, or you add, edit or delete one of the provider's models: later turns, summaries and side answers on the model are shortened to fit it before they are sent, compaction and the context meter count against it, and the Model Router sends a conversation too long for it to another model. A request it takes over in a reply as an agent's fallback is shortened the same way; a side question's is not. If the refusal stands and the server's context is smaller than this value, the error in the web chat names both and asks you to lower this value to the server's or raise the server's context size. After raising it, edit the provider's **baseUrl** and save it unchanged, or restart JClaw: until then JClaw keeps fitting requests to the smaller size, so the server never refuses one to report the larger. Saving a model without changing it does not do this.
  - **Max Tokens**: the output cap sent with each request, lowered to what fits in the context window beside the prompt. `0` sends no cap, leaving the provider's default.
  - **Levels**: shown with **Supports Thinking**: the reasoning-effort levels the model accepts, comma-separated, lowest first (`low, high, max`). Blank means `low`, `medium`, `high`; the first level is what an always-thinking model uses when none is chosen.
- Set **leaderboardUrl** (`provider.<name>.leaderboardUrl`): the page whose ranking orders **Discover models** and feeds its leaderboard filter. Seeded as `https://openrouter.ai/rankings` for OpenRouter and blank for Ollama Cloud and TogetherAI, the only providers with this row; another provider takes it through `POST /api/config`. Blank, or a page that cannot be fetched, leaves the catalog in name order.
- **Discover models**: pull the provider's live model catalog and pick which to register, with the provider's own price hints filled in. Each catalog entry's capability badges are confirmed by the provider or guessed from the model name (a trailing `?`, e.g. `video?`, marks a guess). Filter the catalog by capability (vision / audio / video / thinking), by cost (free / paid, offered when the provider has free models), and by leaderboard rank. A llama.cpp server also says which reasoning-effort levels its model accepts, and they fill in the model's **Levels** when you add it. A llama.cpp server set up to serve several models says so only for the models it has loaded, and **Discover models** never loads one: load a model on the server before you discover it, or type its levels yourself. A model already on the list keeps its levels: type the server's levels into its **Levels** yourself. Agents and chats set to a level the model's **Levels** leave out are sent with reasoning off.

If no provider is configured, no agent can answer. That is the most common cause of "the agent is not replying." The [Agents](/agents) page shows a yellow **provider not configured** badge on rows whose provider is missing its key.

### Primary provider

**Primary Provider** (`llm.primaryProvider`) is the provider memory embeddings use when none is set for them. Not pinned, it is the first configured provider in alphabetical order. Only a configured provider can be chosen, and the change applies immediately.

Agents never fall back to it. An agent whose own provider is not configured runs on its fallback provider and model (step 4 below). Without a fallback, its turn fails with a message that names the missing provider.

### When a provider misbehaves

Every model call runs through the same four-link chain, so a slow or broken provider costs you a bounded amount of time and then gets routed around:

1. **Timeout.** A call that is not streamed gives up after 180 s. Subagents, scheduled tasks and other replies that run without a chat window open are streamed behind the scenes, so silence limits them, not length: a long answer keeps going while text keeps arriving (see the stream budgets below).
2. **Retry.** JClaw retries a failed attempt up to three times with a short backoff (a `Retry-After` header from the provider is honored, capped). A 4xx (a request JClaw got wrong, or an exhausted balance) is not retried at all. A rate limit (HTTP 429) is the exception: JClaw waits as its `Retry-After` asks, up to 60 s, and tries again. An attempt that timed out is not retried when the agent has a fallback: the call moves to the fallback at once.
3. **Circuit breaker.** Each provider has its own breaker. Three exhausted calls in a row, or half of the last ten, open it. While it is open, every call to that provider fails in microseconds instead of spending another retry loop. After 60 s it lets three probe calls through, closes again if they all succeed, and re-opens if one does not. A 4xx never counts against the breaker, except a rate limit (429) that is still refused after the retries. So a bug in a prompt cannot trip it on a healthy provider.
4. **Fallback.** If the agent has a fallback provider and model set on its [Agents](/guide#agents) page, a call the primary fails, after its retries or because its breaker refuses it, runs there instead, on the fallback's own model. In a reply, the fallback gets a request made for it: as much of the conversation as its own context window holds, its own output limit and thinking level, and each picture, voice note or video itself if its model takes it. Without a fallback, the turn fails fast. A primary that is not configured at all, because it was deleted or its key was cleared, sends the whole turn to the fallback from the start. With no fallback, the turn fails and names the missing provider. JClaw never sends it to another provider instead. The synchronous path (tool loops) fails over on every round. A reply that streams to someone watching, in an open chat or on a channel, fails over when the breaker refuses the call or when the call fails *before any token has been sent*, such as a refused connection or a server error, including the continuation round after a tool call. Once tokens have reached the screen another provider cannot silently take over, so a failure after that ends the turn. It is one hop: the fallback's own breaker is honored and nothing chains further. When the agent's main model refuses the format of a picture or voice note, the call goes to the fallback first. The fallback gets the picture or voice note itself if its model takes it, and a description or transcript if not (see [Attachments](/guide#chat-attachments)). Only if the fallback refuses the format too does JClaw send the request again, to the main model first, with a description in place of the picture or a transcript in place of the voice note. With no fallback, JClaw does that as soon as the main model refuses. On Auto (`router/auto`), a refused picture or voice note works the other way round: JClaw first sends the description or transcript to the same model, and moves to the router's next model only if that fails too. A voice note with no transcript goes straight to the next model. Any other failure moves there once the call's own retries are used up, a timeout at once, and not for one call only: the next model writes the rest of the reply (see [Model Router](#settings-model-router)). Memory auto-capture follows the same fallback, unless the agent has its own auto-capture model override, in which case that override is the whole choice; and it stands aside while a provider's breaker is probing, so the next user turn is the probe rather than a background extraction.

Streaming has two hazards a timeout alone cannot see, and each has its own budget:

- **A stream that never starts.** A provider (or a proxy in front of it) that keeps the connection alive with SSE comments while producing nothing resets the read timeout forever. JClaw abandons a stream that has produced no chunk for **10 minutes**, records it as a failure, hangs up the socket, and moves the call to the agent's fallback if it has one, or ends the turn with an error if it does not. The budget is generous on purpose: a cold local model loading weights legitimately takes minutes before its first token.
- **A stream that stalls mid-answer.** A gap of more than **30 s** between chunks marks the call as slow, and enough slow calls open the breaker just as failures do. The stream itself is only ended, turn released, socket closed, after **5 minutes** of silence, because a local model re-evaluating its context mid-generation pauses for tens of seconds and that is not yet a reason to lose the rest of the answer. A stream that resumes in between keeps its turn.

Once a provider has been called, its card shows its breaker's state, with **Isolate** or **Restore** to move it by hand; the [Dashboard](/) lists every breaker that is not serving under **Circuit Breakers** (see [Logs & Dashboard](/guide#logs-and-dashboard)). The thresholds above are the defaults; change them under **Circuit breaker tuning** at the foot of this section. Saving re-tunes every provider breaker that is currently closed. An open or recovering breaker, including one you isolated, keeps its state and its old tuning until JClaw restarts. The stream budgets apply from the next stream.

| Key | Default | Meaning |
|-----|---------|---------|
| `llm.breaker.failure-rate` | 50 | Percent of recent calls that must fail to open the breaker, 1–100. |
| `llm.breaker.window` | 10 | How many recent calls the failure and slow-call rates are computed over, 1–10,000. A larger value saved before this limit existed counts as 10,000. Not below `llm.breaker.min-calls`. |
| `llm.breaker.min-calls` | 3 | Calls needed in the window before a rate is judged at all. From 1 to `llm.breaker.window`; a larger value saved before this limit existed counts as the window. |
| `llm.breaker.consecutive-failures` | 3 | Failures in a row that open the breaker whatever the rate. `0` turns this rule off. |
| `llm.breaker.wait-seconds` | 60 | Seconds the breaker stays open before letting probe calls through. |
| `llm.breaker.half-open-probes` | 3 | Probe calls that must all succeed to close the breaker again. Minimum 1. |
| `llm.breaker.stall-seconds` | 30 | A gap between stream chunks longer than this marks the call as slow. `0` turns slow-call detection off. |
| `llm.breaker.slow-rate` | 50 | Percent of recent calls that must be slow to open the breaker, 0–100. |
| `llm.breaker.stall-abort-seconds` | 300 | A stream silent this long mid-answer is ended and its turn released. `0` never ends one. |
| `llm.breaker.first-chunk-seconds` | 600 | A stream that sends nothing this long after dispatch is abandoned and counted as a failure. `0` never abandons one. |

Every value is a whole number; JClaw refuses a write outside these bounds.

## Decision Providers

A decision provider answers a question by choosing among the options it is given, with a probability for each, rather than by writing text. JClaw features call it directly, and it never answers a chat. Each provider has one card, which holds what its features share, such as the API key or the server address, and the circuit breaker. A feature's own settings stay on that feature's page.

There are four, in this order: **JEV (TypeSafe AI)**, **Laya**, **Ollama** and **Baseten**. The JEV card shows **configured** once a key is set and **needs API key** until then.

| Key                   | Default   | Meaning                                                                                          |
|-----------------------|-----------|--------------------------------------------------------------------------------------------------|
| `decision.jev.apiKey` | *(unset)* | Your TypeSafe AI key. Masked like every other secret, and refused if it contains spaces or characters outside printable ASCII. |

Saving the key editor without typing anything leaves the stored key as it was.

**used by** lists the two features that call JEV, each marked **in use** when it has chosen JEV:

- [Browser](#settings-browser), where the Jev engine sends TypeSafe AI each step's page content: its address and title, visible text, element labels and form values (but not hidden password fields), with the goal and the text typed earlier in the run. The engine choice stays in Browser.
- [Model Router](#settings-model-router), where the JEV classifier sends the first 4000 characters of each prompt. The classifier timeout and `router.classifier.jev.minConfidence` stay in Model Router.

TypeSafe AI may record or retain what it is sent.

Both features share one **circuit breaker**, shown on the card once JEV has been called, with **Isolate** or **Restore** to move it by hand. Three failures in a row, or half of the last ten, open it for 60 seconds. A failure is a request that could not reach TypeSafe, timed out, or got HTTP 429 or a 5xx; a browser step's retries count as one. A refused key (401 or 403), any other 4xx, or an answer JClaw cannot read never counts. A Model Router classifier timeout counts too, so with JEV keep that timeout at 3 seconds or more. While the breaker is open or isolated, nothing is sent: the Model Router uses its keyword rules, and a Jev browser run ends with an error naming the breaker. Isolating it lasts until the 60-second cooldown ends or you restore it. The thresholds are fixed. The [Dashboard](/) also lists an open breaker under **Circuit Breakers**.

### Laya

The **Laya** card is for Laya, an open-weight decision model under the Apache-2.0 license. You run its server, `laya-serve`, yourself. JClaw calls the address on the card and starts nothing. Install it with `pip install "laya[serve]"` and start it with `laya-serve`; [Laya's model card](https://huggingface.co/convaiinnovations/laya) says how. The card shows **reachable** or **not reachable** for that server.

- **server address** defaults to `http://localhost:8000`, the address `laya-serve` uses on this machine. **Change** sets a different one; JClaw stores the address only when it differs from that default.
- **apiKey (optional)** is the key you started `laya-serve` with, if you set `LAYA_API_KEY`. Leave it unset when the server has none. JClaw masks it like every other secret. JClaw sends the key to the address on the card, whatever that address is, so remove the key before you point the card at a different server. Over an `http://` address the key and your prompts are not encrypted.
- **checkpoints** lists Laya's three models with the context each one reads: `english` **512 tokens**, `multilingual` **1,024 tokens** and `typed-decisions` **1,024 tokens**. Any of them can be the Model Router's classifier: you choose it in [Model Router](#settings-model-router), which the line under the list links to. A checkpoint the server has in memory reads **loaded** after its context, and **Server device** names where the server computes. When the server answers `/health` but says no more, the card still reads **reachable**. If it is `laya-serve` started with a key, set or correct the key to see what it has loaded.
- **used by** lists the [Model Router](#settings-model-router)'s prompt classifier, marked **in use** with the checkpoint's name when the classifier is one of these checkpoints. It sends the first 4000 characters of each prompt, only to this server.

| Key                     | Default   | Meaning                                                                                          |
|-------------------------|-----------|--------------------------------------------------------------------------------------------------|
| `decision.laya.baseUrl` | *(unset)* | The Laya server's address. Absent means `http://localhost:8000`. Loopback and the LAN are allowed; link-local, multicast and `0.0.0.0` are refused. |
| `decision.laya.apiKey`  | *(unset)* | The key `laya-serve` was started with, if any. Masked like every other secret, and refused if it contains spaces or characters outside printable ASCII. |

The Laya card has its own **circuit breaker**, shown once Laya has been called, with **Isolate** or **Restore** to move it by hand. It has JEV's thresholds and counting. A Laya outage never opens JEV's, Ollama's or Baseten's breaker, and theirs never open Laya's. While it is open or isolated, nothing is sent to the server: the Model Router uses its keyword rules, and the route notes that the breaker is open. A refused key (401 or 403) never counts. When a key is stored, JClaw logs a warning that names the Laya key and Settings → Decision Providers.

#### Laya's limits {#laya-limits}

Read these before you rely on a Laya answer. Each fact names its source:

- **Context.** `english` reads 512 tokens per question. `multilingual` and `typed-decisions` read 1,024. Text past that is cut, not refused (Laya's model card). The router's class question and its options take about 170 of those tokens. So `english` read 343 of the 619 tokens in a 3,100-character prompt, and the 1,024-token checkpoints read all of it (measured 2026-10-13 on one written test prompt). When a prompt is cut, the route says how much was read, such as `Laya english read 343 of 619 prompt tokens`.
- **Accuracy.** Its makers call it "a fast base to specialise, not a zero-shot decision engine" (Laya's model card). `english` chose the right class for 33 of 40 prompts, the same as the keyword rules. `typed-decisions` chose it for 31. `multilingual` chose it for 23, and was wrong at probabilities up to 0.96 (measured 2026-10-13 on 40 written test prompts, not live traffic).
- **Confidence.** Laya is over-confident as shipped (Laya's model card). With `router.classifier.jev.minConfidence` at 0.50, `multilingual` answered 34 of the 40 prompts and was right on 20 of them (measured 2026-10-13 on 40 written test prompts, not live traffic).
- **Language.** `english` is English only (Laya's model card).
- **Server.** `laya-serve` listens on every interface with no key unless you set `LAYA_HOST` and `LAYA_API_KEY` (laya-serve's documentation).
- **Memory.** A loaded checkpoint held about 2.1 GB on CPU and 3.2 GB on an Apple GPU (`english`, measured 2026-10-13 and 2026-10-14). By default `laya-serve` loads all three checkpoints at start and keeps two loaded. `LAYA_MODELS` names the ones to load at start, and `LAYA_MAX_LOADED` caps how many stay loaded (laya-serve's documentation). Start `laya-serve` with `LAYA_MODELS` set to the checkpoints you use.
- **Loading.** A checkpoint that is not in memory is loaded on its first request, and downloaded first if it is not on disk (Laya's model card). Loading `english` from disk took 2.4 s, so a first request can outlast a short classifier timeout; the keyword rules answer that turn (`english` on CPU, measured 2026-10-13).

The measurements used laya 0.4.6 on an Apple M4 Pro. There, `english` answered the router's two questions in a median of 0.08 seconds on the GPU and 0.17 seconds on CPU.

### Ollama

The **Ollama** card is for System One decision models, such as `d1` and `tev1`, served by your own Ollama server. Its card shows **reachable** or **not reachable** for that server. The card reads the server's models when the page opens; after you pull a model, click **Refresh** to read them again.

- **server address** defaults to the Ollama Local LLM provider's server without `/v1` (marked **from Ollama Local**), or `http://localhost:11434` when Ollama Local has none. **Change** sets a different one; JClaw stores the address only when it differs from that default.
- **decision models** lists the installed models whose Ollama capabilities include `decision`: first the models that run on your server, then its cloud models, whose names say cloud, such as `clef:cloud` (see [Ollama's cloud models](#settings-ollama-cloud)). Beside each name is how many tokens one request to it may hold, such as **16,384 tokens**: the `num_ctx` its Modelfile sets, or else the model's own context length, which your server's context-length setting can lower. Ollama refuses a longer request rather than cutting it. A model on your server also shows its size and the disk space it takes, such as **9.5B parameters, 11.5 GB on disk**. Anything the server does not state is left out. Any of them can be the Model Router's classifier: you choose it in [Model Router](#settings-model-router), which the line under the list links to.
- **used by** lists the [Model Router](#settings-model-router)'s prompt classifier, marked **in use** with the model's name when the classifier is one of these models. It sends the first 4000 characters of each prompt to that model: to this server for a model on it, and on to ollama.com for a cloud model.

| Key                         | Default   | Meaning                                                                                          |
|-----------------------------|-----------|--------------------------------------------------------------------------------------------------|
| `decision.ollama.baseUrl`   | *(unset)* | The Ollama server's address. Absent means Ollama Local's address without `/v1`, else `http://localhost:11434`. Loopback and the LAN are allowed; link-local, multicast and `0.0.0.0` are refused. |
| `decision.ollama.keepAlive` | `-1`      | How long Ollama keeps the classifier's model loaded. `-1` keeps it until Ollama restarts, `0` unloads it at once, or a number followed by `s`, `m` or `h`, such as `30m`; anything else is refused. |

JClaw loads the classifier's model itself, on a request of its own: at startup, every 30 minutes, when it is chosen, and after a classification times out, because a cold model can take longer to load than the classifier timeout allows. A cloud model runs on ollama.com, so JClaw never loads it. The Ollama card has its own **circuit breaker**, with JEV's thresholds and counting, except that a timeout does not count while a model on the server is still loading. A cloud model never loads on your server, so its timeouts always count.

#### Ollama's cloud models {#ollama-cloud}

A cloud model, such as `clef:cloud`, is one your server hands to ollama.com instead of running it. Read this before you choose one:

- **Privacy.** What it is sent leaves this machine for Ollama, such as the first 4000 characters of each prompt the Model Router classifies. Ollama says it does not train on it.
- **Cost.** Ollama bills each request by its input tokens, which needs a paid plan or usage credits.
- **Setup.** Your server must run Ollama 0.40.5 or later and be signed in to ollama.com. A cloud model appears on the card once your server has it, for example after `ollama pull clef:cloud`; click **Refresh** to see it.

### Baseten

The **Baseten** card is for two decision models from Base Labs, Baseten's research team: `elephant-1` and `mammoth-1`. Baseten runs them. JClaw calls Baseten's own address, `https://inference.baseten.co/v1/systemone`, so there is no address to set. The card shows **configured** once a key is set and **needs API key** until then.

- **apiKey** is your Baseten API key. JClaw masks it like every other secret and sends it only to Baseten.
- **decision models** lists the two models with the context each one reads and its size: `elephant-1` **16,384 tokens, 9B parameters** and `mammoth-1` **16,384 tokens, 27B parameters**. The Model Router sends at most 4000 characters of a prompt, which fits in either. Either can be the Model Router's classifier once the key is set: you choose it in [Model Router](#settings-model-router), which the line under the list links to.
- **used by** lists the [Model Router](#settings-model-router)'s prompt classifier, marked **in use** with the model's name when the classifier is one of these models. It sends the first 4000 characters of each prompt to Baseten.

| Key                       | Default   | Meaning                                                                                          |
|---------------------------|-----------|--------------------------------------------------------------------------------------------------|
| `decision.baseten.apiKey` | *(unset)* | Your Baseten API key. Masked like every other secret, and refused if it contains spaces or characters outside printable ASCII. |

The Baseten card has its own **circuit breaker**, shown once Baseten has been called, with **Isolate** or **Restore** to move it by hand. It has JEV's thresholds and counting. A Baseten outage never opens JEV's, Laya's or Ollama's breaker, and theirs never open Baseten's. While it is open or isolated, nothing is sent to Baseten: the Model Router uses its keyword rules, and the route notes that the breaker is open. A refused key (401 or 403) and a request for payment (402) never count. For each, JClaw logs a warning that names the Baseten API key, or the billing of the account behind it, and Settings → Decision Providers.

#### Baseten's data and billing {#baseten-data}

Read this before you choose a model:

- **What is sent.** For each prompt the Model Router classifies, Baseten gets its first 4000 characters and the two questions the router asks about it: which task class fits, and how hard to think. Nothing else from the conversation is sent.
- **Data.** Baseten states that its Model APIs keep none of the content they are sent, and that it does not use that content to train or improve models ([Baseten's security practices](https://www.baseten.co/security-practices/)).
- **Billing.** Baseten bills your account for each request, by the tokens it reads and writes, at the rates on its pricing page ([Baseten's pricing and limits](https://docs.baseten.co/inference/model-apis/pricing-and-limits)). This guide does not quote a price. If Baseten asks for payment (HTTP 402), the keyword rules decide that turn, and JClaw logs a warning to check the billing of the account behind the Baseten API key.

## Search Providers

Web search engines available to the `web_search` tool. Drag rows to **reorder priority**; JClaw tries the providers in order, and tries the next one automatically if the first fails. Each row shows three states:

- **active**: enabled *and* API key configured.
- **needs API key**: enabled but the key is missing.
- **disabled**: turned off.

Available providers: **Exa**, **Brave Search**, **Tavily**, **Perplexity**, **Ollama**, and **Felo**. Each row links to that provider's signup page. Perplexity additionally exposes a `recencyFilter` (hour / day / week / month / year / none) so the LLM does not echo stale snippets.

## Proxy Providers

The proxy that `web_fetch` and `web_scrape` send their requests through. It covers every way a page is fetched: the plain fetch, the browser-impersonating fetch and the full browser render, as well as `robots.txt` and sitemap requests. Nothing outside scraping uses it. Choose one of three cards:

- **None** connects directly. It clears the proxy's address and leaves the username and password stored but unused.
- **DataImpulse** fills in DataImpulse's gateway and login syntax from a few fields.
- **Manual** takes any proxy's address and credentials as they are.

The card marked **saved** is the one in effect. Whichever card you use, only the `web_scrape.proxy.*` keys below are stored: a card writes them from its fields and reads them back when the page opens, and the **enabled** switch below the cards turns the proxy on and off. Saving a proxy also switches it on. A saved password stays with the host it was saved for: it shows as dots and is kept while the host stays the same, and saving a different host clears the stored username and password before the new URL is written, so a password never reaches another proxy. JClaw shows a proxy in the DataImpulse card when its address is `http://gw.dataimpulse.com` or `http://74.81.81.81` on port 823 or on a sticky port from 10000 to 20000; any other address opens in Manual.

**DataImpulse**

DataImpulse gives each plan type its own login and password, under **Proxy Access** in the [DataImpulse dashboard](https://app.dataimpulse.com/). The card keeps one of each for **Residential**, **Premium Residential**, **Mobile** and **Datacenter**, and the radio button labelled with a plan's name picks the one the proxy connects with. A plan can be picked once it has both a login and a password; switching plans changes only which credentials are sent, and the others stay saved. The country, rotation, session and gateway below are shared by every plan.

| Field             | Meaning                                                                                  |
|-------------------|------------------------------------------------------------------------------------------|
| login             | Each plan's proxy login, as the dashboard shows it, without any parameters.              |
| password          | Each plan's proxy password. A saved one shows as dots with a pencil to change it, and is kept unless you change it. |
| plan name         | The radio button beside each plan; the one selected is the plan the proxy uses.          |
| country           | Two-letter country codes, separated by commas: `de`, or `de,au`. Empty uses any country. |
| rotation          | **Rotating** gives a new IP address for every request, on port 823. **Sticky** keeps one address for a session, on port 10000. |
| session minutes   | Sticky only: how long one address is kept, 1 to 120. Empty uses DataImpulse's default of 30. |
| gateway           | Where JClaw connects: `gw.dataimpulse.com`, which DataImpulse recommends, or `74.81.81.81`, the same gateway by its address, for a network whose DNS blocks the name. DataImpulse says the address may change. A plan's password is only ever sent to DataImpulse, so it is kept when you switch. |

The card shows what it will connect with. Sticky, in the United States, for 45 minutes, for example, connects to `http://gw.dataimpulse.com:10000` with the username `LOGIN__cr.us;sessttl.45`, where `LOGIN` is the chosen plan's login. It always connects over HTTP, which every kind of fetch can use: DataImpulse needs your login, and JClaw uses a `socks5://` proxy without credentials. When you save, JClaw keeps a targeting parameter added by hand that the card does not show. DataImpulse's state, city, ZIP and ASN targeting cost extra, so the card does not offer them.

JClaw refuses, beside the field, a save with no plan chosen, a login with parameters in it or ending in an underscore, a country that is not a two-letter code, or a session outside 1 to 120 minutes. Nothing is written.

**Manual**

The Manual card edits the URL, username and password directly. If the backend would refuse a URL, username or password, JClaw names it beside its field before anything is written. JClaw refuses an empty URL there too; choose None to connect directly.

| Key                          | Default   | Meaning                                                                                  |
|------------------------------|-----------|------------------------------------------------------------------------------------------|
| `web_scrape.proxy.url`       | *(unset)* | Send `web_fetch` and `web_scrape` through this proxy, as `http://host:port` or `socks5://host:port`. Unset, they connect directly. Nothing outside scraping uses it. An `http://` proxy must allow `CONNECT` to any port, 80 included: rendered pages tunnel every connection through it, which Squid's default (443 only) refuses. |
| `web_scrape.proxy.username`  | *(unset)* | Username for an `http://` proxy that asks for one.                                       |
| `web_scrape.proxy.password`  | *(unset)* | Password for an `http://` proxy. Masked like every other secret, and never shown back.   |
| `web_scrape.proxy.enabled`   | on        | Turn the proxy off without clearing its address.                                         |
| `web_scrape.proxy.dataimpulse.<plan>.login` | *(unset)* | A DataImpulse plan's login, where `<plan>` is `residential`, `premium-residential`, `mobile` or `datacenter`. |
| `web_scrape.proxy.dataimpulse.<plan>.password` | *(unset)* | That plan's password, masked like every other secret. |
| `web_scrape.proxy.dataimpulse.plan` | *(unset)* | The plan the DataImpulse gateway is reached with. While it is set and the URL is DataImpulse's `http://` gateway, the username and password above are not used. Refused until the plan has a login and a password. |
| `web_scrape.proxy.dataimpulse.targeting` | *(unset)* | Country and session parameters added after every plan's login, such as `cr.de;sessttl.30`. |

Credentials belong in the username and password settings, never in the URL, which is shown unmasked; JClaw uses a `socks5://` proxy without credentials. A proxy on this machine or your local network is fine; link-local, multicast and unspecified addresses are refused. Saving a `socks5://` address in the Manual card clears the stored username and password first.

Behind a proxy, JClaw still checks every address before a request leaves, and refuses anything private or unresolvable. The proxy then looks the name up itself, so a DNS record that changes between the two lookups can reach whatever the proxy's own network can reach. That trade-off is accepted because the proxy is an exit you chose. With `socks5://`, the browser-impersonating fetch resolves names locally, which narrows it further.

**Test connection**

**Test connection** sends one request through the saved proxy to `http://api.ipify.org/` and shows the address it arrived from and how long it took. When the request is refused, the panel shows the status and reason it got, such as DataImpulse's `407 TRAFFIC_EXHAUSTED`, rather than a general failure. The request is plain `http` so that an `http://` proxy relays it itself and its answer reaches the panel. That also means a passing test does not show that the proxy allows `CONNECT`, which `https` pages and rendered pages need, to port 443 at least. When the proxy is saved by name, the result also says what the name resolved to on this machine, and after a failure the name that address belongs to: a filtering DNS service that blocks the proxy's domain shows up as its own block page, such as `hit-adult.opendns.com`. It tests what is saved, not what is typed, and it is unavailable until a proxy is saved and switched on; with none, nothing is sent. Each test uses a little of a paid plan's traffic, and agents cannot run it.

## Transcription

This pairs every audio attachment with a text transcript before it reaches the LLM. Audio-capable models still receive native audio; text-only models receive the transcript as text.

JClaw offers a master toggle, then a backend radio group:

- **OpenRouter**: reuses your OpenRouter API key from LLM Providers.
- **Local**: runs a speech-recognition model in the local ASR sidecar (a Python process; needs `uv` on PATH): Whisper **Small**, **Medium**, **Large v3 Turbo** or **Large v3** (all multilingual), or **MERaLiON-3 3B**, tuned for Southeast Asian speech. The chosen model (~950 MB to ~6.6 GB) downloads from Hugging Face on first use with a progress bar. Requires `ffmpeg` on PATH; the page warns inline if it is missing.

With OpenRouter chosen, a **Model** field (`transcription.model`) names the model on OpenRouter's `/audio/transcriptions` endpoint (blank means `whisper-1`), and `gpt-4o-transcribe` and `gpt-4o-mini-transcribe` are suggested.

Cloud backends are disabled in the radio group until their underlying provider key is configured in LLM Providers. An **Active:** status line above the toggle shows the current backend (cloud provider, or Local with the chosen model), or that transcription is off.

Below the backend picker, a **Diarization** subsection covers the who-spoke-when pipeline (independent of the master transcription toggle, since the `diarize_audio` tool runs its own local pipeline). It has its own on/off toggle, which is the `transcription.diarization.provider` key: turning it on picks OpenRouter, and turning it off clears the provider, after which `diarize_audio` reports that no diarization model is configured.

- **Diarization**: who-said-what transcripts come from one of four providers you pick here. Ordinary voice-note transcription stays local (whisper) and works without any of this.
  - **Audio-capable chat model**: pick a provider: **OpenRouter** (cloud, using its API key from LLM Providers), or **llama.cpp** or **vLLM** (local, over their OpenAI-compatible APIs; audio input is experimental upstream), and one of its audio-capable models (the picker lists only models that accept audio input, the same ones showing an "Audio" badge in the chat model picker). The recording is sent to that model with a verbatim-diarization prompt; tell the agent who the speakers are ("the host is Anthony") and the transcript uses real names.
  - **Local** (`pyannote-local`): fully offline. `pyannote/speaker-diarization-community-1` produces speaker turns, which are fused with the local ASR transcript; **no audio leaves the host**. It labels speakers by voice within the recording (Speaker 1, Speaker 2) rather than by name, so the chat-model path remains the option when you need named speakers. The gated weights need a Hugging Face token, the same one Image Generation uses. The panel shows download status and live progress for the diarizer and emotion weights, and only contacts the sidecar when this path is active.
- **Emotion labels on diarized transcripts**: when the `diarize_audio` tool asks for them, each turn on the on-device path is tagged with how it was said (7 categories plus valence / arousal / dominance), classified locally from the voice's tone. The model is operator-selectable (`transcription.diarization.emotionModel`) from a fixed set: **MERaLiON-SER v1** (the default: multilingual, covering English, Chinese, Malay, Tamil and Indonesian), or one of two English-trained wav2vec2 alternatives. Match the model to your audio: the English models load fine on other languages but misclassify them. Best-effort: a failure returns turns without labels. Ordinary voice-note transcription is unaffected.

## Speech

Text-to-speech for reading replies aloud (the **speaker icon** on a message), for real-time [Voice mode](/guide#chat), and for the clips an agent makes with [`generate_audio`](/guide#skills-tools-mcp-audio-generation). Pick an **engine**, a **model**, and, where the model offers presets, a **voice**. Changes apply the next time JClaw speaks, no restart.

An **Active:** status line at the top names the selected engine and its state: for the sidecar **running**, **ready — starts on first use**, or that it needs `uv` on PATH, with the reason; for JVM-native **ready**, **downloading model**, or **model downloads on first use**.

Two engines:

- **Sidecar**: quality-first; runs a local Python process (needs `uv` on PATH), and weights download from Hugging Face on first use. Models: **Qwen3-TTS 0.6B** (plus a 4-bit variant), **Kokoro-82M**, and **Chatterbox** (a PyTorch model on Apple Silicon MPS or NVIDIA CUDA; it is the most natural voice, but noticeably slower than the others). Its radio carries a **quality** badge, which turns to an amber **needs uv** when `uv` is not found; the radio stays selectable.
- **JVM-native**: runs in-process via sherpa-onnx, no Python or sidecar. Models: **Piper Amy** (tiny, fast, English) and **Kokoro-82M (multilingual)**; the chosen voice downloads once (a button in the panel) then synthesizes on CPU.

**Voice**: models with preset speakers show a voice dropdown under the model. The sidecar **Kokoro** offers American and British, male and female voices; **Qwen3-TTS** offers **Voice 1** to **Voice 4**. **Chatterbox** has no preset voices, and both it and **Qwen3-TTS** can take their voice from a reference clip: **Record** a few seconds of clean speech in the panel or **Upload** one (WAV, MP3, FLAC, M4A or OGG, under 10 MB), and **Clear** it to return to the model default. Models with neither (Piper and the JVM-native Kokoro) hide the control, and **Default** keeps the model's own voice. JClaw remembers your choice per engine.

**Keep warm**: sidecar engine only (`tts.local.idleTimeoutMinutes`, default 15, 0–1440): minutes idle before the sidecar unloads its model; `0` never unloads. Longer keeps the first reply fast but holds the model in RAM (Chatterbox is ~3 GB); shorter frees memory but makes the next reply after a gap pay the load again. Takes effect the next time the sidecar starts.

## Voice Mode

How a real-time [Voice mode](/guide#chat) conversation decides you have finished speaking, and how the reply is paced into speech. Turn detection and live-transcript settings apply from the next voice session; the run-on limit applies from the next reply.

**Turn Detection**

| Key                             | Default | Meaning |
|---------------------------------|---------|---------|
| `voice.endpoint.speechStartMs`  | 180     | Milliseconds of continuous speech before sound counts as the start of an utterance. Higher ignores coughs and background noise. |
| `voice.endpoint.baseSilenceMs`  | 500     | Silence that ends a turn which sounds complete. Must not exceed `maxSilenceMs`. |
| `voice.endpoint.maxSilenceMs`   | 1500    | Longest silence waited out when you pause mid-sentence before the turn ends anyway. Must be at least `baseSilenceMs`. |
| `voice.endpoint.minUtteranceMs` | 200     | Shortest utterance kept; briefer blips are dropped. |
| `voice.endpoint.semanticHold`   | on      | When the live transcript ends mid-clause, wait up to `maxSilenceMs` instead of ending the turn after `baseSilenceMs`. |

**Transcripts & Speech**

| Key                         | Default | Meaning |
|-----------------------------|---------|---------|
| `voice.partials.enabled`    | on      | Show a live transcript while you speak. Not used with models that hear audio directly. |
| `voice.partials.intervalMs` | 1200    | Minimum milliseconds between live-transcript updates. |
| `voice.tts.maxRunOnChars`   | 220     | A reply with no sentence break is cut into speech after this many characters, so audio starts without waiting for the sentence to end. Minimum 1. |

## OCR

Optical character recognition for image and scanned-PDF attachments via the `documents` tool. Each backend (e.g. Tesseract) shows its detection status:

- **active**: binary detected on PATH *and* enabled.
- **disabled**: detected but turned off.
- **not detected**: binary missing on PATH; install hint shown inline.

Backends can only be toggled when their system dependency is present; install the missing binary and restart the JVM to enable. With OCR on, images and scanned PDFs get a text layer extracted before the prompt is built, which is useful when the model itself is not vision-capable.

A missing backend prints the install command for the operating system JClaw is running on, so you do not have to pick your line out of the table below; the same words the server logs at startup.

Installing Tesseract:

| System | Install command |
|---|---|
| macOS | `brew install tesseract` |
| Debian/Ubuntu | `apt-get install tesseract-ocr` |
| Windows | `winget install -e --id UB-Mannheim.TesseractOCR` |

**On Windows the installer does not add Tesseract to your PATH.** Either add its folder yourself and open a new terminal, or, simpler, set `ocr.tesseract.path` in `conf/application.conf` to the install directory (`C:\Program Files\Tesseract-OCR`) and restart. Point it at the folder, not the `.exe`. At startup, JClaw refuses a path that is not a directory rather than ignoring it, so a typo tells you instead of silently leaving OCR off.

### Tesseract tuning

| Setting                   | Default | Meaning |
|---------------------------|---------|---------|
| `ocr.tesseract.languages` | `eng`   | Language packs to read with, joined by `+` (`eng+fra+jpn`). Extra languages install separately (`tesseract-ocr-fra`, `tesseract-ocr-jpn`, …). |
| `ocr.tesseract.timeout`   | 60      | Seconds Tesseract may spend on one image. |
| `ocr.pdf.strategy`        | `auto`  | `auto` uses a PDF's text layer and OCRs only image-only PDFs; `ocr_and_text_extraction` does both in one pass; `ocr_only` ignores the text layer; `no_ocr` never runs OCR. |

Changes apply to the next document read; no restart needed.

## Image Captioning

The vision analogue of Transcription: non-vision chat models get a short **text description** of an uploaded image before it reaches the LLM, and of a picture a tool returns, such as a screenshot or an image `generate_image` drew. Vision-capable models still receive the image natively. JClaw transcodes an uploaded image in WebP or another format to PNG first so every backend can read it.

JClaw offers a master toggle, then a backend radio group:

- **OpenRouter**: reuses your OpenRouter API key from LLM Providers; captions with a vision model on OpenRouter.
- **Local VLM (Ollama)**: captions with a vision model you run in your own local Ollama (at `localhost:11434/v1`). There is **no bundled model**: pull a vision model in Ollama (e.g. `ollama pull moondream` or `llava`), add it under [LLM Providers](#settings-llm-providers) and tick **Supports Vision**, then pick it here.

The model picker is a dropdown of that backend's **vision-tagged** models; cloud backends are disabled until their key is set. An **Active:** status line shows the current backend and model. With captioning off, non-vision models receive a "description unavailable" note for images.

## Image Generation

Backend for the agent's `generate_image` tool (off per-agent by default; turn it on for an agent on its [Agents](/agents) page). The tool stays hidden from agents until you pick a backend here; the master switch is the `imagegen.provider` key, unset by default.

JClaw offers a master toggle, then a backend radio group:

- **Black Forest Labs (Flux)**: the Flux image API. Paste the BFL key **in this panel**. It is separate from [LLM Providers](#settings-llm-providers) and shared with [Video Generation](#settings-video-generation). With BFL selected, a **Model** dropdown lists the image models BFL offers, read from BFL's published API description. Leave it on *Provider default* (`flux-2-pro`), or pick another model such as `flux-3-image`.
- **Replicate**: hosted models. Set the Replicate key **in this panel** (it is shared with [Video Generation](#settings-video-generation)). The model dropdown is live-discovered from Replicate's curated text-to-image collection, split into **Image-to-image (style transfer)** and **Text-to-image** groups; leave it on *Provider default* (`black-forest-labs/flux-schnell`), the model JClaw uses when none is picked.
- **Self-Hosted (Flux 2 Klein)**: runs the local image sidecar on your own GPU, no API key. Three runtime gates must clear, each shown inline:
  1. **uv on PATH**: the sidecar runs under [uv](https://astral.sh/uv); if the panel reports it missing, install it and open the panel again. The panel checks again after 10 seconds, so you don't need to restart JClaw.
  2. **GPU capability**: click **detect GPU** to probe VRAM. The verdict (runnable, free/total VRAM, and a reason) decides whether the radio is selectable.
  3. **Model download**: pull `black-forest-labs/FLUX.2-klein-4B` (~13 GB, Apache-2.0) with a progress bar; weights land under `data/image-models/` and are recognized across restarts.

  With Self-Hosted selected, an optional **Hugging Face token** row (`imagegen.local.hfToken`) takes a Read token, which lifts Hugging Face rate limits, speeds downloads and unlocks gated models. Klein 4B downloads without one. The on-device diarization path under [Transcription](#settings-transcription) reuses this token for its gated weights.

Cloud radios are disabled until their key is set (amber **no API key** badge). Changes apply live.

## Video Interpretation

How JClaw makes a video attachment legible to your chat model. The strategy is chosen automatically, in this order:

1. **The chat model handles video natively**: it watches the clip directly; nothing else runs.
2. **A dedicated video-interpretation model is configured**: when the chat model cannot do video, this model interprets the clip and its description is spliced into the conversation as text.
3. **The chat model has vision**: JClaw samples still frames from the clip and sends them as images.
4. **Text-only chat model with [Image Captioning](#settings-image-captioning) on**: sampled frames are captioned into a timestamped text summary.

The **dedicated video-interpretation model** has a master toggle, then a provider (OpenRouter, vLLM (offered only while it answers), Ollama Local or Ollama Cloud) and a model picker; the picker is live-discovered from the provider, the same shape as Image Captioning above. OpenRouter lists its **video-capable** models, which watch the clip; vLLM and Ollama list their **vision-capable** models, which interpret frames sampled from it.

Two knobs govern frame sampling, for the fallbacks (strategies 3 and 4) and for a vLLM or Ollama dedicated model:

| Key             | Default | Meaning                                                                                                 |
|-----------------|---------|---------------------------------------------------------------------------------------------------------|
| `video.secondsPerFrame` | 10    | Sampling density: one frame is grabbed per this many seconds of video (1–60). Lower = denser sampling, more detail, higher cost. |
| `video.sampleFrames`    | 8     | Hard ceiling on frames extracted from a single clip (2–32), regardless of length.                        |

The effective frame count is `clamp(round(duration ÷ secondsPerFrame), 2, sampleFrames)`; a captioned summary (strategy 4) also stops at `video.textSummaryMaxFrames` (default 8, no row in the panel). A status line shows which strategy your current main-agent model would use: watch, summarize, sample, or caption. If none apply, the video comes through with a note telling you to enable one of the above.

JClaw describes or samples each clip once and reuses the result on later turns, so a clip sent earlier in a conversation is not processed again every time you write. A clip the dedicated model already described is described again only after you change the video provider or model. When a change to the sampling settings gives a clip a different number of frames, the clip is sampled again at the new number. Sampled frames are kept next to the clip in the agent's workspace until the clip, its message or its conversation is deleted.

## Video Generation

Backend for the agent's `generate_video` tool (off per-agent by default). Like image generation, the tool is hidden from agents until you pick a backend; `videogen.provider` is unset by default. Video generation is **asynchronous**: the chat shows a placeholder and polls job status until the clip is ready.

JClaw offers a master toggle, then a backend radio group:

- **Black Forest Labs (Flux)**: FLUX 3 Video, which makes HD clips of 5 to 20 seconds with sound. BFL charges for each second of video, so a clip is 5 seconds unless the agent asks for a longer one. The key is **not** set here; it reuses the BFL key from [Image Generation](#settings-image-generation), so this radio is disabled until that key is configured. A **Model** dropdown lists the video models BFL offers; leave it on *Provider default* (`flux-3-video`).
- **Replicate**: hosted text-to-video models, live-discovered from Replicate's curated collection (leave on *Provider default*, `wan-video/wan-2.2-t2v-fast`, the model JClaw uses when none is picked). The Replicate key is **not** set here; it reuses the one from [Image Generation](#settings-image-generation), so this radio is disabled until that key is configured.
- **Self-Hosted (on this machine)**: runs the local video sidecar. Gated on **uv on PATH**; click **detect GPU** to probe. The probe returns the WAN / LTX engine variants your hardware can run, each tagged **ready** (green), **runs slow** (amber, still selectable), or unavailable (disabled, with the reason). Picking Self-Hosted auto-selects the best runnable engine; the per-engine radios refine the variant.

| Key                      | Default | Meaning                                                                                        |
|--------------------------|---------|------------------------------------------------------------------------------------------------|
| `videogen.maxJobMinutes` | 30      | Wall-clock ceiling for a single generation job; a run that overruns is failed. Minimum 1 minute. |

Changes apply live.

## Chat

Behavior limits for the in-app [Chat](/chat) surface:

| Key                    | Default | Meaning                                                                                          |
|------------------------|---------|--------------------------------------------------------------------------------------------------|
| `maxToolRounds`        | 100     | Maximum tool calls the agent can make per turn before it must give a final answer.               |
| `maxContextMessages`   | 1000    | How many recent messages get sent with each LLM request. Each tool call and each tool result counts as one message. When a chat has more, its oldest messages are summarized (see **Summarize instead of dropping messages** below), so a low limit summarizes often. |

The **Context savings** box holds ways to make each request smaller. The first three are on at first:

| Setting | Key | Default | Meaning |
|---------|-----|---------|---------|
| **Summarize at (% of free context)** | `chat.compaction.triggerPercent` | 50 | Auto-compaction summarizes the older part of a chat when its history fills this share of the context window left after the agent's instructions and tool descriptions, which a summary cannot shrink. 0 turns this limit off. |
| **…but no later than (tokens)** | `chat.compaction.triggerTokens` | 150000 | Auto-compaction also summarizes when the next prompt reaches this many tokens, if that comes first, because answers get worse long before a large window fills. 0 turns this limit off. A model whose context window JClaw does not know uses this limit alone. With both limits at 0, only the `compactionReserveTokens` rule is left. |
| **Summarize instead of dropping messages** | `chat.compaction.onRowLimit` | on | When a chat has more messages than `maxContextMessages`, its oldest messages are summarized, oldest first, in several steps if there are many. The message that passes the limit is sent with the newest `maxContextMessages` messages while the summary is written, and the next message has the summary. Off, they are dropped from the request and the agent no longer sees them. |
| **Trim tool results every (turns)** | `chat.pruneToolResultsEveryTurns` | 1 | Earlier results are stubbed in steps of this many user turns, so the history the provider has cached stays the same between steps. 1 stubs them as each turn passes, and so does a chat that has reached `maxContextMessages`. Recommended: 5, once your provider's cache holds from one turn to the next. |
| **Merge summaries past (% of the summary point)** | `chat.compaction.summaryBudgetPercent` | 15 | Each summary is kept as it was written, and the agent reads them all, oldest first, each under the dates of the messages it covers. When together they pass this percent of the size at which a summary is made, the oldest are merged into one, so a model with a small context window gets a small budget. The merge keeps every goal, constraint, name, file path, link, commit and number word for word, and only shortens the decisions, open questions and next steps. Merged summaries stay in the database. 1 to 100. |
| **…or past a fixed size (tokens)** | `chat.compaction.summaryBudgetTokens` | empty | Set, the summaries are merged once they pass this many tokens, whatever the model, in place of the percent. Leave it empty to follow the percent. At least 1000. |
| **Goals and facts may fill (% of that budget)** | `chat.compaction.factsBudgetPercent` | 50 | A merge keeps every goal, constraint and fact word for word. Once they fill more than this percent of the merge budget, a merge drops the identifiers and facts a later one replaces, such as an old file path or an id that changed. Goals, constraints and what you said about people are never dropped. With `compaction.checkSummary` on, each drop is checked first and put back if the later item does not really replace it. 0 never drops any. 0 to 100. |
| **…rewrite the merge past (% of that budget)** | `chat.compaction.factsCeilingPercent` | 100 | If the goals and facts still fill more than this percent of the merge budget once the replaced ones are dropped, the merge is rewritten whole, no longer word for word, so the summary keeps a bounded size. The original messages stay searchable. 0 never rewrites: in a very long chat the summary then keeps growing, each new summary costs an extra merge call, and a summary larger than the model's context window stops the chat until `/reset`. 0 to 100. |
| **Tool results in a catch-up (characters)** | `chat.compaction.toolResultChars` | 600 | When older messages are summarized from a copy of the chat, as a long catch-up is, each tool result in the copy is cut to this many characters with its full length noted, and so are tool-call arguments longer than that. Your messages and the agent's replies are sent whole. 0 sends only the length. |

Auto-compaction writes the summary while you read a reply, so your next message does not wait for it. It starts right after a reply that brings the chat within a tenth of the first limit it would reach. A message that arrives while the summary is still being written is sent without it. Only a message that would not fit the model's context window waits for the summary.

If the model cannot write a summary, because the call fails, the reply is empty or is not a summary, or the messages are too large for it, JClaw tries again with less: first without the tool results, then with only the oldest half of the messages, then the oldest quarter. A shorter summary covers only its own messages, and the next one starts after them. Each try that is sent counts as one summary call. JClaw stops early when a smaller request cannot help, for example when the provider refuses the API key or the balance is used up. If every try fails, nothing is summarized: the messages stay as they are, and what went wrong with each try is recorded as a warning under `compaction` in the event log.

The model that writes the summaries is not set here: each agent has its own **Compaction model** on the [Agents](/agents) page, the agent's own model unless you pick another.

The **Visuals** box holds **Draw visuals in chat** (`visual.enabled`, on). On, the charts, stepped diagrams and slider figures the model writes as a `visual` block are drawn in the chat, and the model is told it can write them. Off, the block shows as JSON and the model is not told.

The **Side questions** box holds **Side answers kept per chat** (`chat.btw.threadLimit`, 20). [`/btw`](/guide#chat-slash-commands) keeps this many of a conversation's latest side questions and answers, and each new side question sees them. When one more is asked, the oldest is dropped. Settings takes a whole number from 1 to 50 and refuses anything else. A lower number applies at once to the side answers already kept.

An **Advanced — context window & compaction** collapsible reveals nine lower-level knobs: `compactionReserveTokens`, the four `compaction.*` rows for what a summary keeps, `compaction.verbatimUserTokens`, `compaction.checkSummary`, `userMessagePreviewPercent` and the jtokkit multiplier. The three `pruneToolResults*` keys and `compression.firstViewMaxTokens` below (stored as `chat.pruneToolResults`, `chat.pruneToolResultsMinChars`, `chat.pruneToolResultsProtectRecent`, `chat.compression.firstViewMaxTokens`) have no row in the panel; set them with `POST /api/config`.

| Key                          | Default | Meaning                                                                                                 |
|------------------------------|---------|---------------------------------------------------------------------------------------------------------|
| `compactionReserveTokens`    | 15000   | Tokens reserved at the end of the context window for the assistant reply. Auto-compaction triggers when the next prompt would exceed `contextWindow − reserve`, or when it reaches the **Summarize at (% of free context)** or **…but no later than (tokens)** limit, whichever comes first. Larger reserve = compaction fires sooner. |
| `compaction.keepPercent`     | 30      | When a summary is made, the newest messages stay as they are, up to this percent of the size at which a summary is due. Your latest message stays, with everything after it, even when that alone is larger. The summary ends just before one of your messages or right after a finished tool call, so a tool call and its result are never split. A message counts as its characters divided by four. 0 keeps only your latest message and what follows it. |
| `compaction.minSummaryTokens` | 2000   | A summary is made only when the messages before the ones that stay come to at least this many tokens. With less than this before your latest message, a summary can still be made when the agent's work since then is long: it ends after a finished tool call, and the rest of that work stays as it is. A chat with more messages than `maxContextMessages` is summarized whatever its size. |
| `compaction.forcedKeepPercent` | 10    | `compaction.keepPercent` for `/compact`. |
| `compaction.forcedMinSummaryTokens` | 200 | `compaction.minSummaryTokens` for `/compact`. |
| `compaction.verbatimUserTokens` | 5000 | Beside the summary, the agent also reads your newest messages from the summarized part of the chat, quoted word for word, up to this many tokens, and at most a twentieth of the model's context window. A summary can get a fact wrong, such as who it applies to; your own words cannot. Only chats that you alone read get this: Chat, voice, and your own Telegram or Slack direct messages. A WhatsApp chat, a group, or anyone else's messages never do. The newest come first, and the message that does not fit is shortened in the middle. A message larger than `userMessagePreviewPercent` allows is quoted as the same shortened copy the agent reads in later turns. Messages from before a `/reset` are left out. A message counts as its characters divided by four. 0 turns this off. |
| `compaction.checkSummary` | false | On, each new summary, and each merge of summaries, is sent back to the model with what it covers, and the model adds anything you said that the summary left out or put on the wrong person. This costs one more model call for each summary and each merge. If that call fails, the summary is kept as first written. |
| `pruneToolResults`           | true    | Replace tool results from *earlier* turns that exceed `pruneToolResultsMinChars` with a one-line stub carrying a `ccr_retrieve` handle, regardless of how full the context window is. The agent can fetch the full text back with that handle; stored history is untouched. An agent with its `ccr_retrieve` tool off gets a stub with no handle, saying the full text cannot be fetched again. |
| `pruneToolResultsMinChars`   | 4000    | Only tool results at least this long are stubbed. |
| `pruneToolResultsProtectRecent` | 12   | The newest messages are never stubbed, in addition to the whole current turn. |
| `userMessagePreviewPercent` | 10 | A message you sent in an earlier turn that is larger than this percent of the model's context window (never less than 2,000 tokens) reaches the model as its first 2,000 and last 1,000 characters, with a line giving its length and a `ccr_retrieve` handle the agent can use to read it whole, or, for an agent with that tool off, saying it cannot be read whole again. The turn you send a message in reads it whole, as it does every message of a batch a channel delivers together. When JClaw does not know the window, the limit is 8,000 tokens. A token counts as about four characters. The stored message is not changed. This works whether `pruneToolResults` is on or off. 0 turns it off. |
| `compression.firstViewMaxTokens` | 6000 | Content Compression leaves a tool result whole the first time the model reads it, when the result is at most this many tokens. It is compressed from the next round on. A larger result is compressed from the start. Set 0 to compress every result before the model reads it. |
| `jtokkit.safetyMultiplier.unmatched` | 1.4× | Fudge factor applied to jtokkit's token estimate when the model uses a fallback encoding (Kimi, DeepSeek, Gemma, Qwen, GLM). Higher = trim/compact earlier, safer. OpenAI-family models use 1.0× regardless. Takes a number from 1.0 to 2.5. This is the global cold-start default: a per-provider `jtokkit.safetyMultiplier.<provider>` or per-model `jtokkit.safetyMultiplier.<provider>.<model>` key overrides it, and the tokenizer calibration job writes the per-model ones automatically from observed provider-vs-jtokkit deltas. Once the provider has reported the size of the chat's last prompt, the summary point counts from that report and applies the multiplier only to what was added since. |

## Model Router

`router/auto` is a virtual model you can pick wherever a model is picked. For each prompt it chooses a task class, then the first usable model on that class's list. The chat shows which model answered each reply. Nothing is seeded, and `router/auto` is offered in the model pickers only once the **Chat** list has a model.

| Class | Takes |
|-------|-------|
| **Chat** | Quick conversation. Also the list every other class uses until you give it one of its own, and where the heavier classes drop when a subscription passes the downshift threshold. |
| **Summarize** | Summaries, recaps and key points. |
| **Agent work** | Multi-step work with tools, or a follow-up to a tool-heavy turn. |
| **Reasoning** | Proofs, trade-offs, root causes and math. |
| **Coding** | Code blocks, stack traces and code-heavy requests. |

Each list is stored as `router.<class>.models` (`chat`, `summarize`, `agentic`, `reasoning`, `coding`). To add a model, open **Add a model…** and type in **Type to filter models**: the list keeps only the models whose provider, name or model ID holds what you typed. Pick one with the mouse, or with the arrow keys and Enter; Enter alone picks the first match. Reorder the list with the arrows. JClaw refuses a list naming a model that is not registered under LLM Providers.

The Main Agent can change these lists for you too. Ask it in your own chat to add, remove or reorder a model on a class's list. Each change is a write through its `jclaw_api` tool, which [Tool Approvals](#settings-tool-approvals) decides (under the default, `allow`, it runs straight away on your own turns), and JClaw refuses an unregistered model just as this page does. No other agent can change the lists. The other settings on this page stay yours to change here.

- **Prefer subscription and self-hosted models** (`router.preferPrepaid`, on by default): JClaw tries a model on a subscription or a self-hosted provider before a per-token one, whatever the order, so included credit is spent before money. A per-token model in a list that also holds a prepaid one is badged **fallback only**. Off, JClaw follows the lists exactly as written; the budget guard applies either way.
- **Starting the reply early** (`router.speculate`, `prepaid` by default, with no control on this page): while the classifier decides, JClaw starts the reply on the model the last turn used. If the router picks that model again, the reply continues without the wait; otherwise JClaw cancels it and starts again on the picked model, and the provider still bills the canceled call. `prepaid` does this only on a subscription or self-hosted provider, `all` on a per-token one too, and `off` never.
- **classifier model** (`router.classifier.provider` / `.model`, default **Keyword rules (no model call)**): the built-in rules are free and instant but read words rather than intent. A named model is asked for the class and a reasoning effort in one extra call before the reply starts, and sees the first 4000 characters of the prompt. If it is unreachable, slower than **classifier timeout** (`router.classifier.timeoutSeconds`, 1 to 60 seconds, default 8, shown once a model or JEV is picked) or answers with something else, the keyword rules decide. The list groups the decision models under **JEV (TypeSafe AI)**, **Laya**, **Ollama** and **Baseten**, then the models of your LLM providers under **Language models**. An option that cannot be used yet is disabled, and its label says why. A classifier you chose earlier that no list holds now, such as an Ollama model the server no longer has, shows as itself with **— not available** at the end of its label; choose another.
- **When the classifier fails**: when you save a model of one of your LLM providers as the classifier, JClaw first sends it one test prompt. If the provider answers with an error, such as for a model it has retired, the save is refused and the message shows that error. If a saved classifier then fails on 3 turns in a row, a yellow banner at the top of every page, and a line under **classifier model**, say which classifier is failing and why. **Router settings** in the banner opens this panel. Both go away at the next turn the classifier answers. Until then, the keyword rules choose the models.
- **JEV (TypeSafe AI)** (stored as provider `jev`, model `jev-latest`): TypeSafe AI's decision model as the classifier. One request asks the same two questions, class and effort, about the first 4000 characters of the prompt and nothing else, and JEV answers each with a probability per choice. When its top class is below `router.classifier.jev.minConfidence` (0 to 1, default 0.50, no row in the panel), the keyword rules choose the class and its default effort, and the route notes that JEV was unsure. It uses the TypeSafe API key from [Decision Providers](#settings-decision-providers), and the option is disabled until one is set. The request is tried once within `router.classifier.timeoutSeconds`, never retried; a failure, a timeout, an invalid answer or a missing key falls back to the keyword rules. While JEV's circuit breaker is open or isolated, nothing is sent: the keyword rules decide, and the route notes that the JEV breaker is open. TypeSafe may record or retain the prompts it is sent. Measured on 60 prompts, JEV answered in 0.45 s at the median and 1.4 s at worst; earlier, larger browser-step requests saw about one in nine hang, and the timeout is what bounds that wait. Its default of 8 seconds is sized for LLM classifiers; with JEV, a lower value such as 3 bounds a hang sooner. With JEV, a timeout counts toward the circuit breaker the browser engine shares (see [Decision Providers](#settings-decision-providers)), so keep it at 3 seconds or more. The provider name `jev` is reserved, so no LLM provider can take it.
- **Ollama decision models** (stored as provider `ollama-decision`, model the model's name): JClaw lists each decision model your Ollama server has as **Ollama decision / *model***. The server is the one set in [Decision Providers](#settings-decision-providers). JClaw reads its list when the page opens, and asks the server again when you save, refusing a model the server does not list. When the server cannot be reached, the group holds one disabled option, **Ollama decision — server not reachable**, and saving an Ollama model is refused until it answers. A model answers the same two questions as JEV, under the same `router.classifier.jev.minConfidence` and classifier timeout, and falls back to the keyword rules the same way; the prompt goes to your Ollama server, and on to ollama.com when the model is a cloud model (see [Ollama's cloud models](#settings-ollama-cloud)). The provider name `ollama-decision` is reserved too.
- **Laya checkpoints** (stored as provider `laya`, model the checkpoint's name): JClaw lists all three checkpoints with their context, such as **Laya / english (512 tokens)**. Laya's server is set in [Decision Providers](#settings-decision-providers). When it cannot be reached, the three options are disabled and their labels end **— server not reachable**. A checkpoint answers the same two questions as JEV, under the same `router.classifier.jev.minConfidence` and classifier timeout, and falls back to the keyword rules the same way; the prompt goes only to your Laya server. A checkpoint reads only what fits its context: 512 tokens per question for `english`, 1,024 for the other two. A longer prompt is cut, not refused (Laya's model card), and the route then notes how many of its tokens were read. While a Laya checkpoint is chosen, the panel lists its limits, each fact with its source. `english` was right as often as the keyword rules, and the other two less often (measured 2026-10-13 on 40 written test prompts, not live traffic), so read [Laya's limits](#settings-laya-limits) first. The provider name `laya` is reserved too.
- **Baseten models** (stored as provider `baseten-decision`, model the model's ID): JClaw lists both models with their context, such as **Baseten / elephant-1 (16,384 tokens)**. Until a Baseten API key is set in [Decision Providers](#settings-decision-providers), both options are disabled and their labels end **— needs a Baseten API key**. A model answers the same two questions as JEV, under the same `router.classifier.jev.minConfidence` and classifier timeout, and falls back to the keyword rules the same way; the prompt goes to Baseten (see [Baseten's data and billing](#settings-baseten-data)). The provider name `baseten-decision` is reserved too. `baseten` is not, so an LLM provider for Baseten's chat models can use that name.
- **Reasoning effort**: a thinking model reasons at the effort the router chose for the prompt: the classifier's, or else the class default. The class default is low for Chat and Summarize, medium for Agent work and Coding, and high for Reasoning. It is fitted to the levels the model offers. A `/btw` side question is not classified: it goes to a Chat model and reasons at Chat's default. A thinking level chosen on the conversation still wins, including off.
- **When a chosen model fails**: if a call fails before any token has reached the screen, the next usable model on the list that is on another provider takes over the rest of the reply. If that one fails too, the agent's own fallback takes over, unless it is on the provider that just failed or two models have already answered calls of the reply. A model that writes no text after a tool has run, or none before it reaches its output limit, or that uses every tool round, is asked once more with reasoning off. If that gives no text either, one other model is asked, not two. Each model gets a request made for it, as a fallback does (see [When a provider misbehaves](#settings-when-a-provider-misbehaves)). The model that failed is not asked again in that reply.
- **Compaction summaries**: an agent on `router/auto`, or a conversation switched to it, writes every compaction summary, automatic or `/compact`, with the first usable model on the **Summarize** list. If that call fails, the next usable model on another provider writes it. An agent or a conversation on any other model summarizes with that model.
- **Budget guard**: JClaw reads each Ollama Cloud provider's usage from ollama.com: its session and weekly limits, or on a monthly plan the share of its included credit used. Past **Downshift at** (`router.budget.downshiftAt`, default 0.75, shown as 75%) the four heavier classes stop using that provider and fall back to the Chat list; past **Exhausted at** (`router.budget.exhaustedAt`, default 0.95) no class uses it. Downshift must stay below Exhausted. Any provider that answers a call with "out of credit" is also benched for a while.
  - ollama.com reports how much of each limit is left, and JClaw counts the rest as used: 54.6% left is 45.4% used. Until October 2026 ollama.com's usage figures carried the share used directly. If they carry it again, JClaw uses those figures instead.
  - A monthly plan has no session or weekly limit, only credit. There the guard reads the share of this period's included credit used: $60 left of $300 is 80% used. Once that share reaches **Exhausted at**, the router sends no class to the provider until the period renews, unless no other model on the lists can take the turn. Purchased credit does not count, so buying more does not lower the share or bring the provider back sooner. When usage carries both limits and included credit, the fuller one counts.
  - If ollama.com reports neither limits nor included credit, the thresholds have nothing to act on, and the guard is off for that provider. JClaw logs one warning that says so. The router then learns only from "out of credit" (402) and rate-limit (429) replies. While the guard is off, the router asks ollama.com at most once an hour, not once a minute, to see if limits or included credit are back. If they come back, the guard turns back on by itself, the router asks at most once a minute again, and the event log says so. The limits, the credit and the request counts are on the Ollama Cloud card in [LLM Providers](#settings-llm-providers).

Beneath the thresholds, a table lists each provider on your lists as **Prepaid** or **Per-token**, with each quota window's usage, or on a monthly plan the included credit used, such as "credit 80% used" (amber past downshift, red past exhausted), and names anything benched for running out of credit with the time it returns. A provider with no usage API shows that it is benched only after an out-of-credit reply. A provider whose usage was read with neither shows "No quota windows or included credit reported: benched only after an out-of-credit reply".

## Subagents

Caps, timeout defaults, waking and the model for [Subagents](/guide#subagents):

| Key                               | Default | Meaning                                                                                |
|-----------------------------------|---------|----------------------------------------------------------------------------------------|
| `subagent.maxDepth`               | 1       | How deep the parent → child chain of subagents can go (1 = no grandchildren). An agent that `agent_spawn` hands work to starts at the top again. |
| `subagent.maxChildrenPerParent`   | 5       | How many concurrently `RUNNING` children, subagents and hand-offs together, a single parent can have in flight. |
| `subagent.maxHandOffs`            | 10      | How many `agent_spawn` hand-offs one turn can start, counting every hand-off down the chain, a second visit to the same agent included. The next one is refused. |
| `subagent.defaultRunTimeoutSeconds` | 300   | Idle budget (seconds with no activity) for a `subagent_spawn` call that omits `runTimeoutSeconds`. A call-site value overrides. Must be positive; anything else falls back to 300. |
| `subagent.defaultYieldTimeoutSeconds` | 300 | Resume budget for a `subagent_yield` call that omits `timeoutSeconds`, capped at 3600. `0` turns the yield watchdog off, so the parent waits until the child ends on its own run timeout. It applies only when the yield ends the turn to wait: a yield that waits inline (for a `tasks` batch child, or in a task fire) uses the child's own run timeout. |
| `subagent.wakeOnCompletion` | false | The **wakeOnCompletion** switch. On, a background subagent or coding run that the agent did not wait for with `subagent_yield` wakes the agent when it ends, as a run it waited for does: the agent reads the result as its next message and replies in the chat. Off, the result shows in the chat's **Background** section and as an announce card in the chat, and arrives as a message on Telegram, Slack or WhatsApp. The agent reads it as its own earlier reply, and nothing wakes it. |
| `subagent.modelProvider` / `subagent.modelId` | *(unset)* | The **model** row. Unset (**Conversation default**) runs subagents on the model the chat is using; a specific model pins every fan-out to it (e.g. a cheaper one for large evaluations). An agent that `agent_spawn` hands work to always runs on its own model. |

Violations emit `SUBAGENT_LIMIT_EXCEEDED` on the [Logs](/logs) page and return a plain-text refusal to the model. Changes apply live; no restart needed.

## Coding

Delegating a subagent to an **external coding harness** (such as Claude Code, Codex or Gemini CLI) instead of JClaw's native loop:

| Key                    | Default    | Meaning                                                                                             |
|------------------------|------------|-----------------------------------------------------------------------------------------------------|
| `subagent.acp.command` | *(unset)*  | The harness command line run for `subagent_spawn { runtime:"acp" }` (e.g. `claude -p` or `codex exec`). Empty refuses every `runtime:"acp"` spawn. Read from config only, never the model. |
| `subagent.acp.modelProvider` / `subagent.acp.modelId` | *(unset)* | Provider/model the harness runs with instead of its own default (the `acp.model` picker). Claude Code and Codex are pointed at the provider's endpoint and model; Pi and Gemini CLI take the model only; opencode and custom harnesses refuse the override. A model saved without a provider, as the Main Agent saves one for Pi or Gemini CLI, shows as its id with **(no provider)**. A per-spawn `modelProvider` / `modelId` wins over it. |
| `subagent.acp.workdir` | *(unset)*  | The folder coding runs work under, set with the **acp.workdir** field. Each run gets its own folder there, named from the task. Use an absolute path or one that starts with `~/`. JClaw refuses a save of any other value. If JClaw cannot create a folder there when a run starts, the run fails and says why. It never works in another folder instead. Unset uses each agent's own workspace: `workspace/<agent>/coding/`. JClaw refuses a run that `subagent.acp.sandbox` confines when its folder is inside JClaw's own, except in the agents' workspaces folder. |
| `subagent.acp.sandbox` | `false`    | OS-level confinement for harness runs, set with the **acp.sandbox** control: *Off* (`false`: a run starts behind a fence that hides only JClaw's secret folders, so it can work on JClaw as a developer does), *Untrusted channels only* (`untrusted`) or *Every run* (`true`: a confined run writes only its own folder and reaches neither JClaw's `.git` nor its `.claude`). JClaw refuses a save of any other value, and the control says when this host has no `sandbox-exec`/`bwrap`. See [Sandboxing coding runs](/guide#subagents-sandboxing-coding-runs-opt-in). |
| `subagent.acp.mode`    | `batch`    | How JClaw talks to the harness, set with the **acp.mode** control: `batch` (send the task, read the whole output), `json` (parse a streamed line protocol) or `rpc` (a two-way session, for a harness that supports one; any other runs as `json`). JClaw refuses a save of any other value. |

To follow a run as it works, see [Watching a coding run](/guide#subagents-coding-run-log). For where its files go, see [Where coding output lands](/guide#subagents-where-coding-output-lands).

The **detected** row lists the harness CLIs found on this host's PATH. One click fills `subagent.acp.command` and `subagent.acp.harness`. The row also accepts a custom command, which is probed before it is stored.

JClaw never writes the model override into `subagent.acp.command`: each harness takes it differently (a `--model` flag, an inline TOML provider block, or environment variables), so JClaw appends it at launch and the panel shows the resulting command underneath as **launches**. That line is also where you see a harness whose ACP adapter replaces the configured command entirely. For Claude Code it also names the permission mode JClaw runs it in, `bypassPermissions`, whatever your own Claude Code settings say: see [Claude Code's permission mode](/guide#subagents-operator-setup).

The spawning agent must also hold the `acp` grant (`acpAllowed` on its [Agents](/agents) page; the main agent always may), and each run is bounded by `subagent.maxWallClockSeconds` (default 1800). See [External coding harness](/guide#subagents-acp-harness) for the full setup.

## Software Factory

The optional AFK factory builds Jira stories and GitHub issues labelled `afk` unattended in sandboxes on this Mac and returns each as a local `agent/<KEY>` branch. **Setup** stays open until the factory is installed, every prerequisite passes and the model and Jira credentials are set; after that it sits behind a **Setup** button.

- **Prerequisites**: macOS, Docker Desktop running, Node 24 or newer, pnpm 12 or newer, and this JClaw checkout. Each shows ok, missing (with the fix) or unknown when its check could not run.
- **Credentials**: a Claude OAuth token or an Anthropic API key (saving one removes the other: only one is used, and the factory takes the OAuth token when both are present), the Jira URL and personal token, and an optional GitHub token. JClaw writes them owner-only to `.env`, `jira.env` and `github.env` in the factory home. A saved value is never shown again; enter a new one to replace it.
- **Run installer**: runs the factory's installer and streams its output, for up to 15 minutes. It cannot start while another install or a harness start/stop is running. Running it restarts the factory, so a story being built is interrupted; it keeps its branch and resumes on the next round. The factory counts as installed once its LaunchAgent (`~/Library/LaunchAgents/com.jclaw.factory.plist`) exists.

Below Setup:

- **Status**: **Harness** is the factory process: **Start** runs the installer, and **Stop** unloads and removes its LaunchAgent, so any story it is building fails. **Gateway** is the container the sandboxes' network traffic passes through: **Pause** stops it, so no new story starts and running ones fail, and **Resume** starts it again. **Sandboxes** lists the running sandboxes and the story each is building, each with its own **Stop**. Every stop and pause asks first, and a command that fails shows its output under the rows.
- **Settings**: **Stories built at once** (default 2), **CPUs per sandbox** (6, and no more than Docker has), **Poll interval (seconds)** (120) and **Model** (`claude-opus-5-5`), saved to `settings.env` in the factory home. The factory reads them when it starts, so after a save it restarts itself as soon as no story is running.
- **Stories**: every story the factory knows, grouped as **Running**, **Waiting**, **In review**, **Blocked or refused** and **Merged**; select a group's heading to fold or unfold it. A running story shows its phase and how long it has been running; a waiting, blocked or refused one shows why; a merged one shows its commit and whether the factory or a person merged it. **Waiting** is a tree: a line joins each story to the story that blocks it, and when several do, to the one with the longest chain of blockers above it, so each step to the right is one more story in **Waiting** that must finish first along that chain. A story's row names only its other blockers, as in "also blocked by JCLAW-1377". The tree draws at most six levels of lines, and it holds only stories in **Waiting**: a story blocked only by a running or in-review story sits at the top and says what blocks it. A story the factory will not build that holds up a waiting story gets a row of its own in grey, with a badge saying why it is not built, such as **no-afk**, **wont-do**, **not labelled afk** or its status (for example **In Progress**); its status shows beside the badge when it is neither To Do nor already the badge. The heading counts those rows, as in **Waiting (5) · 3 outside the factory**. Such a row has no logs, so selecting it opens nothing. A story labelled `afk-merge`, or in an epic so labelled, carries an **Auto-merge** badge: once it passes, the factory merges it, signed, into this checkout's `main` without pushing, and leaves it in Review until a release moves it to Done. Select a story to read its logs in a panel that slides in from the right, one tab per log; drag the panel's left edge to widen it, and a running story's log refreshes as it grows.

The factory home is `~/.jclaw-factory`, unless the `factory.home` key or the `FACTORY_HOME` environment variable names another directory. On a machine that is not a Mac, the panel says the factory cannot run there instead of showing Status.

## Web Scraping

Every setting the `web_scrape` tool reads, in four groups, except the proxy, which is set in [Proxy Providers](#settings-proxy-providers). Changes apply live; no restart needed.

**Crawl**

| Key                            | Default | Meaning                                                                                  |
|--------------------------------|---------|------------------------------------------------------------------------------------------|
| `web_scrape.max-pages`         | 25      | Pages one call reads. Minimum 1.                                                         |
| `web_scrape.max-depth`         | 2       | How many links deep one call follows from the starting URL; `0` reads only that URL.     |
| `web_scrape.timeout-seconds`   | 60      | Time budget for one crawl. When it runs out the crawl returns the pages it has read. Minimum 1. |
| `web_scrape.concurrency`       | 4       | Pages fetched in parallel, 1–16. Per-host pacing still applies, so a higher value overlaps round trips rather than hitting one site harder. |
| `web_scrape.max-escalations`   | 5       | Pages per crawl that may be retried with a slower fetcher (browser impersonation or a full render) when a plain fetch is blocked or comes back empty. `0` never escalates. |
| `web_scrape.language`          | `en`    | Preferred language on sites that publish translations, as an hreflang code (`en`, `ja`, `pt-BR`). Other translations of a page are skipped. |

`max-pages` and `max-depth` are both the default, when the agent's call leaves `maxPages` / `maxDepth` out, and the ceiling, when it asks for more; an agent can request a smaller crawl, never a larger one. A call's own `language` argument overrides the language setting.

**Robots & Sitemaps**

| Key                                | Default | Meaning                                                                              |
|------------------------------------|---------|--------------------------------------------------------------------------------------|
| `web_scrape.respect-robots`        | on      | Honor each site's `robots.txt`. A call can still turn it off for one request when you ask. Per-host pacing stays on either way. |
| `web_scrape.seed-from-sitemap`     | on      | Add URLs from the sitemaps a site's `robots.txt` declares. Only applies while `robots.txt` is respected. |
| `web_scrape.max-sitemap-urls`      | 50      | Most URLs one crawl takes from sitemaps. `0` seeds nothing.                           |
| `web_scrape.max-sitemap-documents` | 3       | Most sitemap files one crawl fetches, counting nested sitemap indexes. `0` fetches none. |

**Background jobs**

| Key                              | Default | Meaning                                                                            |
|----------------------------------|---------|------------------------------------------------------------------------------------|
| `web_scrape.job.max-pages`       | 500     | Most pages an agent's background scrape may read. Minimum 1.                        |
| `web_scrape.job.max-minutes`     | 60      | Longest an agent's background scrape may run, in minutes, counting only time spent running, not time paused. When it runs out, the job stops and keeps the pages it has read. Minimum 1. |
| `web_scrape.job.max-concurrent`  | 2       | Background scrapes running at once, 1–8. The rest wait their turn and start in the order they were queued. |

A background scrape keeps running after the chat turn that started it. Like `max-pages` above, the two limits are the default when an agent leaves the value out and the ceiling when it asks for more; `max-depth` applies to background scrapes too. They bound what an agent may ask for, not a scrape you start yourself. `timeout-seconds` does not apply to background scrapes, which are bounded in minutes instead. Each running job fetches with its own set of workers, so `max-concurrent` multiplies `concurrency`.

**Escalation**

When a plain fetch is blocked, `web_fetch` and `web_scrape` retry the page with slower, more browser-like fetchers, so these apply to both tools.

| Key                                  | Default  | Meaning                                                                          |
|--------------------------------------|----------|----------------------------------------------------------------------------------|
| `web_scrape.impersonate.enabled`     | on       | Retry a blocked page with a client that presents a real browser's network fingerprint. Off skips this step. |
| `web_scrape.impersonate.profile`     | `chrome` | The browser that client presents. `chrome` follows the newest Chrome it knows; pin one such as `chrome146` or `safari18_0` for the same fingerprint on every machine. |
| `web_scrape.stealth.enabled`         | on       | Render a page that is still blocked in a stealth browser, the last step. Needs `uv`; the first use installs Patchright and may download a Chromium build. |
| `web_scrape.stealth.solve-turnstile` | on       | Click the checkbox on a Cloudflare challenge page that waiting does not clear: at most three clicks, only inside Cloudflare's challenge frame. A checkbox inside an ordinary page is never clicked. |

## Browser

Chooses what drives the `browser` tool, for every agent at once.

| Key              | Default      | Meaning                                                             |
|------------------|--------------|---------------------------------------------------------------------|
| `browser.engine` | `playwright` | `playwright` or `jev`. JClaw refuses any other value when you save it. |

**Playwright**, the default, works as it always has: the agent's own model reads the page and writes CSS selectors and JavaScript, one tool call per step.

**Jev** hands the steps to TypeSafe AI's Jev model. The agent calls `run` with a URL and a goal, and Jev chooses each click, text entry, dropdown choice and scroll until it judges the goal done or blocked. Each step is one request to Jev, rather than a round of the agent's own model. The agent's own model still writes any text that is typed. Jev needs a TypeSafe API key, set in [Decision Providers](#settings-decision-providers) because the [Model Router](#settings-model-router)'s JEV classifier uses the same key; with Jev selected and no key set, this section links there and agents keep the Playwright actions. See [Jev mode](/guide#skills-tools-mcp-jev-mode) for what the agent sees.

With Jev, every step sends TypeSafe AI the goal, the page's address and title, what is visible on it (its text, element labels and form values, but not hidden password fields) and the text typed earlier in the run, and TypeSafe may record or retain them. Keep Playwright for pages whose content must not leave this instance. Switching back to Playwright leaves the key in Decision Providers, so you can switch again without entering it again.

### Browser components

The `browser` tool needs two things on this machine: a driver, which is a copy of Node.js that Playwright runs, and Chromium. The panel shows where each one stands.

| Driver status | Meaning |
|---|---|
| Included with this install | A developer checkout or a source install already carries every platform's driver. |
| Provided by the environment | `PLAYWRIGHT_DRIVER_DIR` or `PLAYWRIGHT_NODEJS_PATH`, set by you, supplies it. |
| Downloaded | Fetched earlier into `data/playwright-node/`. |
| Not downloaded yet | The release bundle and the Docker image ship without one; it downloads when first needed. |
| Not available on this platform | Playwright has no driver for this operating system. |

Anything missing downloads the first time an agent uses the browser: the official Node.js release from nodejs.org, checked against a hash built into JClaw, then Chromium from Playwright's own servers. Together that is roughly 300 MB, so that first reply waits a few minutes, and the chat shows a progress bar under it while it does. **Download now** fetches both ahead of time, with the same progress shown here. In Docker both land on the `data` volume, so they download once rather than on every image upgrade. A download needs access to nodejs.org and Playwright's download servers; on a machine without it, set `PLAYWRIGHT_NODEJS_PATH` to a Node.js you have installed. If a download fails, the panel says why and offers the button again.

## Chrome

Lets an agent work in your own Chrome, signed in as you, but only inside a tab group named **JClaw**. It uses a small extension in your browser. The extension reaches nothing outside that group: tabs you open yourself stay private unless you drag one into it. The group is green, the closest colour Chrome offers to JClaw's emerald, and its title carries a lobster emoji, because Chrome gives a tab group a title and a colour but no icon. A group you named **JClaw** by hand is recognised too, and takes the emoji and colour when the extension starts.

A page an agent opens in the group sees your saved logins. That is why each agent has its own list of sites it may open, and why you pair the extension yourself.

**Pair the extension.** Click **Pair extension**. JClaw shows a token once. Load the extension from the `chrome-extension` folder of this install (in Chrome, `chrome://extensions`, turn on Developer mode, **Load unpacked**), click its icon, and paste the token. The status then reads **Paired**. **Pair again** makes a new token and cancels the old one. **Unpair** cancels the token, and the extension can no longer connect.

An agent can use Chrome only after you turn on the `chrome_control` tool on that agent's own page, under [Agents](/guide#agents), and only in a chat where you are the one reading the reply.

**What an agent can do.** Open a page, read it (its text, and each button and link with where the link goes; a long page is read in pieces), find an element by its words, take a screenshot, click, type, choose a dropdown option or tick a box, press a key, scroll, hover, drag, resize the window, and see the page's console messages and the addresses it requested. A screenshot is saved in the `tool-images` folder of the agent's workspace and shown in the chat. JClaw deletes it when the conversation or task run it was taken in is deleted, as [Pictures a tool returns](/guide#skills-tools-mcp-pictures-a-tool-returns) says. The agent sees the screenshot too, while it works on that reply: a model that supports vision gets the picture, unless the agent's **vision** switch is off. Any other model, or any model with **vision** off, gets a description of it from the [Image Captioning](#settings-image-captioning) model, so the screenshot is sent to that model's provider, unless the agent's **captions** switch is off. [Pictures a tool returns](/guide#skills-tools-mcp-pictures-a-tool-returns) says how a large or long one is shown. Network lists show addresses only, without the part after `?`, and never headers or contents. **Recording.** An agent can record a tab as an animated image: it starts a recording, works, then stops it. A small frame is added after each click, key, typing, scroll, form change, drag and navigation, so the image replays the session step by step. The default is WebP, which is smaller and keeps full colour and plays in the chat and in any current browser. GIF is also available, or both, for places that only show GIFs. A recording keeps at most 30 frames unless the agent asks for more, never more than 100, and each frame is at most 800 pixels wide. It also stops adding frames at 25 MB, and a recording left unfinished for 20 minutes is dropped. Up to four can run at once. A frame taken while the page is not on the agent's allowed list is left out, and so is one taken after the window changed size.

Two more abilities are separate tools, so approving clicks never covers them. `chrome_upload` attaches one file from the agent's own workspace to a file input on the page (never a file outside the workspace, a persona file, or anything over 25 MB). `chrome_script` runs JavaScript in the page; it is off for every agent until you tick **Run page script** below, and only the main agent can have it. A script can read what the page keeps and act as you, so every call waits for your approval.

Pressing a key, dragging, and clicking at a point count as clicks for approval, because they can activate anything. Chrome shows a bar saying **JClaw Bridge started debugging this browser** on a tab the agent is using. The extension needs that permission to send real clicks and keys, and to take screenshots of a tab you are not looking at. The bar goes when the tab closes or you dismiss it.

**Staying connected.** The extension also asks Chrome for the **alarms** permission. It pings JClaw every 20 seconds and drops the connection if no answer comes within 10 seconds, so a JClaw that hangs without closing the connection is noticed and reconnected to. A check every 30 seconds starts a new connection when there is none, because Chrome can stop the extension's background page when it is idle and that would lose a retry waiting on a timer. After you restart JClaw, the extension reconnects by itself, and its popup reads `disconnected` while it retries and `connected` once it is back.

**Finding elements.** By default an agent's "find" is a word match on each element's text, label and name. Under **Finding elements** you can name a model, such as DeepSeek 4.1 Flash on Ollama cloud, to pick elements by meaning instead, so "the box for my email" finds the right field. It makes one call per find and reads the labels of the page's links, buttons and fields, so those words are sent to that model's provider, and to ollama.com for an Ollama cloud model. If the call fails, for example because the provider has no API key, the word match answers and tells the agent the model did not. Choose **Word match (no model call)** to turn it off.

**Sites each agent may open.** Each agent has a box with one site per line. `example.com` allows that site only. `*.example.com` allows its subdomains, but not `example.com` itself. An empty box opens nothing. Only you can change these lists; an agent cannot change its own.

**Main agent only.** Three options belong to the main agent and cannot be set for any other agent:

- **Allow any site** skips the list. Loopback and private-network addresses, including this JClaw instance, stay blocked, because your browser is signed in to JClaw.
- **Click without asking** lets the main agent click without any approval step. For every other agent, a click on anything except a plain link is **refused**, whatever [Tool Approvals](#settings-tool-approvals) is set to, unless that setting is `ask`: then JClaw sends a confirmation to the agent's bound Telegram DM and the click waits for your answer. A button, a form control and a styled box with a click handler are all treated alike. The model is told the action was not approved.
- **Run page script** lets the main agent use `chrome_script`. It does not exempt anything from approval: each script call is refused unless [Tool Approvals](#settings-tool-approvals) is `ask`, which sends a confirmation to the agent's bound Telegram DM.

A plain link never needs approval: one that opens a different page. A link that stays on the page waits like a button: a `#` link, an empty one, one back to the same page, one with a click handler written on it, or one marked as a button. A link that changes something when it is opened, such as a sign-out or a confirm link, still goes through.

A page can contain text that tries to give the agent instructions. JClaw marks page text as untrusted when it hands it to the agent, but that is a help and not a guarantee. Keep the lists short. The site list is the stronger protection, and the approval prompt is a second check, not a guarantee.

| Key | Meaning |
|---|---|
| `agent.<name>.chromeBridge.allowedSites` | The sites that agent may open, separated by spaces. |
| `agent.main.chromeBridge.allowAllSites` | `true` or `false`. JClaw refuses it for any agent but `main`. |
| `agent.main.chromeBridge.clickWithoutApproval` | `true` or `false`. JClaw refuses it for any agent but `main`. |
| `agent.main.chromeBridge.allowScript` | `true` or `false`. JClaw refuses it for any agent but `main`. |

## Tasks

Five knobs for the [Tasks](/guide#tasks) subsystem:

| Key                       | Default | Meaning                                                                                                |
|---------------------------|---------|--------------------------------------------------------------------------------------------------------|
| `retentionDays`           | 30      | Days a terminal task (`COMPLETED` / `FAILED` / `CANCELLED` / `LOST`) stays in the DB before `TaskCleanupJob` hard-deletes it along with its run history and the subagent runs its fires started. `0` disables auto-cleanup entirely. Active tasks (`PENDING` / `ACTIVE` / `RUNNING`) are never touched. Max: 3650 (≈10 years). |
| `defaultTimezone`         | *(unset)* | IANA timezone applied to `CRON` / `SCHEDULED` tasks that do not specify their own. Unset, tasks follow the [Timezone](#settings-timezone) setting (`app.timezone`); set it only to run tasks in a different zone. Per-task `timezone` overrides this. `INTERVAL` / `IMMEDIATE` ignore timezone entirely. It takes a name from the list, such as `Asia/Kuala_Lumpur` or `UTC`. JClaw refuses an offset such as `UTC+8` or `+08:00`. |
| `fireIdleSeconds`         | 600     | How long one task run may go without doing anything. Work done by the subagents it is waiting on counts. When it elapses JClaw cancels the run, so a stuck run cannot go on forever. `0` turns the limit off. |
| `fireMaxDurationSeconds`  | 1800    | Longest one task run may take, however busy. When it elapses JClaw cancels the run. `0` turns the limit off. |
| `pauseAfterFailedOccurrences` | 0   | Pause a recurring task when this many of its scheduled runs fail in a row. A run counts as failed only after its retries give up. A run that completes starts the count again, and so does **Resume**. You get one alert when a task is paused, and the [Tasks](/tasks) page shows why under its name. `0` turns this off. |

The retention TTL is also shown next to the [Tasks](/tasks) page title, so auto-deletes do not surprise you.

## Skills Promotion

LLM sanitization for the **promote-to-global** flow on the [Skills](/skills) page. Promoted skills run an LLM pass that redacts embedded secrets and personal data (API keys, tokens, passwords, webhook URLs, names, emails, phone numbers, usernames), replacing each with a placeholder such as `[API_KEY]`. The pass reads the skill's text files: each file whose name says it is text, such as `.md`, `.sh` or `Makefile`, and each file with no extension that holds plain text, such as an Ansible inventory named `hosts` or a script. A script keeps its permission to run. A binary file, and a `LICENSE`, `NOTICE` or `COPYING` file, is published unchanged.

| Key                                | Default                    | Meaning                                                                       |
|------------------------------------|----------------------------|-------------------------------------------------------------------------------|
| `skillsPromotion.provider`         | (main agent's provider)    | LLM provider for the sanitization pass, and for the pass that conforms a skill imported from GitHub to JClaw's format. Defaults to the main agent's. |
| `skillsPromotion.model`            | (main agent's model)       | Model id paired with the above.                                               |
| `skillsPromotion.timeoutSeconds`   | 300                        | Hard timeout for one sanitization pass (30–900 s).                            |
| `skillsPromotion.batchSizeKb`      | 100                        | Source-text batch size sent to the LLM in one pass (10–1000 KB).              |

## Memory: Limits

How many memories reach the prompt. These counts are the *only* bound on their blocks, so between them they decide memory's entire footprint in a turn, which is why they sit here rather than in the config table alone. Each counts whole memories; a value below 1 disables that block. Save writes only the fields you changed.

| Key | Default | Meaning |
|-----|---------|---------|
| `memory.coreload.maxCount` | 20 | Core memories loaded into the prompt on every turn. |
| `memory.recall.limit` | 10 | Memories recalled per turn. |
| `memory.recall.clusterMax` | 10 | **Linked memories recalled together**: when a recalled memory is linked to others, such as a routine and the steps added to it later, they come in together, up to this many. These come on top of `memory.recall.limit`. |
| `memory.consolidation.shortlist.minContainment` | 0.3 | **Consolidation overlap**: a stored memory holding at least this share of a new memory's words is checked to see whether the new one replaces or extends it. Words found in over a tenth of an agent's memories, such as your name, are not counted. Above 0, at most 1. |

## Memory: Embeddings

Vector memory. Recall finds a memory by meaning rather than wording, and capture recognizes a fact you already stored even when you phrase it differently. Off by default; with it off memory still works, falling back to keyword matching for both recall and duplicate detection.

Enable the toggle, then pick a provider and model. Until a model is saved, the toggle reads **no model** and recall and duplicate detection keep matching keywords. **Only providers in the Local section of [LLM Providers](#settings-llm-providers) are offered.** Embedding a memory sends its full text to the provider, so it has to run on hardware you control for memory text not to leave it; the backend rejects any other provider even if the key is set directly through `POST /api/config`. If no local provider is configured, the panel says so instead of listing models.

The classification is yours to make, not something read off the base URL. An address cannot answer it in either direction: a server on a VPN or tailnet looks remote (Tailscale's `100.64.0.0/10` is shared carrier-NAT space, indistinguishable from another subscriber's), while a cloud API behind a local proxy looks local but runs someone else's model. You say which providers you host.

JClaw discovers models live from the provider rather than reading them from the stored catalog, because embedding models generally are not registered there. Saving is gated on a probe that confirms the model actually embeds and records its dimension. Changing the model later marks the corpus **needs re-embedding** and offers a re-embed action that rewrites existing vectors against the new model.

## Memory: Reranker

An optional second pass that re-orders the shortlist recall produced, before it reaches the prompt. Off by default.

Restricted to the same providers as embeddings, for the same reason: the reranker renders the whole candidate shortlist into its prompt, so whatever serves it sees memory text.

| Key | Default | Meaning |
|-----|---------|---------|
| `memory.rerank.enabled` | `false` | Turn the rerank pass on. |
| `memory.rerank.provider` | (unset) | Local provider serving the rerank call. |
| `memory.rerank.model` | (unset) | Model id paired with the above. |

## Tool Approvals

What a dangerous action does when it cannot reach you for approval. It covers every action the approval gate holds (among them the shell tool, launching a coding-harness subagent, installing an app, a write through the `jclaw_api` tool, printing to an address that is neither a found printer nor your default, and calls to an MCP server marked as needing approval), and it is instance-wide: there is no per-agent override.

| Key | Default | Meaning |
|-----|---------|---------|
| `tool.approval.offChannelPolicy` | `allow` | `allow`, `ask`, or `deny` (see below). |
| `telegram.approval.timeout-seconds` | 300 | How long an approval prompt in Telegram or Slack waits for your answer before it expires unanswered. It also sets how long the web chat waits for you to approve a coding run that changes JClaw's own files, and how long an agent's Yes or No question on Telegram waits, no more than 2 minutes in a group. Minimum 1. |

An approval prompt shows the action's arguments in full. When they are too long for one message, JClaw sends them in several messages. Each one is marked like **Arguments, part 2 of 3, call 3fa9c1:**, and the approve and deny buttons come with the last one. Every part of one prompt has the same short code after **call**, and JClaw finishes sending one prompt before it starts the next in the same chat, so the buttons always belong to the parts just above them. On Telegram, JClaw deletes the whole prompt once you have answered it. An action with more than 12,000 characters of arguments is not sent to you: JClaw refuses it and tells the agent to make it shorter or split it. If any part cannot be sent, the action is not approved.

One tool is stricter than this setting. A click by the `chrome_control` tool on anything except a plain link is refused under `allow`, because the page it clicks is your own signed-in browser; `ask` and `deny` behave as the table says. The main agent can be exempted in [Settings → Chrome](#settings-chrome).

This setting is a **fallback, not a replacement for the approval prompt**. When *someone else* messages the agent on Telegram or Slack and that agent has a working binding, you are asked in that chat regardless of what is set here. The Main Agent is the exception: when someone else messages it, or a task someone else set up runs, a tool that needs approval is refused, and you are not asked. It cannot be allowed there, because that would put your screen, your files or your accounts in a stranger's hands with one tap. Such a turn is not offered those tools. Your own messages are not prompted (the channel already established that the sender was you), so this policy is what decides them:

| Who sent the turn | `allow` | `ask` | `deny` |
|--------|---------|-------|--------|
| You (the web UI or its voice mode, or a Telegram, Slack or WhatsApp-Web message the channel proves is yours) | Runs. | Sends a confirmation to the agent's bound Telegram DM. | Refused. |
| Someone else, on a channel that can reach you | Prompted in that chat. | Prompted in that chat. | Prompted in that chat. |
| Someone else with no way to ask (WhatsApp, a binding that cannot prompt, or a task whose origin was never recorded) | Refused. | Sends a confirmation to the bound Telegram DM; refused if there is none. | Refused. |

A Slack binding with no owner saved cannot prove that a message is yours, so there your own messages count as someone else's. If JClaw restarts while a message of yours is still waiting its turn, it runs after the restart as someone else's message.

The Main Agent has the `jclaw_api` tool. Any other agent has it only after you switch it on under **Tools** on that agent's [Agents](/agents) page, and a subagent never has it. [What jclaw_api lets each agent do](/guide#agents-jclaw-api-permissions) shows what each agent can do with it. An agent has the tool only on your own turns where you alone read the reply: the web UI, its voice mode, and your own Telegram, Slack or WhatsApp-Web DM. On someone else's turn it does not have the tool at all, so their messages cannot read JClaw's API through it, and cannot write through it either. Your own message in a Telegram group or a Slack channel does not get it either, because everyone there reads the reply. The same turns withhold `agent_spawn`, which hands the message's task to another of your agents with that agent's own tools. They also withhold the shell (`exec`), so someone else's message never sends you a command to approve, and a group never sees what a command prints.

Every call an agent makes through `jclaw_api` is written to [Logs](/logs) under the `jclaw_api` category, whether it ran or was refused. The line gives the method and path, the names of the fields the call sent (never their values), and the result, for example `PUT /api/router/models/reasoning (body: models): HTTP 200`. An approval prompt for a `jclaw_api` write names the call the same way, on a **Call:** line. A standing approval still covers the whole tool, so the log is where you see each action it let through. Each `jtokkit.safetyMultiplier` key changed through `PATCH /api/config` also gets a line of its own under the `config` category, without its value.

Every change of which provider and model does a job is written to [Logs](/logs) under the `model_choice` category, with who made it, you or an agent. That covers a provider added or deleted, a model added, an agent's models (its own, fallback, compaction and memory), a conversation's model, the Model Router's lists and classifier, and the model settings in the next paragraph. The line names the new provider and model and the ones before, for example `Agent 'helper' model changed by agent 'main' to acme / m2 (was openrouter / gpt-4.1)`. A new provider's line gives its type, the host in its base URL and its models, never its key or the rest of the address. A conversation's model changed with `/model` is not listed.

The Main Agent can correct a few settings for you this way, such as one that still names a model you removed. It sets or clears the provider and model for image captions, speaker labels (**Diarization**), finding an element in Chrome, Skills Promotion, subagents and coding agents, and the `jtokkit.safetyMultiplier` keys. JClaw refuses a model that is not on its provider's list, a coding-agent model that the chosen harness cannot use, and every key beyond these, so the rest of Settings stays yours to change. With Pi or Gemini CLI it saves the coding-agent model without checking that it exists, because those tools use their own providers.

:::gotcha
`allow` only ever loosens **your own** turns. Someone else on a channel that can reach you is prompted either way, and one that cannot fails closed under both `allow` and `deny`, so raising the setting cannot weaken it. Only `ask` gives an unaskable origin any route through, and only by confirming with you first.

Separately, an agent you have granted a standing approval for a tool runs it with no prompt on your own turns (the web UI or its voice mode, or a Telegram, Slack or WhatsApp-Web message the channel proves is yours). JClaw checks that standing grant before this policy, and the grant overrides this policy. So if an agent stopped asking you, a grant is why, not this setting. A standing grant never covers someone else's turn, which is prompted or refused as the table above says.

JClaw creates a standing grant when you tap **✓ Always** on an approval prompt, and it lasts until you revoke it. Tap it only for a tool you are content for that agent to run on your behalf without asking.
:::

Under its two settings rows, the panel lists every standing grant: how many there are, and which tools each agent holds, with a link to that agent. The list is read-only; revoke a grant from the **Standing Tool Approvals** block on the agent's own [Agents](/agents) page.

## Shell Execution

Allowlist and timeout for the shell tool. Per-agent enable/disable lives on each agent's [Agents](/agents) page; this section configures the shared execution policy. The panel says: "Custom agents' commands always run in the OS sandbox and cannot read the home folder outside their workspace." The **sandbox** control decides the same thing for the Main Agent's commands only.

| Key                            | Default | Meaning                                                                                              |
|--------------------------------|---------|------------------------------------------------------------------------------------------------------|
| `shell.allowlist`              | seeded list | Comma-separated command names the agent may run. A command passes when its first word, or that word's file name, is listed; arguments are not checked. First start seeds common commands (`git`, `ls`, `grep`, `curl`, `python3`, `node`, …). |
| `shell.defaultTimeoutSeconds`  | 120     | Wall-clock budget for a command whose call sets no timeout (1 s to `shell.maxTimeoutSeconds` in the panel). A call may set its own, capped at `shell.maxTimeoutSeconds` (600). A command the agent runs in the background has no timeout; its lifetime applies instead. |
| `shell.maxTimeoutSeconds`      | 600     | The longest timeout a call may set; JClaw cuts a longer one to this. Has no row in the panel; set it with `POST /api/config`. |
| `shell.maxOutputBytes`         | 102400  | How much of a command's output reaches the agent (100 KB); the rest is cut, with a note giving the full length. Has no row in the panel; set it with `POST /api/config`. |
| `shell.sandbox`                | `false` | OS-level confinement for the Main Agent's shell commands and for the two audio ffmpeg runs: `false`, `true` (confine every run), or `untrusted` (confine only runs whose origin channel is not your own web chat or voice mode). Set it with the **sandbox** control: *Off*, *Untrusted channels only* or *Every run*. Custom agents' shell commands are always confined, whatever this says. JClaw refuses a save of any other value. When this host cannot start a sandbox, the panel says: "This host has no sandbox mechanism (…). Shell commands are refused here, the main agent's as well as custom agents'. INSTALL.md's sandbox section says how to fix it." |
| `shell.sandbox.homeReads`      | empty | Folders in your home folder that a custom agent's commands may read, even though they cannot read the rest of it. Separate several with commas, and start each with `/` or `~/`. Use it for a tool that is installed outside the `PATH` folders, for example `~/.local/share/uv` when `python3` comes from `uv`. The folders are read-only. The secret folders and JClaw's own folders stay closed, and JClaw refuses a save of a folder outside your home folder or inside a secret folder. There is no control for it in Settings yet: set it with the config API (`POST /api/config`). |
| `shell.sandbox.network`        | `allow` | Whether a confined command can use the network: `allow` or `deny`. Set it with the **sandbox.network** control: *Allow* or *Deny*. With *Deny*, a confined command cannot connect anywhere, not even to this machine, so it cannot send your files out. It always applies to custom agents' commands, even while `shell.sandbox` is off. For the Main Agent it does nothing while `shell.sandbox` is off. Coding harnesses keep their network, because they need their model's API. JClaw refuses a save of any other value. |
| `shell.backgroundLifetimeHours` | 24     | How many hours a program a shell command left running in the background may run. Every 10 minutes, JClaw stops the ones that have run longer. `0` never stops one. |

### Running in the background

An agent sometimes starts a program that keeps running after its command ends, such as a local web server. **Running in the background** lists these programs. Each row shows the command, the agent, when it started, the addresses it listens on, and the file its output goes to. **Stop** ends the program and anything it started. **Refresh** reads the list again.

JClaw also stops such a program when its lifetime runs out, when you delete the conversation that started it, and when you delete the agent. An agent can stop its own programs too. It asks JClaw to stop one, and JClaw refuses when another agent's command started the program, or when no agent's command did.

:::gotcha
*(every network interface)* after an address means other machines on your network can reach that program. Agents are told to use `127.0.0.1` unless you ask for something else. Stop a program you did not expect to see.
:::

A program that closes the files it was given when it started does not appear in the list. A custom agent cannot stop such a program. You can stop it with `kill` in a terminal, and so can the Main Agent, except on Linux where the kernel keeps its commands from stopping a program they did not start (see [Limits that depend on your Linux kernel](/guide#settings-linux-kernel-limits)).

:::gotcha
The allowlist is the safety floor for shell access, and the seeded list is broad: it includes interpreters and network tools such as `python3`, `node`, `curl` and `wget`. Trim it to what your agents need, and be deliberate about what you add. Emptying it, with no per-agent **Bypass allowlist**, means agents can run only the commands their enabled skills allow.
:::

Every agent runs its shell commands in the sandbox, always. A custom agent's commands are confined as described below. A subagent copy follows the agent it was copied from.

While `shell.sandbox` is off, the Main Agent's commands keep everything they had except JClaw's own files. They cannot read or change JClaw's `data`, `certs` and `logs` folders or the folder where skill updates keep your files (`data/skill-kept` unless `jclaw.skills.keptPath` moves it, and hidden wherever it is). They can read the backup folder but not change it, wherever you keep it, unless it is in the agents' workspaces or holds other folders they work in, such as your home folder. They can read JClaw's program files but not change them: the JClaw folder apart from the agents' workspaces, the Play framework JClaw runs on, and the Gradle cache in `~/.gradle`. On a Mac they also cannot rename, move or delete the agents' workspaces folder, or a folder that holds JClaw, such as the one you keep your projects in, or mount a disk image over one of these or over JClaw's program files. They can still change what else is in it. They also cannot attach to JClaw's own Java process, for example with `jcmd`, though they can attach to your other Java programs. On Linux there are two exceptions. They cannot attach to a Java program with a `/tmp` folder of its own, such as one in a container or a service started with a private `/tmp`: `jcmd` gives up after about 10 seconds, and the program can write thread dumps to its output. Where your kernel sets the limit on signals, they also cannot attach to a Java program that no tool has attached to since it started. That limit, and one on abstract sockets, are described in [Limits that depend on your Linux kernel](/guide#settings-linux-kernel-limits). On Linux they also cannot see the environment, working folder or open files of a program started outside them, JClaw included. On Linux they also cannot reach a program that runs as you and would start a command for them: your systemd user manager (`systemctl --user`, `systemd-run --user`), anything else in your `/run/user` folder, such as the session bus, and a tmux or screen session started outside them. On Linux they also cannot see your X display's sockets in `/tmp/.X11-unix` or read its key: the cookie in `~/.Xauthority`, in the file JClaw's own `XAUTHORITY` names, and in the files the programs already running name, such as the one your login screen gives your session or the one an X server was started with. That includes an X server that a STDIO server running without the fence starts, for example with `xvfb-run` for a browser that shows its window. That keeps them off a display that asks for the key, such as one forwarded by `ssh -X` or an Xvfb started with a key: they cannot open a window on it or type into a window there. Many X desktop sessions do not ask for it. On Debian, Ubuntu and Fedora an X session lets in every program you run, key or no key, so there the Main Agent's commands can still open windows on your display and type into your terminal, which runs what they type outside the sandbox, unless your kernel sets the limit on abstract sockets. On a display that asks for the key, they can still read it in two cases: a command that is running when the key is written, for example by `xauth add`, or when a new display starts, can read the new key, and a key kept in a file that no running program names is not hidden. Before each command, JClaw checks which key files the running programs name. If a program does not answer within 5 seconds, for example because it is stuck on a network folder that stopped answering, JClaw refuses the Main Agent's commands and STDIO servers until it answers, so its key is never left readable. The message gives the program's process number, and its name when JClaw could read it. They cannot rename or delete a folder that holds a hidden key, or any folder above it, such as the one `xvfb-run` makes in `/tmp` while it runs. In the same way they cannot read the key of your session manager, the program that restarts the apps of your desktop session, in `~/.ICEauthority` or in a file your session names, so they cannot have it start a command for them. But a command that is running when that key is written again can read the new one, and can then have the session manager start a command for it. A command can start its own tmux or screen session and use it, but the next command cannot reach it. When JClaw runs as root, everything in `/run` is out of their reach, systemd and Docker included. On a Mac they cannot reach a tmux or screen session started outside them either, and they cannot open an app, a file or a link with `open`, which would start the app outside the sandbox. Nor can they send an Apple Event to another app, for example with `osascript` and `tell application`. AppleScript that needs no other app, such as `do shell script`, still runs. On a Mac, a tmux session that a command starts stays open to later commands until JClaw restarts, and a command cannot start a screen session at all. On Linux and on a Mac this covers a tmux or screen session that keeps its socket in the usual folder: one started with a folder of its own, for example with `tmux -S`, can still run a command for them. On Linux three more kinds of program that run as you can still run a command for them: a D-Bus session bus outside `/run/user`, a program that listens on an "abstract" socket (one that has no file) unless your kernel sets the limit on them, and an SSH server on this machine that accepts your key, because they can still read `~/.ssh`. The Main Agent's browser and Chrome tools still open web pages. On macOS a sandboxed command cannot run a program that runs with root's rights, so `sudo`, `su`, `crontab` and `traceroute` do not run in the Main Agent's commands, while `ps` and `top` do. Where JClaw cannot start a sandbox, the Main Agent's commands are refused too. To change JClaw's code, use a [coding run that edits JClaw's own files](/guide#subagents-edit-jclaw).

Two more limits hold for the Main Agent's commands on Linux. They cannot rename, move or delete the agents' workspaces folder, or a folder that holds JClaw or the Play framework it runs on, such as the one you keep your projects in, though they can still change what else is in it. And they cannot start a sandbox that mounts folders of its own, such as `bwrap` or `unshare -m`: it stops with "No permissions to create a new namespace" or "Operation not permitted". A browser's own sandbox, such as Chromium's, still works. The same two limits hold for a STDIO server that runs behind the fence. If a server needs such a sandbox, you can set it to run without the fence.

You can keep JClaw's folder, the agents' workspaces folder, the shared skills or the backup folder behind a symbolic link. JClaw follows each link once, when it starts. If you set a path in Settings after that, JClaw follows it the first time it uses it. If you change a link while JClaw runs, JClaw and its commands keep using the folder it led to before. JClaw then does not restart or upgrade itself, and says which link changed. Run `jclaw restart` in a terminal to use the new folder, or point the link back at the old one. If you name the backup folder by a link that leads into JClaw's `data` folder, the Main Agent's commands cannot read it: set its path inside `data` instead.

`shell.sandbox` confines the Main Agent's `exec` further, as described below. It also covers `diarize_audio`'s ffmpeg extraction and the ffmpeg transcode of an audio attachment on its way to a model.

On macOS a confined process runs under `sandbox-exec`: writes are denied outside the agent's workspace and the system temp directories (the two ffmpeg runs get only their temp directory), and reads of `~/.ssh`, `~/.aws`, `~/.gnupg`, `~/.config/gcloud`, `~/.kube` and `~/.netrc` are refused. JClaw's own `data`, `certs`, `conf` and `logs` folders, its backup folder and the folder where skill updates keep your files (`data/skill-kept` unless `jclaw.skills.keptPath` moves it, and hidden wherever it is) can be neither read nor written, and neither can JClaw's own `.git` and `.claude` folders. Nor can a confined process rename, move or delete a folder that holds one of these, or mount a disk image over any folder. An image it opens without naming a folder still opens under `/Volumes`. A custom agent's command also cannot read your home folder. It can read only its own workspace there, the folders in your home folder that are on JClaw's `PATH` (such as `~/.local/bin`), and the folders you list in `shell.sandbox.homeReads`, so the tools it runs still start. A `PATH` the agent sets for its own command does not open anything. The Main Agent's confined commands can still read your home folder.

On Linux a confined process runs under `bwrap`, which builds the visible filesystem from nothing: your home folder is empty, apart from the workspace when it lives there, and those secrets and JClaw's folders, its `.git` and `.claude` among them, are absent rather than denied. This is the same for every agent. If you keep the backup folder, or the folder where skill updates keep your files, in the Main Agent's workspace, its confined commands also cannot rename, move or delete that folder or one that holds it, though they can still change what else is in the workspace. In that case they also cannot start a sandbox that mounts folders of its own, such as `bwrap` or `unshare -m`.

On Linux JClaw also starts no confined process, and nothing behind the Main Agent's or an MCP server's fence, while it cannot look at, or cannot make, a folder it keeps from them. The message names that folder and what to change: the folder to open to JClaw's user again (`chmod u+rwx`), or the link that leads nowhere or the file that is in the way. A command that a web page steers can cause this too, by closing a folder above one JClaw keeps from it, such as your backup folder. Then no agent's command and no STDIO MCP server starts, and no agent can undo it: open the folder the message names yourself.

The exception is a folder where all those above it belong to another user, such as a backup folder on a disk mounted under `/mnt` that is away: commands still run then. It does not hold if JClaw starts while the disk is away and the backup folder's path goes through a link in a folder of your own, such as your home folder. The link then leads nowhere, and nothing starts until it leads to a folder again.

If an agent's workspace is a link into a folder JClaw keeps from that agent or into another agent's workspace, or to a folder that holds either, such as the workspaces folder itself, JClaw refuses each confined command of that agent. The same goes for a folder that holds a link on the way to another agent's workspace. The message names the link and where it leads. Replace the link with a real folder, and the commands run again. A link to an ordinary folder in the workspaces folder works like a real folder, as long as only one agent uses it: when the workspaces of two agents lead to the same folder, JClaw refuses the commands of each agent whose workspace is a link. JClaw does not open that agent's files either, for its tools or on its page (see [Workspace manager](/guide#agents-workspace-manager)). If JClaw finds, while it prepares a command, that a link has taken the workspace's place, it refuses that command too and tells the agent to send it again.

A confined command cannot move, delete or replace the workspace folder itself. It can still make, rename and delete its own files and folders inside it.

The Main Agent's confined commands also cannot attach to JClaw's own Java process, or to any other Java program of yours, such as an IDE, a Gradle daemon or another JClaw, or send a signal to a program outside the command, just like a custom agent's. On macOS they also cannot have the system open an app with `open`, as a custom agent's commands cannot, so they cannot open a web page or a file in another app. Nor can they have a screen session started outside them run a command, and they cannot read or write a folder named `.screen`, where screen keeps its sessions. They can still attach to a Java program they start themselves, for example with `jcmd`, except in two cases: on macOS while `shell.sandbox.network` is *Deny*, they cannot attach to any Java program, and when JClaw runs in Docker, `jcmd` does not find the program (see the gotcha below). On macOS, unless `shell.sandbox.network` is *Deny*, `jps` and `jcmd -l` run outside the sandbox do not list the Java programs they start. They cannot reach a program outside the sandbox through a socket file either, such as Docker or your SSH agent. On macOS that includes a socket file in the workspace, and only two kinds of socket file stay open: the one the system uses to look up network names, and the one a Java program they started listens on for `jcmd`. On macOS they also cannot remove or rename a socket file, even one they made, or connect to one they made, so a tool that talks to its own helper program through a socket file fails. On Linux they get empty `/run` and `/var/run` folders of their own, as a custom agent's commands do, and the same sockets stay open there: see the list below.

A custom agent's command also cannot attach to a Java program that runs outside the sandbox, JClaw included. On macOS it cannot attach to a Java program it starts itself either, so `jcmd`, `jstack` and a Java agent that attaches to its own program fail there.

A custom agent's command also cannot send a signal to a program that runs outside it. So `kill` and `pkill` in its command do not stop your programs, JClaw itself or another agent's programs. Each command runs in a sandbox of its own, so they do not stop a program that an earlier command of the same agent left running in the background either. To stop that program, the agent asks JClaw, and JClaw stops it from outside the sandbox. Inside one command, signals work as usual: a command can stop a program that it started itself.

:::gotcha
When JClaw runs in Docker, `ps` does not work in a custom agent's command or in the Main Agent's confined commands, and `pgrep`, `pkill` and `jcmd` do not find the programs that the command started. Docker hides parts of `/proc`, so the command sees the container's process list, with numbers that mean nothing inside the sandbox. `kill` with a number the shell gives, such as `$!`, still works inside one command. On Linux outside a container these tools work, and they show only the command's own programs.
:::

A custom agent's command also cannot reach a program that runs outside the sandbox through a socket file. Such a program does what it is asked with your rights: Docker Desktop, Colima and Podman can start a container that sees any folder on your machine. So on macOS the command connects to a socket file only in its own workspace and in its own temp folder. JClaw makes that temp folder for the agent and points `TMPDIR` to it, because the usual temp folder is shared with every program you run. The command cannot move a socket, or the folder that holds one, from the shared temp folders into its own folders. One socket outside those folders stays open on macOS: the one the system uses to look up network names. On Linux the command gets empty `/tmp`, `/run` and `/var/run` folders of its own, so the Docker and Podman sockets and your session's D-Bus are not there. A socket file in another folder on Linux can still be reached: see the list below. On macOS the command also cannot have the system open an app or a file, so `open` fails. Nor can it have a screen session started outside it run a command, and it cannot read or write a folder named `.screen`, where screen keeps its sessions.

:::gotcha
A program that a custom agent starts with its socket at a fixed path in `/tmp` cannot be reached there on macOS. Give it a socket path in the workspace, or a port on `127.0.0.1`. The Main Agent's confined commands cannot reach a socket file in the workspace on macOS either, so for them use a port on `127.0.0.1`.
:::

:::gotcha
On macOS a custom agent's command can make a folder in `/tmp` or in the shared temp folder, but it cannot remove or rename one there. `rm -rf` on such a folder removes the files inside and then fails with *Operation not permitted*. Files in those folders are not affected. For a temp folder, use `$TMPDIR` or the workspace, for example `mktemp -d "$TMPDIR/work.XXXXXX"`. `mktemp -d` on its own makes its folder in the shared temp folder.
:::

### Limits that depend on your Linux kernel {#linux-kernel-limits}

Linux 6.12 or later, or an earlier kernel to which your distribution added them, can set two more limits on the Main Agent's commands while `shell.sandbox` is off, on STDIO servers that run behind the fence, and on coding runs that **acp.sandbox** does not confine. JClaw sets each one that your kernel offers:

- **Signals.** A command cannot send a signal to a program outside it. So it cannot stop your programs, JClaw itself or what another command started.
- **Abstract sockets.** A command cannot connect to a program that listens on an "abstract" socket, one that has no file. So it cannot use an X display through the display's local sockets, whether the display asks for a key or not, nor a session bus that listens on such a socket.

They have a cost. `kill` and `pkill` stop only programs that the same command started. A program that an earlier command left running is out of reach too, but the Main Agent can ask JClaw to stop it, and you can stop it under **Running in the background**. `jcmd` cannot attach to a Java program that no tool has attached to since it started. A script that uses `kill -0` to see whether a program runs finds that it does not.

| Linux system | Signals | Abstract sockets |
|---|---|---|
| Ubuntu 26.04, Ubuntu 24.04 with the newer HWE kernel, RHEL and AlmaLinux 9.8 and 10 | Yes | Yes |
| RHEL and AlmaLinux 9.7 | No | Yes |
| Ubuntu 24.04 with its standard kernel, RHEL and AlmaLinux 9.6 and earlier | No | No |

In Docker, the kernel of the host counts. When your kernel lacks a limit, commands run without it, and JClaw writes one warning to its log, in the `tool` category, that names what is missing. When your kernel offers a limit and JClaw cannot set it, JClaw refuses the command and says why.

Neither limit covers a socket that has a file. So on every kernel a command can still reach a tmux or screen session in a folder of its own, a session bus that listens in `/tmp`, and your session manager if it reads a new key. It can also still use an SSH server on this machine that accepts your key.

### What the sandbox stops and what it does not

For a custom agent's commands, the sandbox stops these:

- Writing a file outside the workspace and the temp folders.
- Reading your home folder outside the workspace, and reading or writing JClaw's own folders.
- On macOS, connecting to a socket file outside the workspace and the command's own temp folder, and moving one into them. That covers the control sockets of Docker Desktop, Colima and Podman and your SSH agent.
- On Linux, connecting to a socket file in `/tmp`, `/run`, `/var/run` or your home folder outside the workspace. That covers the control sockets of Docker, Docker Desktop, Colima and Podman, and the D-Bus of your session and of the system.
- On macOS, removing or renaming a folder in `/tmp` or in the shared temp folder.
- Opening an app or a file with `open` on macOS.
- On macOS, asking a screen session started outside the command to run a command, which it would run outside the sandbox with your rights.
- Attaching to a Java program outside the sandbox.
- Sending a signal to a program outside the command, for example with `kill`. That covers your programs, JClaw itself and other agents' programs.

It does not stop these:

- **The network**, while `shell.sandbox.network` is *Allow*. The command can connect to any address. That includes a program on this machine that listens on a network port, such as a database, or Docker when you have turned on its TCP port. *Deny* stops all of it.
- **Reading files outside your home folder** that your account can read.
- **On Linux, a socket that has no file.** Some desktop programs listen on such an "abstract" socket, for example the X11 display, and on some systems your session's D-Bus. *Deny* stops these too, because they belong to the network.
- **On Linux, a socket file in any other folder**, if your account may connect to it. LXD and Incus keep their control socket under `/var/lib` or `/var/snap`, and an account in their group can use it. *Deny* does not stop this.
- **On macOS, system services that are not socket files.** A command can still read and change app preferences with `defaults`, and the keychain still answers its requests. Whether the keychain gives out a saved item without asking you was not tested.

If one of these matters for an agent, do not give that agent the shell, or run JClaw in a container.

A confined `exec` keeps package caches in the agent's workspace, in its `.cache` folder: `UV_CACHE_DIR`, `npm_config_cache`, `PIP_CACHE_DIR` and `XDG_CACHE_HOME` point there, because `uv`, `npm` and `pip` cannot write their usual caches in your home folder.

With `shell.sandbox.network` set to `deny`, a confined process also has no network. On macOS, `sandbox-exec` refuses every connection it tries to open. On Linux, `bwrap` gives it a network of its own with nothing else in it.

:::gotcha
The sandbox bounds **reach**, not grammar: the allowlist above is unchanged, so `echo hi; rm -rf ~/Documents` still passes it and still runs both statements; the `rm` now fails on every path outside the workspace. It also fails closed. On a host that cannot start a sandbox (native Windows, a machine missing `sandbox-exec` or `bwrap`, or a Linux machine where `bwrap` cannot create its namespaces), a custom agent's command is refused with a message that names the cause, and nothing runs. The Main Agent's commands are refused there too, whatever `shell.sandbox` says. On Linux, JClaw checks by starting `bwrap` for real, so an installed `bwrap` that cannot work counts as no sandbox. That check does not cover one case: a `bwrap` that starts but cannot give a command a process list of its own. There every custom agent's command, every command `shell.sandbox` confines and every confined coding run is refused, while the **sandbox** control still shows no problem.
:::

## Malware and Virus Scanners

Hash-based reputation lookups that scan every binary inside a skill before it is installed. Each scanner hashes the file with SHA-256 and asks an external service whether that hash appears in its known-malware catalog. **File bytes never leave the host.**

JClaw runs multiple scanners independently and they compose under OR: a skill is rejected if any enabled scanner flags any binary. A scanner is only active when both **enabled** is on *and* its API key is configured. Each row links to the provider's signup page.

Off by default; turn on for environments where users can upload arbitrary skill bundles.

## Source-only controls

These operator controls have no panel on this page. They are set and read through the API rather than the UI, so they are listed here to keep them findable.

| Key / endpoint            | Default        | Meaning                                                                                       |
|---------------------------|----------------|-----------------------------------------------------------------------------------------------|
| `web_fetch.allowlist`     | (empty)        | Comma-separated hosts the `web_fetch` tool may reach. Empty means unrestricted.                |
| `GET /api/metrics/db-pool`| —              | Current HikariCP occupancy: `active`, `idle`, `total`, `awaiting`, `max`. Needs you to be signed in. The Main Agent can read it too, through `jclaw_api`. |

Set the allowlist with `POST /api/config`:

```bash
curl -X POST http://localhost:9000/api/config \
  -H 'Content-Type: application/json' \
  --cookie 'PLAY_SESSION=…' \
  -d '{"key": "web_fetch.allowlist", "value": "example.com, docs.example.org"}'
```

An entry matches that exact host and any subdomain of it, so `example.com` covers `docs.example.com` but not `notexample.com`. The check runs on the initial URL **and on every redirect hop**, so an allowed host cannot bounce a fetch onward to one you never listed. Delete the key (or set it blank) to go back to unrestricted.

:::gotcha
The allowlist is off by default, and that default is the shipped state on every install. `SsrfGuard` already blocks `web_fetch` from reaching loopback, link-local and private ranges, but nothing constrains what *leaves*. An agent following a prompt injection can encode conversation content into a URL on any public host it is allowed to reach. If that matters for your install, set the allowlist; leaving it empty is a choice, not a safe default.
:::

For the pool endpoint, `awaiting` is the number that signals trouble: a sustained non-zero value means callers are blocking on `db.pool.timeout` waiting for a connection. `active` sitting near `max` is normal on a busy system.

---

## Tips

:::tip Add keys you actually need
The provider list is long. Do not enable a provider you are not using; every enabled provider with a missing key becomes a "configure me" badge somewhere in the UI. Start with one, get an agent working end to end, then add more.
:::

:::note Restart sensitivity
Most settings take effect immediately. A handful (some OCR backends, a few provider settings that affect connection pools) only take effect at the next server restart; the UI flags those with an inline note.
:::

## Where to go next

- [Getting Started](/guide#getting-started): the canonical first-time setup walkthrough.
- [Agents](/guide#agents): once a provider is configured, the next stop.
- [Logs & Dashboard](/guide#logs-and-dashboard): for operator visibility into what JClaw is doing.
