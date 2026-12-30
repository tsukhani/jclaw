# Settings: Database & Maintenance

Your conversations, agents, tasks, memories and settings are in one database file, `data/jclaw.mv.db` in the JClaw folder. Use this page to protect that file, to get your data back, and to keep JClaw up to date.

| What happened | Go to |
|---|---|
| You deleted or changed something by mistake | [Restore a backup](/guide#settings-database-restore) |
| The database shows **Attention** or **Critical** | [Repair the database](/guide#settings-database-repair) |
| JClaw did not come back after a restart | [When a restart goes wrong](/guide#settings-database-restart-problems) |
| An upgrade failed, or you want the old version back | [Undo an upgrade](/guide#settings-database-undo-upgrade) |
| You forgot your password | [Password](/guide#settings-database-password) |

## Backups

JClaw makes no automatic backups until you choose a time. To set a daily backup, open **Database**, choose a time under **Schedule**, and press **Save**.

- **Back up now** makes one at once. JClaw keeps running.
- **keep 7** is how many of its own backups JClaw keeps. After each new one it deletes the oldest. Click it to change the number.
- If JClaw is off at the scheduled time, it makes the backup when you start it later that day.
- If a scheduled backup fails, the reason is under **Schedule**. JClaw sends no alert.

Backups go to `data/backups/`, on the same disk as the database. Download one now and then, and keep it somewhere else.

### What a backup leaves out {#backup-contents}

A backup holds the database and the agents' memory graph. It does not hold files. Copy these yourself:

- `certs/.env`, which holds the key to your saved credentials
- `workspace/`, with your agents' files and the files you attached in chats
- skills and apps that you installed
- `conf/application.conf`, if you changed it

:::gotcha Keep certs/.env with your backups
Without the right `certs/.env`, a restored database opens, but you must enter every API key and token again.
:::

### Marks in the backup list {#backup-marks}

| Mark | What it means | What to do |
|---|---|---|
| **Check failed** | The copy did not pass JClaw's test, even on a second try. | You can still restore it here. Do not open it with other database tools. |
| **Unencrypted** | Anyone with this file can read your saved credentials. | Delete it with **Delete them**, unless you need it to go back to an old JClaw version. |

## Restore a backup {#restore}

A restore replaces the whole database. Everything after the backup is lost. Your settings, password and saved credentials also go back to that day.

1. Download the backup that you want to restore, if it is the oldest in the list. The next step can delete it.
2. Press **Back up now**, so that you can return to today's data.
3. Press **Restore** beside a backup, or **Restore from a file…** for a `.zip` that you kept elsewhere.
4. Confirm. JClaw restarts, and the page reconnects on its own. The confirmation names each chat whose reply [the restart stops](#restart-chats).

JClaw checks the backup first. If the check or the restore fails, your current database stays as it was.

### Undo a restore {#undo-restore}

Restore the backup from step 2. If you did not make one, the old database is still in `data/`. JClaw deletes it at the next successful backup, and a scheduled one counts.

1. Run `jclaw stop` in a terminal.
2. In `data/`, move `jclaw.mv.db` and the folder `memory-graph` somewhere else.
3. Rename `jclaw.mv.db.pre-restore` to `jclaw.mv.db`, and `memory-graph.pre-restore`, if it is there, to `memory-graph`.
4. Run `jclaw start`.

## Check the database's health {#health}

The top line of **Database** shows the state of the file, its size and the age of the last backup.

| State | What it means | What to do |
|---|---|---|
| **Healthy** | No read errors in the last 7 days. | Nothing. |
| **Attention** | JClaw could not read parts of the file in the last 7 days. | Back up now, then repair. |
| **Critical** | The database does not answer. | Repair it, or restore a backup. |

A power cut, or a crash of the whole computer, can lose the last changes before it. A normal stop loses nothing.

A **search index** line means that JClaw is rebuilding its search. Until it ends, text searches can miss results. If it says **Rebuild failed**, fix the cause it names and restart JClaw.

## Repair the database {#repair}

A repair saves everything that JClaw can still read. What it cannot read is lost. A restore, in contrast, loses everything after the backup.

1. Press **Back up now**, if the database still answers.
2. Press **Repair**. JClaw stops, rebuilds the database and starts again.
3. Compare **Restored** with **Expected** for each table. A lower number means lost rows.

If the page does not open, run `jclaw repair` in a terminal.

The damaged file stays in `data/` for another try. When you are sure that nothing is missing, press **Clean up repair files**. The button works only when the repair recovered everything and the database is healthy.

## Free disk space {#compaction}

About a fifth of the file is normally unused. When at least half of it and 100 MB are unused, the panel shows **Space to reclaim**. Press **Compact** to make the file smaller. JClaw restarts, so choose a quiet moment. It never compacts on its own.

If a compaction stops partway, your database stays as it was.

**Where the space goes** shows which tables are large and how fast they grow. To free other space, delete old backups or [archived logs](/guide#settings-delete-archives).

## Saved credentials {#encrypted-credentials}

JClaw encrypts your API keys, channel tokens and other saved secrets. The key comes from `certs/.env`, so a stolen copy of the database alone does not reveal them.

To change the key, run `jclaw secret`, then `jclaw restart`. You must then sign in again. With Docker, follow `INSTALL.md` instead.

- **Never delete `certs/.env` to get a new key.** That makes every saved credential unreadable.
- **Older backups still need the old key.** JClaw keeps it in `certs/.env` as `PLAY_SECRET_PREVIOUS`, and logs when you can remove that line. Save the old value with those backups. Before you restore one, put that line back in `certs/.env`.

If the panel shows **Old credential copies**, press **Compact**. Until you do, the file and each new backup still hold the old copies.

## Upgrade JClaw {#upgrade}

1. Open **Maintenance**. The panel shows your version and the newest one, with **What's new in** that version.
2. Make a backup under **Database**.
3. Press **Upgrade to** the new version.

JClaw keeps running while it downloads and checks the release, then it restarts. Your data, agents' files, credentials, apps and skills stay. If you changed `conf/application.conf`, your file stays too. The new one is beside it as `conf/application.conf.new-<version>`. Copy the new settings into your file, because some protect your data.

### Undo an upgrade {#undo-upgrade}

If the new version does not start within four minutes, JClaw puts back the old version and the database from before the upgrade. The panel says so, and `logs/upgrade.log` has the cause.

To go back later, run `jclaw upgrade --version <tag>`, with the tag of the release you want. This does not undo what the newer version changed in the database. If the old version has trouble with it, restore your backup from before the upgrade. You then lose everything since that backup.

### When there is no upgrade button {#no-upgrade-button}

| Your installation | How to upgrade |
|---|---|
| Docker | Run `install-docker.sh` again, in the folder with `docker-compose.yml`. The panel shows the command. |
| Source checkout | `git pull` |
| Windows without a shell | Install Git for Windows, or run JClaw under WSL. |
| A folder that JClaw cannot write to | Give JClaw's user write access to it. |

## Restart JClaw {#restart}

Press **Restart** under **Maintenance**. The confirmation names each chat that is still writing a reply, and tells you how many task runs and subagent runs it will stop. JClaw is usually back within a minute, and the page reconnects on its own. The first start after an upgrade or a Java change takes longer.

When JClaw is back, it also tells you in a direct message. It does so on each Telegram, Slack or WhatsApp Web connection that has your account saved.

You can also ask the Main Agent to restart JClaw. [Tool Approvals](/guide#settings-security-tool-approvals) decides whether it may. It tells you which chats are still writing a reply, and then restarts JClaw. Other agents and scheduled tasks cannot.

In a container, JClaw starts again only if the container has a restart policy. JClaw's Docker Compose file sets one.

### What a chat sees {#restart-chats}

A restart does not wait for replies to finish. Each chat that is still writing one, on the web, Telegram, Slack or WhatsApp, keeps what it already shows and gets this message:

> The system is restarting, so this reply stops here. Please send your message again in a minute.

The person then sends their message again. Messages that were still waiting are not lost: JClaw answers them once it is back.

A restart takes nothing back. If the agent was in the middle of a step, such as sending an email, the message adds "Its last step may already be done." The agent sees which step it was, and is told to check before doing it again.

An upgrade, a restore, a repair or a compaction does the same. If JClaw stops without warning, such as in a power cut, the chat gets a similar message once JClaw is back.

### When a restart goes wrong {#restart-problems}

- **The page says that the restart failed.** JClaw is not running. Read `logs/restart.log`, then run `jclaw start` in a terminal.
- **JClaw did not come back after a restore, a repair or a compaction.** Read `logs/database.log`, then run `jclaw start`.
- **The button is disabled.** The text beside it says why.
- **JClaw says that a link changed.** A folder it uses is behind a symbolic link that now leads elsewhere. JClaw does not restart or upgrade itself until you run `jclaw restart` in a terminal, or point the link back.

## Java runtime

JClaw runs on Java. What you must do depends on who installed it:

| Your Java | How it gets updates |
|---|---|
| **Set up by the JClaw installer** | JClaw looks for a new patch every day and downloads it. It installs the patch at the next restart. |
| **Installed by you** | JClaw tells you about a new patch, and you install it. Or press **Switch to Zulu** or **Switch to Temurin**, and JClaw keeps a Java of its own up to date. |
| **In a container** | It comes with a newer JClaw image. |

JClaw never restarts on its own for this. Press **Restart now** when it suits you, or **Cancel** to drop the download. Zulu and Temurin are builds of the same Java, and JClaw runs the same on both.

If a new Java fails its checks, JClaw keeps the one it has. **Last start:** says why.

To go back after an update, run `jclaw stop`. In the JClaw folder, rename `jre` to another name and `jre.previous` to `jre`. Then run `jclaw start`.

## Password

- **To change it**, press **Reset** under **Maintenance**. JClaw signs you out everywhere and asks for a new password.
- **If you forgot it**, run `jclaw reset` in a terminal, then `jclaw restart`. Open JClaw to choose a new one.

:::gotcha Choose the new password at once
Until you do, the first person who opens JClaw can choose it and take control.
:::

A password needs at least 12 characters. JClaw refuses one that is known from a data breach. It asks the Have I Been Pwned service, and sends only part of a fingerprint, never the password.

After 10 failed sign-ins within five minutes, JClaw refuses more from that address until the five minutes are over.

## Terminal commands {#commands}

These work even when the page does not open. In a source checkout, type `./jclaw.sh` in place of `jclaw`.

| Command | What it does |
|---|---|
| `jclaw backup` | Makes a backup. `--list` shows them, and `--out <folder>` writes to another folder. |
| `jclaw restore <file>` | Restores a backup, by file or by its name in the list. |
| `jclaw repair` | Repairs the database. |
| `jclaw db-clean` | Deletes the files that a repair left. |
| `jclaw compact` | Makes the database file smaller. |
| `jclaw db-status` | Shows the size, health and last backup. |
| `jclaw upgrade --check` | Shows whether a new version exists. |
