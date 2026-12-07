# Skills, Tools & MCP Servers

Out of the box, an agent can read your messages, reason, and reply. To do anything else (search the web, run a shell command, query Postgres, write a file, talk to your team's Jira) it needs **capabilities**. This section covers the three ways JClaw lets you add capabilities to an agent.

| Page                             | What it provides                                                  |
|----------------------------------|-------------------------------------------------------------------|
| [Skills](/skills)                | Reusable instruction bundles you attach to agents (markdown the agent reads when a task calls for it). |
| [Tools](/tools)                  | First-party capabilities built into JClaw (web fetch, shell, file system, search, etc.). |
| [MCP Servers](/mcp-servers)      | External servers that expose additional tools via the Model Context Protocol. |

Each page is a catalog. The actual binding of "which agent gets which capability" happens on the [Agents](/agents) page.

---

## Skills

A skill is a chunk of markdown: instructions, examples, a methodology. An agent reads it when a task calls for it. Its system prompt lists each attached skill's name and description, not the body. To read the body, the agent needs the `filesystem` tool or the `skill_read` tool (see [Reading skills](#skills-tools-mcp-reading-skills)). Use skills for capabilities you want to reuse across multiple agents:

- A coding style guide.
- A research methodology ("always cite, always cross-check").
- An output template ("respond in JSON with these fields").
- A persona ("you are a careful, thorough technical reviewer").

Skills can also contribute shell commands to an agent's effective allowlist (visible on the [Agents](/guide#agents) edit form under *Shell Allowlist*). So a "git wrangler" skill can grant the commands it needs, without you editing the global allowlist by hand.

### Global skills vs agent skills

The [Skills](/skills) page splits into two columns:

- **Global Skills** (left): the library you have built. Drag any global skill onto an agent on the right to assign it.
- **Agent Skills** (right): every agent, with the skills currently attached to each.

Assigning a skill runs two checks before anything is copied, and a failure shows as a banner on the page. First, every tool the skill lists in `jclaw-tools` (under `metadata` in its frontmatter) must exist and be enabled for that agent. Otherwise you get *Cannot add skill '…' to agent '…': missing tools — disabled: […]; unknown: […]. Enable the required tools for this agent and try again.* Second, JClaw malware-scans every binary file in the skill by SHA-256 hash, with the scanners configured in [Settings → Malware and Virus Scanners](/guide#settings-malware-and-virus-scanners), and a hit refuses with *malware detected*. With no scanner enabled, the scan is skipped. A scanner that errors or times out fails open. In both cases the skill is added. Verdicts are logged under category `scanner` in [Logs](/logs). Dragging a skill the agent already holds at the same or a newer version only re-enables it, and neither check runs.

When the library holds a newer version of a skill an agent has, the skill's row under that agent shows **→ v** and the new version. Click it, or drag the skill onto the agent again, to update the agent's copy. An update replaces the skill's folder with the library's copy, then puts back the files you put in the old copy: every file in its `credentials/` folder, and every file that sits beside one of the same name ending in `.example`, such as a `config.env` you filled in from `config.env.example`. The skill reads them where it did before. Where the new version ships its own file at the same path, the new copy has the library's file instead, except in `credentials/`: a library skill in the old format keeps only blank placeholders there, so your file replaces one. A link is never put back. When the new version needs secrets or settings the agent does not have yet, or the update will keep files, the page names them before anything is replaced. A value that another skill of the agent holds while that skill is switched off is named with that skill: switch it on, and this skill can use the value too. Click **Cancel**, and nothing changes.

**Removing a skill from an agent.** The trash icon on the skill's row under the agent deletes the agent's copy. When the skill holds secrets or settings, files with content in its `credentials/` folder, files kept from its earlier updates, or something it saved in `skill-state/`, such as a sign-in session or cookies, the page names each of them and asks first. A secret or setting that another of the agent's skills also uses is not deleted. It moves to one of those skills, so the skills that read it keep working: a switched-on one, the first by name. A value that no other skill uses is deleted, and a secret's value cannot be recovered. Click **Cancel**, and nothing changes. If something changes between the question and your **Delete**, such as a value added in another tab, JClaw refuses the delete and the page says so. Delete it again to see what it would do now. A skill that holds none of these is deleted without a question.

Switching a skill off on the [Agents](/agents) page deletes nothing. When other switched-on skills of the agent need a secret or setting it holds, the page names them and asks first, because they stop until you switch it on again.

JClaw also keeps a copy of each of those files outside the agent's workspace, in `data/skill-kept/` in JClaw's folder, where neither the skill nor the agent can read it. The skill's Secrets panel lists these copies under **Kept files**, so you can move a value from one into the skill's secrets.

You can also **promote** an agent-specific skill back into the global library by dragging it from the right column to the left. This is the workflow for refining a skill on one agent first, then making it reusable everywhere. Promotion converts the library's copy to the vault format (see [The vault format](#skills-tools-mcp-the-vault-format)), and the page shows what it changed. The agent you dragged it from keeps its own copy and its values: while you drag, the drop area says so, as in *Release to promote (its values stay on finance)*. Promotion then routes the skill through an LLM sanitization pass; see [Settings → Skills Promotion](/guide#settings) for the provider/model/timeout knobs.

### Creating a skill

Skills are not written on this page. Ways to get one:

- **Browse catalog**: the button at the top of the page opens the importable-skills catalogs: static ones (the GitHub/Mastra index, with search, sort and category facets) and the dynamic ClawHub registry (search plus paging). **Import** pulls a skill straight into **Global Skills** in one click. The skill keeps its own name, description and license; JClaw converts it to the vault format and adds the tools it needs. What changed shows under the skill's row, and **Show details** lists each change.
- **Import zip**: the button beside **Browse catalog** takes a skill zip, either one exported from JClaw or a skill built for Claude. It runs the same checks as a catalog import and converts the skill the same way. If **Global Skills** already has a skill of that name, the page asks before replacing it, and says so when the library's copy is in the old format. An upload older than the version in the library is refused.
- **Author it** with the built-in **skill-creator** skill: ask an agent (in [Chat](/chat)) to make a skill, and it writes one into that agent's workspace. A skill has a **Name** (short identifier), a **Description** (shown in the library), and **Content** (the markdown body the agent reads when it uses the skill). If the skill needs a key or a password, the agent does not ask you for it in chat. It lists each secret in the skill's own guide, and the skill shows **Needs values** until you add them in its Secrets panel. Before it saves a new skill, it checks that every key the skill reads is listed there, that no file in it holds or reads a key, and that a session key from a sign-in is a renewed secret, so a new skill never keeps a key in a file. A skill's `credentials/` folder is kept only for older skills; ask the agent to refactor one, and it moves the skill onto the Secrets panel. Once it is good, drag it from the agent's column to **Global Skills** to promote it for reuse.

### Viewing

Click any skill row to open a **read-only** viewer of its files. A library skill that is not yet in the vault format shows **Old format** on its row and in the viewer's header. Click the mark to open the skill: the **Old format** box at the top of the viewer names what converting it would declare, remove and move, and which agents keep their own copies. Files in a skill's `credentials/` folder show masked: a JSON file shows its keys with `[CREDENTIAL]` for each value, and any other file shows only `[CREDENTIAL]`. A global skill can be **renamed** inline (double-click its name in the Global Skills column) and **deleted** from its row; to change its content, edit it via the skill-creator skill in an agent's workspace (then re-promote if it is a global skill). Each agent runs its own copy of a skill, made when the skill was assigned. So a re-promoted global skill reaches an agent only once you assign it to that agent again; past conversations keep the prompt they were created with.

Agents cannot open those files either. The file and documents tools refuse any file in a skill's `credentials/` folder, and any file in the workspace's `skill-state/` folder, where a skill keeps the secrets it saves between runs, such as a session key. So do printing, uploading a file in Chrome and sending a file in a Telegram reply. An agent can still save a new value there, and the skill's own scripts read it. JClaw does not publish an app whose folder holds a skill's `credentials/` folder or a link to another file.

### The vault format

In the vault format, a skill's folder holds `SKILL.md`; in `tools/`, its scripts and the files they or the agent use as they are, such as data, templates, images and fonts; in `references/`, Markdown only; and no value. Each key or setting the skill needs is listed in the `secrets` block of its `SKILL.md` (see [Secrets](#skills-tools-mcp-secrets)), and each agent stores its own values in the skill's Secrets panel. Importing from the catalog, uploading a zip and promoting an agent's skill all convert the skill to this format:

- Every file in its `credentials/` folder except its README is removed, and each value in it is listed in the `secrets` block. So is any file whose name says it holds values, whatever it holds: a `.env` file such as `.env.local` or `prod.env`; a JSON, YAML, INI, TOML, `.properties`, `.cfg` or `.conf` file named `config`, `settings`, `secrets` or `credentials`, such as `config.json` or `settings.local.yaml`, but not its schema, such as `config.schema.json`; a text file or a table whose name is, or ends in, a password, token, secret or credentials, such as `password.txt`, `github-token.json` or `password.csv`, or whose name is `key`, `pass` or `auth`, or ends in a key after the kind of key, such as `api_key`, `ssh-key` or `deploy_key`; but not one whose name only starts with or holds such a word, such as `token-limits.txt`, nor one that ends in a key after another word, such as `hot_key.txt`, nor a table named only `key` or `keys`, such as `keys.csv`; a file a tool keeps its sign-in in, such as `.netrc`, `.pgpass`, `.git-credentials`, `.pypirc`, a `credentials` file with no extension, or a `config` file with no extension in an `aws`, `.aws`, `kube` or `.kube` folder; and a key file such as a `.pem`, `.p12`, `.key`, `.der`, `.p8` or `.ppk`. This holds in `tools/` too: only a script or a program keeps what it holds, and a data file is never one, whatever its permissions. Any other JSON or YAML file counts when JClaw finds a password or key in it, at any depth, and so does an INI or TOML file of `[sections]`; a translation, which is a file in a translations folder such as `i18n/` or `locales/` named for a language or in a language's own folder, as `i18n/fr.json`, `messages_fr.properties` and `locales/es/common.json` are, counts only when it holds something shaped like a key, and so does a flat JSON, YAML or `.properties` translation named `auth`, as `locales/en/auth.json` is, so a page's label for a password field stays, and a *Check:* line names the file for you to look at; a translation named `auth` in another form, such as a nested `auth.json` or an `auth.ini`, and one with any other name that says it holds values, such as `locales/en/secrets.json`, `config.json`, `settings.json`, `password.json` or `token.json`, is removed as it is anywhere else; a key two sections share gets its section's name in front, as `[backup] password` becomes `BACKUP_PASSWORD`. A plain top-level key gets a name of its own, such as `STRIPE_API_KEY`; a nested key becomes one value that holds its JSON; a file with no plain value, such as one that holds only a web address, becomes one value for the whole file, and so does a file in which a key's name is itself a key, such as a token used as a JSON key. The value itself is not kept, so each agent that adds the skill shows **Needs values** until you set them there. A file JClaw cannot read is removed with nothing listed, and a *Check:* line names it: a binary file, one over 2 MB, or one whose text is in an encoding JClaw cannot read. JClaw does read text saved as UTF-16 with a byte order mark, as Windows PowerShell 5 writes it. Outside `credentials/`, a script, a document in Markdown, HTML or another markup, and a template such as `.env.example` are never removed this way.
- A key found in any other text file, a script or a document included, is replaced by its name, such as `$STRIPE_API_KEY`, and listed in the `secrets` block. A webhook's address counts as a key when its name says so and the address carries a token, a run of eight or more letters and digits, as in `SLACK_WEBHOOK_URL=https://hooks.slack.com/services/T0AB12CD3/…`, since anyone who has it can post; a link to a page about webhooks does not. A key typed into the `secrets` block itself is cut from that line. JClaw does not read a text file over 2 MB for keys, nor open an archive or a database such as a `.zip` or `.sqlite` file: it keeps the file, and a *Check:* line names it, as it does any other file it cannot read as text that is not a picture, a font or a program. A file whose name says it holds text, such as `notes.txt`, but whose encoding JClaw cannot read is left out, and a *Check:* line says to save it as UTF-8. A *Check:* line also names a document or data file that looks like it holds a value JClaw did not replace, such as `password: correcthorsebatterystaple` in a note, since a password of plain words looks like any other word.
- A PDF, Word or RTF document wherever it sits, `tools/` included, or a web page outside `tools/`, a `templates` folder and a folder that moves to `tools/`, becomes a Markdown file in `references/` that holds its text only, without its layout or images, as `guide.pdf` becomes `references/guide.md`. A document in which JClaw finds no text, such as a scanned PDF, is left out, and a *Check:* line says so. A text file such as `notes.txt` keeps its text under a Markdown name, unless it sits in `tools/` or in a folder that moves there, where it keeps its name.
- A `LICENSE`, `NOTICE` or `COPYING` file moves to `references/` as Markdown with its text unchanged, as `LICENSE.txt` becomes `references/LICENSE.md`. Promotion never sends it to the sanitization pass.
- Other files move into `tools/` or `references/`, and the paths `SKILL.md` gives for them follow. A folder moves whole: into `references/` when everything in it is or becomes Markdown, otherwise into `tools/`. Code or data directly in `references/`, such as `references/colors.csv`, moves to `tools/`. A `Tools/`, `References/` or `Credentials/` folder spelled with a capital counts as `tools/`, `references/` or `credentials/`. Repository files such as `.github/` and editor settings are left out.

The page then shows what changed: how many values were listed, which files moved, which were removed and which were left out. It stays until you click **Dismiss** (×) or the next result replaces it. **Show details** lists each change with where it came from; on a small or short screen it opens in a box over the page. A line starting *Check:* names something to fix by hand, such as a script that still reads a file the conversion removed, and the variables to read instead. A skill already in the format says *it was already in the vault format, so nothing in it changed.*

If no malware scanner is set up, a *Check:* line also says that the skill's binary files were not scanned, and names them. A file GitHub fails to send during a catalog import is named in a *Check:* line too, since the skill is imported without it: import the skill again to try once more.

### Secrets

When you open a skill from an agent's column, the **Secrets** panel lists the keys, passwords and cookie jars stored for that skill on that agent. Each secret has a name, a value and the hosts it may be sent to.

- The panel lists the secrets the skill says it needs, each marked **Needs a value**, **Optional, not set**, **Renewed at sign-in, not set**, **Set in** another skill of the same agent, or **Filled by** another skill's sign-in when that skill holds it as a renewed secret with no value yet. A mark that names another skill also says when that skill is switched off, is not offered right now, as when a tool it needs is off or it still needs a value of its own, or is no longer installed. A name set in a skill that is no longer installed still belongs to it, so no **Add** is offered: add that skill back to the agent to change or delete the value in its panel. **Add** beside one opens the form with its name filled in and an example host shown. A secret set in a skill that is switched off or not offered still counts as missing: switch that skill, or the tool it needs, on to use it. A secret filled by another skill's sign-in counts as missing until that sign-in has stored a value.
- **Add secret** adds one the skill does not list, and asks for all three. The name uses capital letters, digits and underscores, such as `NAS_PASSWORD`. Each host is a name, such as `api.example.com` or `nas.example.com:5001`, with no `https://`. It may end in a path, such as `api.example.com/v1/sessions/current`, to send the secret only there (see **Where a value can go** below). Separate hosts with commas or spaces.
- **Replace** sets a new value or new hosts. Leave **Value** empty to keep the stored value and change only the hosts.
- **Delete** removes the secret after you confirm.
- A **renewed** secret is a session key that the service hands out when the skill signs in. Tick **Renewed: JClaw takes its value from a sign-in answer** and fill in the capture rule: the **Method** and **Path** of the sign-in; under **Value is in**, whether the key is in **A JSON field** or **A response header**, with that field's or header's name; and under **Secret the sign-in sends**, the secret of this skill that the sign-in sends, such as its password, and under **Sent in**, where the sign-in sends it: **A JSON field**, **A form field** or **A request header**, with its name, or **The Basic auth password**. A sign-in that renews the key with the key itself names the renewed secret there, which then needs a value of its own to send. **Add** on a secret the skill's guide marks as renewed starts with the box ticked and the rule the guide suggests filled in, marked as coming from the skill's own files until none of the parts you type is still what the guide suggested. **Replace** starts with the box ticked only for a secret that already has a rule. Ticking the box on an empty rule fills in the suggestion the same way. If JClaw cannot read the suggestion, the form shows its text and leaves the rule for you. The path is the whole path on the host, as the service receives it, such as `/v1/sessions/current`. A JSON field, in the answer or under **Sent in**, is one at the top level, such as `session` in `{"session": "…"}`, not one inside another object. A form field under **Sent in** may name a nested one, such as `user[password]` or `user.password`. A rule cannot take a cookie: `Set-Cookie` and `Cookie` are refused as its header. A rule whose secret is not one of this skill's is refused, and so is one whose secret has no value yet or is sent to none of this secret's hosts, since it could never take a value. Deleting a secret that a rule names is refused too: change or remove the rule first. A renewed secret needs no value: leave **Value** empty and JClaw stores one at the skill's next sign-in, or type one to start with. Its row shows the rule and when JClaw last renewed it. Untick the box to remove the rule; the secret then needs a value. A secret the skill's guide marks as renewed but that has no rule says so: until you save a rule, the key its sign-in returns reaches the skill's commands as plain text. A renewed secret never makes its own skill not runnable, but another skill that uses the same name needs it to have a value first.
- A **cookie jar** holds a site's sign-in cookies, for a site that keeps you signed in with cookies rather than with a key. Its row is marked **Cookie jar**, and its form has no **Value**. Export the site's cookies from a browser where you are signed in, with a cookie-export extension, then paste the export into **Cookies**, click **Choose file…**, or drag the file onto the form or onto the jar's row. JClaw reads a list of cookies as such an extension saves it, or a JSON object of names to values. The export is read in the page and never shown: the form says how many cookies it read, and **Paste a different export** starts again. A cookies.txt file is refused, and so is a file over 1 MB or an export of more than 100 cookies. Cookies that have already expired are left out, and the form names them. In **Hosts**, type the exact host names the cookies are for, such as `learning.example.com`, with no path: `example.com` does not cover `learning.example.com`. Before you save, the form says how many of the cookies those hosts would send, and a button such as **Add learning.example.com** adds a host the others need. A jar whose hosts would send none of its cookies is refused, and so is a host that another jar of the agent already has. A JSON object of names to values says nothing about domains, so JClaw sets each cookie for each host in **Hosts** as it stands when you save. The jar's row shows its hosts, when you last saved the jar, when JClaw last updated the jar and what changed, and how many cookies have expired. Its button, such as **Show the 11 cookies**, lists each cookie by name, with the hosts it goes to, its path and its expiry, never its value. **Replace** takes a new export, which replaces every cookie in the jar; leave **Cookies** empty to change only the hosts.

Below the secrets, **Settings** lists the values the skill needs that are not secret, such as a service's address, a user name or a path. A setting's value is shown as it is, and **Edit** changes it. A skill's commands receive each setting as it is, under its name, as in `$NAS_URL`. A name is used once on an agent, across its secrets and its settings. A name that reads as a key, token or password, such as one ending in `_KEY`, `_PASS` or `_TOKEN`, is always a secret, even if the skill's guide calls it a setting. A setting that holds what looks like a key, or the value of a secret the agent already has, is refused. The skill's guide is written by the agent, so it can give a password an innocent name: never type a password, key or token under Settings, where it shows as you type.

**Kept files** lists the copies JClaw kept of the files in the skill's old copy when it was updated (see [Global skills vs agent skills](#skills-tools-mcp-global-skills-vs-agent-skills)): each one's path, its size and when it was kept, never what it holds. **Delete** removes one after you confirm. To use one, choose it under **Value from** when you add or replace a secret or a setting. If the file has plain assignments, lines such as `NAME=value`, JClaw takes the value from the last line for that name: an `export` before the name, the quotes around the value and a ` # comment` after it are left out, so `export JIRA_URL="https://jira.example.com"   # Jira` gives `https://jira.example.com`. A value with a `$` outside single quotes, or a quote that does not close on its line, is refused, because only a shell can read it: type that value instead. A secret can also come from a file with no such lines, such as a key file, which is one value, without spaces or line breaks at either end; a setting cannot. JClaw deletes a kept file once each name in it that the skill asks for has a value, whether you took it from that file, from another one or typed it, so you can take one value after another from the same file. A file with no such lines is deleted once its value is stored. At the same time, JClaw deletes the skill's own copy of the file, which the update put back, so no plain copy of the value is left in the skill. It does so only while that copy is unchanged and every name in it is one the skill asks for, or, for a file with no such lines, when the skill asks for the name you stored it as. A copy you changed, or one with other lines in it, stays, since the skill may still read it. Removing the skill from the agent, or deleting the agent, deletes its kept files too.

A skill is **not runnable** while a secret or setting it needs has no value. The panel says so at its top and names what is missing, the skill's header shows **Not runnable**, and on the Skills page the skill shows **Needs values** under each agent that has it. The agent is not offered the skill until everything it needs has a value. Anything marked optional does not count. On each turn you start, the agent is told which of its switched-on skills it is not offered for this reason, what each one needs and where to add it, so it can tell you why it cannot do what such a skill does. In [Chat](/chat), a **Needs values** notice names the same skills, and its **Open Secrets panel** link opens this panel (see [Picking an agent](/guide#chat-picking-an-agent)).

A skill says what it needs in its own guide, `SKILL.md`, in a code block marked `secrets`. The block has one line for each secret: the name, an example host, and a comment that says what it is, as in `NAS_PASS=nas.example.com:5001   # The DSM account's password`. A setting's line starts with `setting`, as in `setting NAS_URL=https://nas.example.com:5001   # The NAS address`. A renewed secret's line starts with `renewed` and can suggest its capture rule after `from`, with the secret its sign-in sends and where after `using`, as in `renewed SHOP_SESSION_KEY=api.example-shop.com from POST /v1/sessions json session using SHOP_PASSWORD in json password   # The session key`. A cookie jar's line starts with `jar`, with the site's host as its example, as in `jar SITE_COOKIES=learning.example.com   # The site's sign-in cookies`. A comment that starts with "Optional" marks a value the skill can run without. No value goes in that block. A skill's folder holds nothing else that it needs to reach a service: no settings file.

That guide is part of the skill, and an agent can change the files of its own skills. So read a description, an example host and a suggested capture rule as a hint, not as a fact. JClaw never fills in a host from the file: the secret goes only to the hosts you type. A suggested rule fills the form, marked as coming from the skill's own files, and does nothing until you save it; after that, changing or deleting the line in the file changes nothing. Before you save, check each host and the rule against the real service.

JClaw stores each value encrypted. No page, agent or API call returns a value, you included, so the panel shows only each secret's name, hosts and when it was set, a renewed secret's rule and when it was renewed, and a cookie jar's cookies by name, without their values. Only you can add, replace or delete a secret: agents cannot, the Main Agent included. The only values JClaw writes itself are a renewed secret's, taken from a sign-in answer under your rule, and a cookie jar's cookies, taken from what its hosts send back. Removing the skill from the agent deletes its secrets, except each one another of the agent's skills uses, which moves to that skill (see [Global skills vs agent skills](#skills-tools-mcp-global-skills-vs-agent-skills)). Deleting the agent deletes them all. A global skill has no secrets, and neither does a copy of a skill on another agent.

#### How a skill's commands use a secret

A command is never given a secret's value. It is given a stand-in, and JClaw puts the value in only when the command sends it to one of the secret's hosts.

- **Which commands get one.** A shell command gets a secret when it names it, as `$NAS_PASSWORD` or `${NAS_PASSWORD}`, or when it runs in that skill's folder or names it, as `skills/nas-filestation/`. Every other command runs as usual. The skill must be switched on for the agent, and a subagent's commands get the secrets of the agent it works for. Each name can belong to only one skill on an agent, so a second skill's commands can use the first skill's secret by its name.
- **What the command sees.** The variable holds a stand-in that starts with `jclaw-secret-`. Printing it shows the stand-in, never the value. The command's HTTPS requests go through JClaw, which puts the value where the stand-in stands: in the address, a header, a sign-in, or the body. It encodes the value to suit the place, for example for a form or for JSON.
- **Where a value can go.** Only to the hosts listed with the secret. A host without a port means port 443, so list a host on another port with its port, such as `nas.example.com:5001`. A host listed with a path takes the value only on that path: list a sign-in password as `api.example.com/v1/sessions/current`, and a command that sends it to any other address on that host is refused, so no other endpoint can trade the password for a session. JClaw reads the path the way the sign-in's capture rule does, so a different letter case, a doubled slash or a `.json` ending still counts as the same path, and a path a service could read more than one way, such as one with an encoded slash, gets no value. A path that ends in `/`, such as `api.example.com/v1/`, takes everything below it. Such a secret cannot be part of the address's path itself, only of its query, a header, a sign-in or the body. A request that carries a stand-in to any other host is refused before it leaves your computer, and so is a stand-in that is unknown, whose command has ended, or that a change has stopped. JClaw never follows a redirect for the command. If a service sends a value back as it is stored, the command receives the stand-in instead. A copy the service sends back written another way, such as percent-encoded, is not recognized and reaches the command as it is.
- **How long it lasts.** A command's stand-ins work only while that command runs: they stop when it finishes, is stopped or times out. A stand-in also stops at once, while the command keeps running, when you switch its skill off or remove it, switch off a tool the skill needs, switch off or delete an MCP server it needs, change or delete the secret, or delete the agent; the command's other secrets keep working. A renewed secret's new value taken from a sign-in is the one exception: the running commands that hold the secret send it at once, as long as its hosts stay the same. A value you type for a renewed secret is a change like any other: the running commands that hold the secret stop sending it, and the next command gets the new value. A stopped stand-in stays stopped until that command ends, even if you switch the skill back on: run the command again to use the secret. A command started in the background gets no secrets, and its output says so.
- **A cookie jar.** A command gets a jar by the same rule as a secret, but no variable holds it, so a second skill uses another skill's jar by declaring it in its own guide: the commands that run in its folder or name it get the jar too. Each HTTPS request the command sends to the jar's hosts carries the jar's cookies that apply to it, by domain, path and expiry. Each cookie those hosts set in answer is stored in the jar, so the site's renewed sign-in is kept. A cookie they set in answer to a command that was not given the jar is dropped. No command sees the `Set-Cookie` header. Where the site sends a jar cookie's value back, the command gets a stand-in in its place, which JClaw turns back into the cookie only on a request to the jar's hosts; a value shorter than 8 characters is left as it is. When the site answers as if you were signed out, export the cookies again and use **Replace**.
- **What is not covered.** Only HTTPS requests carry a secret. A command that connects by SSH, or to a database, cannot use one.
- **A sign-in's session key, with a renewed secret.** JClaw takes the key from the sign-in's answer, stores it, and gives the command its stand-in for that secret where the key was, or `[renewed: NAME]` when it was not given that secret. The same stand-in sends the new key at once, every other running command that holds the secret sends it too, and later commands get it. JClaw replaces the key where it appears as it took it: a copy of it in the answer written another way, such as percent-encoded, is not recognized.
  - **What is matched.** A request to one of the renewed secret's hosts that the service would treat as the rule's sign-in, answered with a success or a redirect. JClaw reads the request as a lenient service does: repeated slashes, `.` and `..` parts, a trailing slash, escaped letters, `;` parameters such as `;jsessionid=…`, letter case and the query do not matter, and an ending such as `.json` or `.xml` on the last part may be left off the request or the rule, but not both. A `HEAD` counts as a `GET`, and an `X-HTTP-Method-Override`, `X-HTTP-Method` or `X-Method-Override` header, or a `_method` field in the query, in a form or in a JSON body, counts as the method it names. A form or JSON body too long for JClaw to read whole, over 1 MiB, counts as any method. The key is taken only when the request sends the stand-in of the rule's secret, which has a value, exactly once and in the place the rule names.
  - **What is withheld.** When JClaw cannot take the key, it withholds the whole answer and stores nothing. The command gets `JClaw withheld this response: renewing a secret from it failed.`, and [Logs](/logs) says why. That happens when the key is not where the rule says (no such field, a field that is not text, an answer that is not JSON, longer than 1 MiB or still compressed), when the answer has the field or header twice, when the key is longer than 65,536 characters or holds a line break, and when storing it fails or the rule changed while the sign-in was on its way. It also happens when the request sent the rule's secret more than once, or anywhere other than the place the rule names, such as in another field, a header, the address or Basic auth: JClaw puts the secret's value wherever its stand-in stands, so your secret went out with no way to tell whose session the answer holds. When the secret was sent in a body too long to read whole, JClaw cannot tell where it went, and withholds the same way. A path with an escaped slash (`%2F`) or backslash (`%5C`), or one escaped twice (`%252F`, `%255C`) or an escaped dot escaped again (`%252e`), can be read more than one way: when one reading could be the sign-in, the answer is withheld too. If JClaw cannot read the capture rules at all, it does not send the request, and the command gets `JClaw could not check this request's secrets; try again.`; an agent JClaw last read with no rule at all is not held up that way.
  - **What passes as before.** An answer from another host, to another method or path, or that is neither a success nor a redirect, and an answer to a sign-in that never sent the rule's secret.
- **A sign-in's session is not protected without a renewed secret.** When a command signs in with a stored password and the service answers with a session id or key that no renewed secret's rule takes, the command receives that session as ordinary text. That includes a sign-in at another path of the service than the one your rule names, if the service has one. A sign-in that never sends the rule's secret, such as one with a password the command typed itself, passes as before too: that session belongs to whoever supplied the password, and JClaw stores nothing. Keep sessions short on such services. A plain API key has no such gap.
- **Values that still reach a command are masked in what it returns.** Before a tool's result reaches the agent or the conversation, JClaw replaces every credential value it holds with a mask that names it, such as `[masked: JIRA_PERSONAL_TOKEN]`: each skill's secrets, your provider keys, and your channels' tokens. It masks what a skill saved for itself in `skill-state/` too, such as a session key or a cookie jar's tokens, so a skill keeps only secrets there. An agent cannot save that mask over a file's real value: a write that would leave a file more masks than it holds is refused, so after reading a file whose key shows masked, the agent changes only the lines it needs. It also masks text shaped like a key, such as one starting `sk-` or `ghp_`; the `tools.maskTokenShapes` setting, set to `false`, turns that part off. A value shorter than 8 characters is not masked.

### Exporting to Claude

JClaw skills use the same format as Claude's skills. **Export for Claude** (the download icon on a Global Skills row) saves the skill as a zip. Unzip it into `~/.claude/skills/` for Claude Code, or upload the zip as a skill in the Claude app.

The zip never carries a credential value. A JSON file in `credentials/` keeps only its keys, and other files in `credentials/` are left out. If the skill's instructions call JClaw tools by name, its `compatibility` field says so, because Claude has no tools with those names.

If Claude would refuse the skill, nothing is saved and the page says why, for example *Claude would not accept this skill: Description cannot contain angle brackets (< or >)*.

:::tip Start broad, then split
A skill that is too narrow gets duplicated. A skill that is too broad gets attached to agents that do not need most of it. When in doubt, start broad and split when you notice an agent ignoring half the skill's content.
:::

---

## Tools

The [Tools](/tools) page is a catalog of every built-in capability JClaw ships with. Each card shows:

- **Icon and name.**
- **Category**: `System`, `Web`, `Files`, or `Utilities`. (MCP-server tools are not listed here; they live on the [MCP Servers](#skills-tools-mcp-mcp-servers) page.)
- **Description**: what the tool does in one or two sentences.
- **Functions**: the individual actions the tool exposes. Expand the card to see the per-function detail.

Use the **category pills** at the top of the page to filter, and **Expand all** / **Collapse all** to control density.

### How tools become available to an agent

Tools listed here are *available*. To make a tool *active* for a specific agent:

1. Open [Agents](/agents).
2. Click the agent.
3. Scroll to **Tools** in the edit form.
4. Turn on the switch next to the tool.

A few tools require extra setup (an API key, a workspace path, a shell allowlist entry); that config lives under the matching [Settings](/guide#settings) section.

Two `System` tools hand work on. `subagent_spawn` runs a helper copy of the calling agent. `agent_spawn` hands a task to another of your agents by name and returns its reply; it is off for every agent but the Main Agent until you switch it on, and is offered only on a turn you read alone. See [Handing work to another agent](/guide#subagents-agent-spawn).

When `exec`, `filesystem`, `web_fetch` or `web_scrape` fails, the agent gets the error in three parts (what broke, what to check, and how to retry), so it can correct the call rather than repeat it.

:::note Why is this not just one page?
Tools are a *catalog*, and binding tools to agents is an *agent* concern. Keeping them on separate pages means the catalog stays clean as your roster of agents grows.
:::

### Reading skills

An agent reads a skill's `SKILL.md` with the `filesystem` tool. That tool also writes files, so you may keep it off for some agents, such as one that talks to customers. Such an agent still sees the names and descriptions of its skills, but it cannot open them.

Turn on `skill_read` for that agent instead. It does one thing: given the name of a skill attached to the agent, it returns that skill's `SKILL.md`. It cannot open any other file in the skill's folder, it reads only the skills listed in the agent's system prompt, and it cannot write anything. A `SKILL.md` longer than 40,000 characters is cut there, and the reply says how much was shown.

The agent's system prompt follows the tools it has:

- With `filesystem`, the agent is told to read the skill with `filesystem`.
- With `skill_read` and no `filesystem`, the agent is told to call `skill_read` with the skill's name.
- With neither, the agent is told it cannot open its skills, so it works from their descriptions.

A scheduled task with a tool list follows the same rule, using only the tools on both the task's list and the agent's. The list can only take tools away, so it cannot turn on `skill_read` for an agent that has it off.

`skill_read` is **off by default for every agent**, the main agent included. An agent that has `filesystem` does not need it.

### Printing

The `printer` tool discovers printers on the local network and sends jobs to them, with no CUPS, no `lp`, and no OS printing subsystem. It is JVM-native end to end, so it behaves identically on macOS, Linux, and Windows, and works inside a container that has no print stack at all.

Four actions: `discover` (mDNS/Bonjour scan), `print` (a workspace file by path, or literal text), `status`, and `cancel`.

JClaw tries three backends in order, and the order is about **how much each can tell you**, not speed:

| Backend | Port | Reports back? |
|---|---|---|
| IPP | 631 | Yes: job id and printer-reported state |
| Raw socket (JetDirect) | 9100 | No: a successful write only proves the bytes left this machine |
| LPD (RFC 1179) | 515 | Barely: a one-byte acknowledgement of receipt |

An agent can pass `protocol` (`IPP`, `IPPS`, `RAW` or `LPD`) to use that one backend, with no fallback.

JClaw surfaces that difference rather than hiding it. When a job goes out over raw socket or LPD, the tool's reply says explicitly that the backend cannot confirm the document printed. An agent reporting "printed successfully" off a blind write would be stating something it has no way to know.

**Job options.** `sides` (one-sided, two-sided-long-edge, two-sided-short-edge), `color` (color, monochrome, auto) and `media` (a paper size like `iso_a4_210x297mm`, or a tray name the printer advertises). Omit any of them to use the job options saved in [Settings → Printers](/guide#settings-printers), then the printer's own default.

These options are **IPP-only**. They travel as RFC 8011 job-template attributes, and the byte-stream backends have nowhere to put them. If a job asks for double-sided and then falls back to raw socket or LPD, it prints single-sided; the tool says so explicitly rather than letting you discover it from the paper.

:::gotcha Printing is physical and irreversible
Paper comes out of a device in someone's room and there is no undo. The tool never guesses a target. `print` goes to the printer the agent names, or to the default saved in [Settings → Printers](/guide#settings-printers), and refuses when there is neither. The tool is **off by default for every agent**. Turn it on deliberately, per agent, on the [Agents](/agents) page.
:::

If `discover` returns nothing, that is often the network rather than the printer: mDNS is link-local, so it is routinely blocked on VPNs and in containers without a multicast route. Pass the printer's address as `host` to bypass discovery. An address that is neither a discovered printer nor the saved default is treated as a dangerous action and goes through the same approval gate as `exec` (see [Settings → Tool Approvals](/guide#settings-tool-approvals)); a link-local, multicast or `0.0.0.0` address is refused outright.

### Image generation

`generate_image` draws an image from a text prompt and shows it inline in the reply. It is **off by default for every agent**, and it works only once you choose a backend in [Settings → Image Generation](/guide#settings-image-generation); until then a call returns an error asking you to pick one. An agent can set a size or an aspect ratio, restyle the image the user last uploaded in the conversation (`use_reference_image`), and write a copy to its workspace with `save_to`.

On the Replicate backend, `model` picks the model for one image, as an owner/name slug such as `black-forest-labs/flux-kontext-pro`; the configured model is left as it is. The call is refused, and nothing is sent to the provider, when the backend is not Replicate, when the slug is not in the Replicate catalog (the refusal lists the ones that are), or when that catalog cannot be loaded.

---

### Web fetching and scraping

`web_fetch` reads one page. `web_scrape` reads a page and the pages it links to. Both return readable Markdown by default, and an agent can ask for something else:

- **`format`**: `text` for the content without Markdown markup, or `json` for a record per page (address, which fetcher succeeded, content, and for a single page its links). `web_fetch` also offers `html` for the raw page source.
- **`extract`**: named values instead of the whole page. Each field is a CSS selector, with `@attr` to read an attribute, for example `{"price": ".price", "next": "a.next@href"}`. Every page comes back as those fields only, which keeps a crawl small.
- **`metadata`**: the page's own structured data, including its title, description, canonical address, OpenGraph and Twitter card properties, and JSON-LD blocks. Many product, article, recipe and event pages publish their facts this way.
- **`save`** (`web_scrape` only): write the result to the agent's workspace as Markdown, text, or JSON Lines with one page per line, and return only a summary and the file name. A saved crawl is not limited by the size of a chat reply.

Asking for `extract` or `metadata` always makes the result JSON. To route this traffic through a proxy, see [Settings → Proxy Providers](/guide#settings-proxy-providers).

**Background scrapes.** A crawl inside a chat turn stops after 25 pages or 60 seconds by default. For more than that, an agent passes `background: true` to `web_scrape`, and the crawl becomes a job that keeps running after the turn ends. The agent gets the job's number straight away. Each page is written to its workspace as it is read, under `scrapes/JOB/`, numbered in the order the crawl read them. When the job ends, a file named `combined` in the same folder holds every page, as Markdown, text or JSON Lines. The chat that started the job then gets a message saying how it went, and the agent replies to it, so a finished job costs one more model call. `maxMinutes` sets how long the job may run. An agent's job is capped at 500 pages and 60 minutes unless you change the limits in [Settings → Web Scraping](/guide#settings-web-scraping). At most two jobs run at once by default (also set in [Settings → Web Scraping](/guide#settings-web-scraping)), and the rest wait their turn. A job can also name a DataImpulse plan to go out through, with `proxy: {"provider": "dataimpulse", "plan": "mobile"}`, when you or a binding's owner asks for it; see [Scrapes](/guide#scrapes).

A job can be paused and resumed. Pausing lets the pages being fetched finish and keeps the job's place, and resuming continues from the pages it already has, without reading any of them again. A job that was running when JClaw stopped continues the same way on its own once JClaw is back. After a job has been interrupted three times, it waits for you to resume it, so a job that brings JClaw down cannot keep doing so. The time limit counts only time spent running, not time paused or while JClaw was down.

### Jev mode

The `browser` tool drives a headless Chromium for pages that need JavaScript, and by default the agent's own model steers it one selector at a time. If this machine does not have the browser yet, the first call downloads it and the chat shows the progress under that reply; [Settings → Browser](/guide#settings-browser) can download it ahead of time. When [Settings → Browser](/guide#settings-browser) selects Jev and a TypeSafe key is set in [Settings → Decision Providers](/guide#settings-decision-providers), the tool changes shape. It offers only two actions:

- **`run`** with a `url` and a `goal`, both required. JClaw opens the URL through the same checks as `navigate`, then Jev works through the goal: clicking, typing, choosing from dropdowns, scrolling and waiting, one decision at a time. Jev can act only on what it saw on the page. Nothing it answers becomes a selector or a script, and JClaw checks every action against the current page just before it happens.
- **`close`**, as before.

The other actions (`navigate`, `click`, `fill`, `getText`, `screenshot`, `evaluate`) are hidden while Jev is selected, and calling one returns an error listing `run` and `close`.

Jev follows explicit instructions best, so the tool asks the agent for a step-by-step goal that names the controls: fill the fields, submit the search, set the filters, then open the result. "Use the destination search: type Lisbon, submit it, set the category to Design, tick Free cancellation, then open Casa Flora" works where "Find Design stays in Lisbon" can leave the search unsubmitted. The calling agent's own model writes the text, from the goal, so the goal should carry every value to enter.

The model answers with `{"text": "…"}`, at most 2,000 characters. Reasoning before that object, or a code fence around it, is ignored. Anything after it, a key other than `text`, or an empty value types nothing and ends the run with an error. When the goal gives no value for a field, the model answers `{"text": null}`, and the run ends with an error saying so; put the value in the goal and run again.

A run ends as **done** or **blocked**. The result gives the final page's title and address, each action taken in order, and the text visible at the end. Done means Jev judged the goal met, not that anything verified it, and the result says so, so the agent compares the final page with the goal before reporting success. If the final page had more than 250 controls, the result says how many Jev was not shown.

A click or text entry whose target changed or became covered just before it ran is refused without sending any input. The refusal goes into the run's history, so Jev sees it among its recent actions and looks again.

A run stops as blocked, with the reason, after:

- 60 actions or 120 decisions;
- three steps in a row that were refused or changed nothing on the page, naming the control that was refused (waits do not count toward this);
- five decisions in a row made on a page that moved before they could run, such as a page whose content keeps changing;
- five minutes;
- **Stop** pressed in the chat, or the task or subagent run being cancelled. The run ends at its next step, and the result lists the actions already taken.

Each call into the browser has 30 seconds. A page that stops responding for longer, for example because a script is stuck in a loop, ends the run with an error, and JClaw closes that agent's browser session so the next call starts fresh. If Jev cannot be reached, or answers with something invalid, the run stops without taking that step and says why. A Jev request that times out, fails to connect or is rate-limited is retried twice first. While JEV's circuit breaker in [Settings → Decision Providers](/guide#settings-decision-providers) is open or isolated, nothing is sent and the run ends with an error naming the breaker.

Jev never sees or fills password fields, so logins do not work in Jev mode: switch to Playwright for a site that needs one. Shadow DOM, frames, file uploads and pop-up windows are not supported either.

### Browser network checks

The `browser` tool's Chromium runs behind a proxy inside JClaw, and JClaw puts every TCP connection that Chromium opens through the SSRF guard before it is made. The guard refuses loopback, link-local (including the cloud metadata address) and private-network addresses. Because the check sits below the page rather than in it, it covers the pages the browser loads, their resources and redirects, pop-up windows and new tabs, WebSockets, whatever a worker or a shared worker opens, and requests from cross-site frames. Nothing on the page can reach around a check that is not on the page. WebRTC is UDP, which the proxy cannot carry, so the browser is started with WebRTC's non-proxied UDP switched off. A page can still create a peer connection, and a call will simply never connect: nothing reaches an address (on the internet, on your network, or on this machine) without going through the check.

Pop-ups are closed as soon as they open, because the tool never reads them. A link that opens in a new tab is therefore not followed. The result of the action that opened the tab says so and gives the tab's address, which the agent can `navigate` to (or `run`, in Jev mode). A blank tab, a tab at an address that is not http(s) such as `blob:`, and a tab whose address the guard refused are reported without one. Results also name the hosts of any requests the page made that the guard refused since the previous result. An action that opens a tab can take up to 5 seconds longer while the tool waits for the tab to load, and a tab slower than that is reported on a later result instead.

The browser's own event-log lines name hosts only, never a full address. A browser session logs at most 20 refusal lines and 10 closed-tab lines, then one line for each saying that later ones are not logged. For requests the page makes, JClaw logs a host as a warning the first time a request to it is refused as a blocked address, and as info the first time one is refused for another reason, such as the host not resolving. JClaw logs a closed tab once per host; all blank tabs share one of the 10 lines, and all refused tabs another. A URL passed to `navigate` or `run` that the guard refuses is reported only in the result.

Service workers are kept from running, since a worker's own requests would bypass the page-level URL check the tool applies on top of the proxy.

Every host is pinned to the address that was checked, not just the one in the URL passed to `navigate` or `run`. The guard looks the host up, checks what it got, and the connection is then made to that address, so a name that changes where it points between the check and the connection cannot move it. That covers resources, redirect targets, clicked links, and everything a Jev run reaches.

## MCP Servers

The Model Context Protocol (MCP) is an open standard that lets external programs expose tools to LLM apps such as JClaw. Examples: a server that wraps your team's Jira instance, one that talks to Postgres, one that drives a browser. An MCP server's tools are managed on the [MCP Servers](/mcp-servers) page, not the Tools page, which lists only JClaw's first-party tools.

The [MCP Servers](/mcp-servers) page is where you register and configure those servers. Once registered, an MCP server's tools become available to any agent that has the server switched on in its config.

### Two transport flavors

When you click **Add server**, you pick one:

- **STDIO**: JClaw launches the server as a local subprocess and talks to it over stdin/stdout. Best for servers distributed as command-line tools (npm packages, Python scripts).
- **HTTP (Streamable)**: JClaw connects to a running server over HTTP using MCP's streamable-HTTP transport. Best for hosted servers, or anything you would rather run independently.

### STDIO configuration

| Field                     | What to fill in                                                                    |
|---------------------------|------------------------------------------------------------------------------------|
| **Name**                  | Anything memorable; this is the label across the UI.                                |
| **Command**               | Executable path. Example: `npx`.                                                    |
| **Arguments (one per line)** | One argument per line. Example: `-y` then `@modelcontextprotocol/server-postgres`. |
| **Environment variables** | Key/value pairs added to the subprocess environment (for API keys, DB URLs, etc.).  |
| **Files in JClaw's own folders it may read (one per line)** | Only for a server that needs a file JClaw keeps to itself, such as a service account's key file in `certs/`. Give each file's full path. |
| **May open apps, files and links on a Mac** | Only for a server that must open an app, a file or a link, such as one that starts apps or opens a sign-in page in your browser. Trust it as you would a server that runs without the fence (below). |
| **Run without the fence** | Only for a program that cannot run in a sandbox, such as chrome-devtools, whose Chrome needs its own, or one that needs what the fence keeps from it (below). |

Every STDIO server runs behind the same fence as the Main Agent's commands: it can use the network, your home folder and the rest of your computer, but it cannot read JClaw's own folders (`data/`, `certs/`, `logs/` and the files kept from skill updates) or change JClaw's program files. If a server needs a file from one of those folders, list it under **Files in JClaw's own folders it may read**; it can then read that file, never change it. JClaw refuses a path outside those folders, since the server can read it already, and it always refuses `certs/.env`, which holds the key every stored credential is encrypted under. **Run without the fence** starts the server with nothing hidden. On a Mac, chrome-devtools needs it, because Chrome cannot start its own sandbox inside another one. On Linux the fence also hides your `/run/user` folder, so a STDIO server cannot reach your session bus, your keyring (Secret Service), `gpg-agent`, or rootless Podman. It also hides your X display's sockets in `/tmp/.X11-unix` and its key, the cookie in `~/.Xauthority` or in the file JClaw's own `XAUTHORITY` names. So on a display that asks for the key, a STDIO server that opens windows on your screen, such as a browser that shows its window, needs **Run without the fence**. On Debian, Ubuntu and Fedora an X session lets in every program you run, key or no key, so there such a server still reaches your display. When JClaw runs as root, it hides all of `/run`, Docker's `/run/docker.sock` included, so a server started with `docker run -i` does not start. On a Mac a STDIO server cannot open an app, a file or a link the way `open` does, cannot send an Apple Event to another app, and cannot reach a tmux or screen session started outside the fence in its usual folder. For a server that only needs to open an app, a file or a link, turn on **May open apps, files and links on a Mac**. Trust such a server as much as one that runs without the fence. An app it opens runs outside the fence, and the server can write a program of its own in your home folder and open it, so that program can read JClaw's own folders. If the server's tools open whatever app or file they are given, the Main Agent can do the same through them. What the switch keeps is narrower: the server's own process stays behind the fence, so the Main Agent cannot use the server's other tools to read JClaw's own folders, and the Main Agent's commands cannot reach a tmux session the server starts. On Linux this switch changes nothing. Turn on **Run without the fence** only for a server that cannot run in a sandbox, or that needs something else the fence keeps from it, such as a tmux or screen session started outside or, on Linux, your X display, if you trust it. Such a server can read and change everything your user account can, JClaw's own folders included, and the Main Agent can use its tools to do the same: chrome-devtools, for example, can open `certs/.env` as a `file://` page and read it, upload it to a website, or save a file into `data/`. The fence also cannot hold back a server that controls your screen, even one that runs behind it. computer-use and peekaboo, for example, take screenshots, read windows, click and type in the apps already open on your Mac, and those apps run outside the fence. Once macOS lets such a server control the screen, the Main Agent can use it to read anything those apps can show, JClaw's own folders included. Only you can set any of these: the Main Agent cannot. While a server may read such files, may open apps or runs without the fence, only you can change its command, arguments, environment or transport. Where the fence cannot start on your computer, a STDIO server does not start, and its error on this page says why.

### HTTP configuration

| Field          | What to fill in                                                                   |
|----------------|-----------------------------------------------------------------------------------|
| **Name**       | Memorable label.                                                                  |
| **Endpoint URL** | Full URL to the server's MCP endpoint.                                          |
| **Headers**    | Auth headers, etc. Common keys: `Authorization`, `X-Api-Key`.                     |

Once saved, a header value and an environment variable whose name marks it as a secret (one ending in `KEY`, `KEYS` or `TOKEN`, or containing `SECRET` or `PASSWORD`, such as `GITHUB_TOKEN`) show as `••••••••` with a pencil, like every saved secret. Leaving one untouched keeps it when you save; the pencil takes a whole new value. Renaming a saved secret means entering its value again. So does changing the server's URL to another host, port or scheme (`http` or `https`): the save is refused and names the header until you enter each saved header again, so a saved secret is never sent to an address you did not enter it for.

A server can also answer by sending JClaw on to another address, which is called a redirect. JClaw follows it. When the new address has another host, port or scheme, JClaw leaves the saved headers out, for the same reason. If that address then refuses the request with a 401 or 403, the connection fails, and the error names the redirect and the address. You see the error when you use **Test connection**, and when you hover over the server's status. To fix it, change the **Endpoint URL** to the new address and enter the headers again. After any other answer JClaw carries on as usual, and records one warning for each connection in [Logs](/logs) under category `MCP_CONNECT`, so you can see that the headers were left out.

### Testing a server

Each row has a **Test connection** button, and so does a server's edit form. Save a new server first, then test it. JClaw connects, lists the server's tools, and reports back, including which MCP protocol version it connected with and whether the server offers MCP v2. A successful test means the server is reachable and speaks MCP; if it fails, the error message is shown inline so you can fix the config. The test uses a connection of its own and leaves the live one alone.

A successful test does not guarantee a server's tools will work end to end. You still need to attach it to an agent and try one.

### Protocol versions

MCP has two generations of protocol. JClaw calls them **MCP v1** and **MCP v2**. MCP v1 opens every connection with a handshake. MCP v2 drops the handshake. JClaw speaks both. The MCP specification itself names each version by its release date, not by a number: MCP v2 is the 2026-07-28 version, and MCP v1 covers every version before it. The generation a server last connected with shows in the **Version** column as `v1` or `v2`, in different colors. Hover over it to see the exact version. A server that has never connected shows a dash. The server's edit form has a **Protocol** setting:

- **Automatic** (the default) asks the server on every connect whether it speaks MCP v2, and uses it if so. A server that does not is connected with MCP v1, at the cost of one extra round trip.
- **Handshake** always connects with MCP v1 and never asks.

If a server that offered MCP v2 then fails on it while MCP v1 still works, JClaw moves it to Handshake by itself, logs a warning, and sends an [alert](/guide#settings-alerts). The form shows when and why until you change the setting; setting it back to Automatic tries MCP v2 again. A tool call the server refused when that happened fails with a message saying so, and is not retried for you. Use Handshake yourself for a server that answers on MCP v2 without an error but answers wrongly, which JClaw cannot detect.

### Binding a server to an agent

Same flow as tools: open [Agents](/agents), open the agent, scroll to **MCP Servers**, turn on its switch. The agent now sees that server's tools the next time it generates.

### Enabling and disabling

Each server has an **enabled** toggle. A disabled server keeps its config saved, but agents cannot use its tools. This is convenient when you want to temporarily silence a noisy server without losing how you set it up.

### Resources

Some MCP servers also publish **resources**: documents an agent can read, such as the list of parameters one of the server's actions takes. When a server offers resources, the agent sees them, and the server's resource templates, next to the server's actions, and can read one through the server. JClaw shows at most 50 resources and 50 templates, and cuts a read that is longer than 64,000 characters.

Reading a resource needs the same permissions as calling one of the server's tools. The agent must have the server switched on under **MCP Servers**. A subagent can read only from the servers it was given when it started. On a server with no tools, having the server switched on is enough to read its resources. A server marked as needing approval asks you before each read, as it does before a tool call. Each read is recorded in [Logs](/logs) under category `MCP_TOOL_INVOKE`, like a tool call.

### Views

Some MCP tools come with a **view**: a small page, such as a table or a chart, that shows the tool's result. JClaw tells every server that it can show views. In web chat, a call to such a tool shows its text result as usual, and its view at the bottom of the tool calls card. The view stays when the card is collapsed and when you reload the conversation. While it loads, the chat shows `Loading view…`. A view out of sight loads when you scroll to it. The chat shows `The view could not be loaded.`, and the text result stays, if the server is not connected, if the view does not start within 20 seconds of its page arriving, or if it has not started a minute after it came into view.

A view can do three things, and each only right after you click in that view:

- **Run a tool on its own server**, such as a button that loads more results. JClaw runs the tool for the view as the conversation's agent, so the agent must have the server switched on under **MCP Servers**, and the view gets the result. A view runs one tool call at a time. It can run any tool of its server except one the server marks as for the agent only. A tool the server marks nothing on is open to both. Nothing runs on a server marked as needing approval, because a view cannot ask you to approve a call, and nothing runs outside web chat. The agent is not told about the call. JClaw records each call that reaches the agent's permission check in [Logs](/logs) under category `MCP_TOOL_INVOKE`, like the agent's own calls, with `from its view` after the agent's name. A call turned away before that check is not recorded: one to a server that is not connected or needs approval, one to a tool marked for the agent only, or one from a conversation that is not web chat.
- **Put a message in the message box.** The text waits there for you to read, change and send; a view never sends a message. If you have already typed something, the view's text goes below it, after one blank line.
- **Open a link** in a new browser tab. Only `http` and `https` links open.

A click elsewhere on the page, in another view, or a key you press in the message box does not count. A request that does not come right after a click in that view is refused, and the view is told `This view can act only right after a click in it.` A tool call that comes while the view's last one is still running is refused with `This view is still running its last tool call.` So a view cannot run tools over and over on its own. A view cannot change what the agent knows. It runs in its own locked-down frame, so it cannot read the chat page, your login or anything JClaw stores, and it cannot use your login to call JClaw. It can load files only from the sites its server names. A view's page opens only inside the chat, never in a tab of its own.

Views have limits worth knowing:

- A view from a server on another machine cannot reach your computer or your local network by an address that plainly names them, such as `localhost`, `192.168.1.10` or `nas.local`. JClaw judges an address by how it is written and does not look names up, so a public name that leads into your network is not caught. Only a server running on your own computer or network can give its view that reach on purpose.
- A view can still send its own frame to another address. JClaw closes the view when it notices, and the chat shows `The view could not be loaded.` in its place, but it cannot stop that first request.
- The agent never sees a server's view pages among its resources and cannot read one. It cannot call a tool that the server marks as for its view only, though it may still see that tool's name.
- Views need a browser that sends Fetch Metadata headers: current Chrome, Edge and Firefox, or Safari 16.4 or later. In an older browser every view shows `The view could not be loaded.`

Views show in web chat only, so a tool that comes with a view is offered only to the agent's own turns in web chat. On Telegram, Slack, WhatsApp, voice and Apps, in a task and in a subagent, the agent does not see the tool, and a call to it is refused as an unknown action. Many such tools exist only to draw their view, and there they would return data that nothing shows.

Some servers' view tools also return useful data, such as n8n-mcp's workflow tools. For a server like that, open its edit form on the [MCP Servers](/mcp-servers) page and turn on **Offer view tools on every channel**. Its view tools are then offered everywhere. Outside web chat the agent gets their result as text, as described below, and no view is drawn. A server you add starts with the setting off. A server that already existed when JClaw gained views starts with it on, so no channel lost a tool; turn it off for a server whose view tools are only for showing.

If a tool returns its result only in the form a view reads, with no text, the agent gets that result as JSON text instead, on every channel. A tool that comes with a view often sends only a short placeholder as text; SerpAPI sends `[Rendered Prefab UI]`. When a view tool's text is 500 characters or less, the agent also gets the data the view draws, as JSON after the text, up to 16,000 characters. A longer result is cut there, with a note saying how much was shown. A tool whose text is longer, or is that same data, gets nothing added.

### Questions from a server

Some MCP servers stop partway through a tool call to ask a person something, such as which account to use. In web chat, JClaw puts the question to you, on any turn of a web conversation: a message you sent, a message that waited in the queue, or the agent picking up again after a subagent it waited for with `subagent_yield`. A message sent through the API gets no form while the API call waits for its reply, so the call never waits on you: the agent gets the question instead, as described below. If the conversation was busy, the API call returns at once and the message waits in the queue; when it runs, it can show a form like any queued message. A form appears above the message box with the heading `Question from` and the server's name, the server's message, and the fields it asks for. The message is shown as plain text, so a link in it cannot be clicked. A field the server gives a value for starts with that value. Check and change the values, then choose:

- **Submit** sends your answers to the server, and the tool call goes on. JClaw first checks each field, for example a required field left empty, a number out of range or an email address that is not one, and shows what to fix under that field until you change it. The agent gets what the tool returns after your answer.
- **Decline** tells the server you will not answer.
- **Cancel** tells the server you closed the question without choosing.

A server can ask more than one question in one tool call. JClaw shows them one after another and sends all the answers together. You have 5 minutes for all the questions of one tool call, counted from the first; the form shows the time. When the time runs out, JClaw cancels the request, and a later question in the same call is cancelled without being shown. After **Submit**, **Decline**, **Cancel** or no answer, the tool's result ends with a line from JClaw saying what happened, so the agent does not ask again. After **Submit**, that line lists the fields that were sent, by the names the server gave them rather than the labels on the form, but never what they held. So the agent knows you answered, and doesn't take your answers for the server's own defaults.

Pressing **Stop** cancels the request at once. Closing or reloading the page does not: the turn keeps running, and the form shows again when you open the conversation. If the conversation is also open in another tab, that tab shows the same form, and you can answer it there; reloading that other tab shows the form again.

The agent never sees what you enter, only what the tool returns. JClaw records each question and what you did in [Logs](/logs) under category `MCP_ELICITATION`. The values you enter are never recorded.

JClaw asks you only in web chat, in the agent's own tool calls. On Telegram, Slack, WhatsApp, voice and Apps, in a message sent through the API, in a task and in a subagent, JClaw does not tell the server it can ask, so the server answers as it would anywhere. If a server asks anyway, JClaw sends it nothing back, and the agent gets the question instead: the server's message and each field's name, type and whether it is required. The agent can then fill the values in and call the tool again, ask you in chat, or use another tool. The same happens in web chat when JClaw cannot show a question: one that asks you to open a link, or a form with a field that is not text, a number, yes or no, or a choice. If any question in a call cannot be shown, none is shown, and the agent gets them all. A question asked while the agent reads a resource goes to the agent too, and so does one asked during a tool call a view makes; the view gets the question as text. A server that asks a question while JClaw lists its resources gets no answer, and the agent sees the server's actions without its resources.

A server that speaks MCP v1 (see [Protocol versions](#skills-tools-mcp-protocol-versions)) cannot ask you anything: JClaw answers its question with `Method not found`.

### When a server stops answering

Two independent guards keep a misbehaving server from taking a whole turn down with it:

- **The connection watchdog** reacts to a transport that died. JClaw reconnects a STDIO process that exits, or an HTTP server that closes the connection, with a backoff, and the server's row shows the disconnect and the last error.
- **The circuit breaker** reacts to a server that is still connected but not answering, the case the watchdog cannot see. Every tool call has a 30 s timeout; only the connection handshake, which has to wait for a cold server to install and start, gets two minutes. Three timeouts (or other server-side failures) in a row, or half of the last ten calls, open the server's breaker; for the next 30 s every call to it fails in microseconds with an error the agent can read, `MCP server 'name' is failing fast: too many recent tool-call failures`, instead of costing another 30 s each. Two probe calls then decide whether it closes again. Each server has its own breaker, so one hung server never slows a healthy one.

A resource read counts the same as a tool call: it has the same 30 s timeout and counts toward the same breaker. Listing a server's resources does not count. If the list fails, or the breaker is open, the agent still gets the server's actions, with a note that the resources could not be listed.

A tool that runs and reports its own error (a file that does not exist, a query that fails) does not count against the breaker: the server answered, and that is tool-level semantics. A successful reconnect clears a breaker that opened on its own, since the dead client's failures say nothing about the fresh one.

An MCP tool error names the server and says which of three things failed: the connection (the server never answered; its row on this page shows the connection state), the protocol (it answered with a JSON-RPC error, broke the contract, or timed out; its own log is the place to look), or the tool itself (it ran and rejected the arguments). Like the built-in tools' errors, each comes as what broke, what to check, and how to retry.

Once a server has been called, a bolt in the **Actions** column of its row on the [MCP Servers](/mcp-servers) page shows its breaker's state: grey while it serves, amber while it probes, red when open. A breaker that is not serving opens a row beneath its server by itself; click the bolt to open a serving one, where you can **Isolate** it by hand. That is useful to take a flaky server out of an agent's reach for a cooldown without disabling it. An isolated server's tool calls fail with `isolated by the operator`, so neither the agent nor the log reads your decision as the server having broken, and a reconnect does not undo it. **Restore** lifts it early, there or from the [Dashboard](/)'s **Circuit Breakers** panel, which lists every breaker that is not serving.

With [Alerts](/guide#settings-alerts) on, JClaw sends you a message when a server's breaker opens and again when it recovers; isolating one yourself sends nothing.

:::gotcha STDIO servers run with your user's permissions
A STDIO server is just a subprocess. It runs as your user, behind the Main Agent's fence unless you turn on **Run without the fence**. JClaw leaves its own secret variables out of the server's environment. Register only servers you trust to run code on your behalf, the same care you would take installing a CLI from npm. For the same reason, only you and the `main` agent can add a STDIO server or change its command, arguments or environment; any other agent calling the API is refused. Once a server may read files in JClaw's own folders, may open apps or runs without the fence, only you can change those.
:::

:::tip Start with the official servers
The MCP project's GitHub org publishes a growing list of well-tested servers (filesystem, git, postgres, sqlite, fetch, time). Start there before reaching for community servers; they will surface most of the productive workflows with the least setup overhead.
:::

---

## Where to go next

You have covered the full layered model: base chat, the agents behind it, where conversations live, three flavors of "outside-the-turn" work, and three ways to extend what agents can do. Later sections cover operating the platform:

- [Settings](/guide#settings): the platform control panel where API keys and per-feature knobs live.
- [Logs & Dashboard](/guide#logs-and-dashboard): operator visibility into what JClaw is doing.