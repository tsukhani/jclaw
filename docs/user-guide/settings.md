# Settings

The [Settings](/settings) page is where you connect services and decide how JClaw works. Pick an item in the list on the left to open its settings.

Most changes apply at once. A setting that waits for a restart says so.

## Find a setting

This page covers the **System** group, except **Database** and **Maintenance**. The other groups have pages of their own.

| To change | Read |
|---|---|
| Backups, repair, upgrades, restarts, Java, the password | [Database & Maintenance](/guide#settings-database) |
| Model, decision, search and proxy providers | [Providers](/guide#settings-providers) |
| Speech, voice mode, images, video | [Audio, Image & Video](/guide#settings-media) |
| Chat, model router, subagents, coding, browser, Chrome, tasks, skills | [Agents & Automation](/guide#settings-agents) |
| What agents remember, and what they may do | [Memory & Security](/guide#settings-security) |

Lists of models open with a **Type to filter models** box. Type part of a name, then press Enter to pick the first match.

## Saved secrets

JClaw never shows a saved API key, token or password again. You see `••••••••` instead.

- **To replace it**, press the pencil and enter the whole new value. If you save an empty field, the old value stays.
- **To delete it**, press the pencil, then **Remove**. Some secrets have no **Remove** button.

JClaw stores these secrets encrypted. The key comes from the file `certs/.env` in the JClaw folder.

### When a red banner says credentials do not decrypt {#credentials-do-not-decrypt}

The banner means that `certs/.env` is not the one these credentials were saved with. This happens when the file was replaced, or when the database came from another installation. JClaw treats each listed credential as missing.

To fix it, do one of these:

- Put the old `certs/.env` back and restart JClaw. All the credentials work again.
- Press **Enter it again** beside each credential, and enter it.

## Timezone

Your agents use this timezone for the current date and time. Tasks and daily backups follow it too. Tasks can have their own default timezone, under **Tasks** in the same list.

Until you choose one, JClaw uses the timezone of the computer it runs on.

## Logging

JClaw keeps its log in two places: the events on the [Logs](/logs) page, and log files on disk.

| Setting | Default | What it does |
|---|---|---|
| **Logging Levels** | None | How much detail one part of JClaw writes to the log files. Useful when you look into a problem. |
| **Event Log Retention** | 30 days | How long the **Logs** page keeps an event. The minimum is 1 day. |
| **Compression Metrics Retention** | 30 days | How long JClaw keeps each chat compression event. Use 30 to 3650 days, or 0 to keep them all. |

A cleanup deletes older entries when JClaw starts, and then once a day.

To get more detail, enter a logger name, choose a level such as **DEBUG**, and press the plus button. Use `root` for all of JClaw. Delete the row when you are done, because detailed logs take more disk space.

### Free the disk space that logs use {#delete-archives}

**Logs** shows the size of the log files. JClaw deletes archived files after 30 days. **Delete archives** deletes them now and keeps the current file. You cannot undo it, and you lose the history of past problems.

## Performance

**Runtime** shows what JClaw uses right now. Two figures cause questions:

- **Process memory** is the memory that JClaw really takes from your computer. It is well above **Heap**, and that is normal.
- **LLM calls in flight** is the number of model calls running now. Below it, **queued** is how many wait for their turn.

Below it, two settings limit how many model calls run at the same time:

| Setting | Default | What it limits |
|---|---|---|
| **maxRequestsPerHost** | 8 for each processor core, from 64 to 256 | Calls to one provider |
| **maxRequests** | Twice that number | Calls to all providers together |

Lower **maxRequestsPerHost** if a provider refuses calls because too many run at once.

## Uploads

These limits apply to the files that you attach to a chat message. On this page you can only make them smaller.

| Setting | Default and maximum | Applies to |
|---|---|---|
| **maxImageBytes** | 20 MB | One image |
| **maxAudioBytes** | 100 MB | One audio file |
| **maxFileBytes** | 100 MB | One file of any other type |
| **maxFiles** | 5 | Files in one message |

You enter the sizes in MB.

## Printers

Choose the printer that agents use when they do not name one. Agents can print only after you turn on the `printer` tool on their [Agents](/agents) page.

1. Press **Scan**. JClaw looks for printers on your network.
2. Press **Set default** beside a printer.
3. Under **Job options**, choose paper, sides and quality, then press **Save options**. The choices come from the printer.

If the scan finds nothing, enter the printer's address under **Host or IP** and press **Set default** there. Scans often fail over a VPN or in a container.

**Not answering** beside the printer usually means that its address changed. Scan again and set it again.

## Telemetry

JClaw can send traces and metrics about its own work to an OpenTelemetry collector, a server that gathers such data. It is off by default, and most people do not need it. It never sends your prompts or the replies.

1. Set **exporter.endpoint** to the address of your collector.
2. If the collector needs a key, put it in **exporter.secretHeaders**, as `name=value`.
3. Tick **enabled**.
4. Press **Send test span**. **Delivered** means that the collector received it. **Not delivered** shows the reason.

| Setting | Default |
|---|---|
| **exporter.endpoint** | `http://localhost:4318` |
| **exporter.protocol** | `http/protobuf`; the other choice is `grpc` |
| **service.name** | `jclaw`; a change applies at the next restart |
| **traces.sampler.ratio** | `1.0`, which records every request; `0.1` records one in ten |

## Alerts

JClaw can message you when something fails while you are not looking. Alerts are off until you choose where they go.

1. Connect the channel to the Main Agent, because alerts go out through its channels.
2. Choose the channel, and enter the target from the table below.
3. Press **Save**. **Turn off** stops all alerts.

| Channel | Target |
|---|---|
| **Telegram** | Chat ID |
| **Slack** | Channel ID |
| **WhatsApp** | Phone number |
| **Web chat** | Conversation ID |

:::gotcha JClaw does not test the channel
When you save, JClaw does not check that the channel is connected. If it cannot deliver an alert, it only writes it to the [Logs](/logs) page, as `OPERATOR_ALERT`.
:::

### What JClaw alerts you about {#what-alerts-cover}

| Problem | Also when it works again |
|---|---|
| A model provider, decision provider or MCP server stops answering | Yes |
| JClaw turns an MCP server off after too many failed connections, 20 by default | No |
| JClaw has to use an older protocol with an MCP server | No |
| A Telegram or Slack bot cannot connect | Yes |
| A program that a feature needs stops working, such as `ffmpeg` or a local model provider | Yes |
| A local helper, such as speech-to-text, or the agents' browser does not start | Yes |
| A run of a repeating task fails after its retries, or a task's run is cut off because JClaw stopped | No |
| A change to an agent's workspace file waits for your approval | No |
| A model that you still use is gone from its provider's list, while [price updates](/guide#settings-providers-model-prices) are on | No |
| Saved credentials do not decrypt when JClaw starts | No |

You get one message for each outage, not one for each failed attempt. A failed backup sends no alert, so check [Backups](/guide#settings-database-backups) yourself.
