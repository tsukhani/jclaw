# Skills

A skill is a set of written instructions that an agent reads when a task calls for it. Use one to teach agents a method, an output format, or how to work with a service. You manage them on the [Skills](/skills) page.

## How an agent uses a skill {#using-a-skill}

An agent always sees the name and description of each of its skills. It opens the full text only when it needs it, and for that it needs one of these tools:

| Tool | What it allows |
|---|---|
| `filesystem` | Reads skills, and also reads and writes files in the workspace. On by default. |
| `skill_read` | Reads the main file of the agent's own skills, and nothing else. Off by default. |

Use `skill_read` for an agent that must not write files, such as one that talks to customers. With neither tool, the agent works from the descriptions alone.

## Global skills and agent skills {#global-and-agent-skills}

The page has two columns:

- **Global Skills** is your library.
- **Agent Skills** lists each agent with its skills.

Each agent works with its own copy. If you change a skill in the library, an agent gets the change only when you update its copy.

## Get a skill {#get-a-skill}

| Way | What to do |
|---|---|
| **From a catalog** | Press **Browse catalog**, search, then press **Import**. |
| **From a file** | Press **Import zip**. It takes a skill exported from JClaw or built for Claude. |
| **Write your own** | Ask an agent. See the next section. |

Imported skills go to **Global Skills**. JClaw converts them to its own [format](/guide#skills-vault-format) and shows what it changed.

:::gotcha Read a skill before you use it
An imported skill holds instructions, and sometimes programs, that someone else wrote. JClaw checks its programs for malware only if you switch on a malware scanner in [Settings](/guide#settings-security).
:::

## Write a skill {#write-a-skill}

The Main Agent has a built-in skill, **skill-creator**, for this. You can give it to other agents too.

1. In [Chat](/chat), describe the skill you want.
2. The agent writes it into its own workspace. It is then in that agent's list on the Skills page.
3. If the skill needs a password or a key, add it in the [Secrets panel](/guide#skills-add-a-secret), never in the chat.
4. Try the skill, and ask the agent to correct it.
5. To share it with other agents, promote it.

Keep the main file, `SKILL.md`, under 20,000 characters. An agent forgets the part beyond that later in the conversation.

### Promote a skill to the library {#promote}

Drag the skill from the agent's column to **Global Skills**. The agent keeps its own copy and its secrets.

JClaw takes out the keys it finds, then sends the text to a model that removes personal details. That is the Main Agent's model, unless you choose another in Settings under **Skills Promotion**. If the model is missing or fails, JClaw saves the text as it is, so read the result before you share it.

If JClaw says that the agent **lacks the skill-creator capability**, give it the **skill-creator** skill first.

## Give a skill to an agent {#give-a-skill}

1. Drag the skill from **Global Skills** onto the agent.
2. If the skill shows **Needs values**, click that mark and fill in what it asks for.

A skill can add commands to the agent's shell allowlist. To see them, open the skill and look under **Commands**.

| Message | What to do |
|---|---|
| **missing tools** | Switch on the tools it names on the agent's page, then try again. |
| **malware detected** | A scanner knows a file in the skill as malware. Do not use the skill. |

If a scanner is off or does not answer, JClaw adds the skill without that check.

## View, rename or delete a skill {#view}

- **View**: point at the skill and press the eye. You can read its files, but not change them there. To change one, ask an agent.
- **Rename**: double-click the name in **Global Skills**.
- **Delete**: press the trash icon in **Global Skills**. JClaw does not ask first. The agents keep their own copies.

You cannot rename or delete the built-in skills **skill-creator**, **jclaw-api** and **task-creator** in the library.

## Update an agent's copy {#update}

When the library has a newer version, the agent's row shows an arrow and the version, such as **→ v1.2.0**. Click it.

The update replaces every file of the old copy, so changes the agent made to its copy are lost. Files that held your values, such as a filled-in `config.env`, are put back. JClaw also lists copies of them under **Kept files** in the Secrets panel, so you can move the values into Secrets.

If the new version needs more values, JClaw tells you before it replaces anything.

## Switch off or remove a skill {#remove}

To stop using a skill for a while, switch it off on the [Agents](/agents) page. That deletes nothing.

To remove it, press the trash icon on its row under the agent. If the skill holds secrets, settings, saved sign-ins or kept files, JClaw names them and asks first. If not, it is deleted at once.

:::gotcha Removing a skill deletes its secrets
You cannot get a deleted value back. The one exception is a secret that another skill of the same agent also uses. JClaw moves it to that skill.
:::

## Secrets

A secret is a password, a key or a site's sign-in cookies that a skill uses to reach a service. You enter it in the **Secrets** panel, which shows when you open a skill from an agent's column.

A secret belongs to one skill on one agent. Skills in the library have none.

A skill stays **Not runnable** until every value it needs is there, and the agent is not offered it. Values marked **Optional, not set** do not count.

### Add a secret {#add-a-secret}

1. Under **Agent Skills**, open the skill.
2. Press **Add** beside the name it asks for, or **Add secret** for another one.
3. Enter the **Value**.
4. Under **Hosts it may be sent to**, enter the service's address, such as `api.example.com`. Add the port if it is not 443.
5. Press **Save**.

:::gotcha Check the host yourself
The description and the example host come from the skill's own files, which the agent can change. JClaw sends the secret to every host you enter, so use only the real address of the service.
:::

You can narrow a host to one path, such as `api.example.com/v1/login`. The secret then goes only to that path.

**Replace** changes a value or its hosts. **Delete** removes the secret.

Values that are not secret, such as an address or a user name, go under **Settings** in the same panel. They are shown as they are, so never put a password there.

### Who can read a secret {#who-can-read-a-secret}

No page, agent or API call shows a stored value again, not even to you. JClaw stores it encrypted, and the key is in `certs/.env`, so keep that file private. Only you can add, replace or delete a secret.

An agent's command gets a stand-in, a text that starts with `jclaw-secret-`. When the command sends it to one of your hosts over HTTPS, JClaw puts the real value in its place. It refuses a request that carries the stand-in to any other host.

A command gets a secret when it names it, as in `$NAS_PASSWORD`, or when it uses that skill's folder. So another skill of the same agent can use the secret too, and so can the agent's subagents. Commands in the background get none.

### What secrets do not protect {#secret-limits}

- **What the agent does with it.** The agent cannot see the value, but it can do whatever the service allows with it.
- **Other connections.** Only HTTPS requests can carry a secret. SSH and database connections cannot.
- **A sign-in's session key.** When a skill signs in with a password, the key that the service returns reaches the agent as plain text. A renewed secret prevents this.
- **A changed copy.** If the service sends the value back in another spelling, JClaw does not recognize it.

As a second guard, JClaw masks stored values in what a tool returns, such as **[masked: NAS_PASSWORD]**. It does not mask values shorter than 8 characters.

Older skills may keep keys in a `credentials/` folder. The agent's file tools cannot open it, but its shell commands can. Move those keys into Secrets.

### Sign-ins and cookies {#sign-ins}

| Kind | Use it for | What to enter |
|---|---|---|
| **Renewed secret** | A service that returns a session key when the skill signs in | Tick **Renewed: JClaw takes its value from a sign-in answer**. Then say which request signs in, and where the key is in the answer. |
| **Cookie jar** | A site that keeps you signed in with cookies | Export the cookies from your browser as JSON, and paste them. Enter exact host names. |

The skill can suggest the sign-in details. Check them against the service before you save.

If a sign-in answer does not match what you entered, the command gets **JClaw withheld this response**. [Logs](/logs) says why. If a site answers as if you were signed out, export its cookies again and press **Replace**.

## The format of a skill {#vault-format}

You need this only if you write or check a skill by hand. JClaw calls it the vault format, because a skill holds no password or key. Its folder has:

- `SKILL.md`: the instructions, with the name and description at the top
- `tools/`: scripts, data, templates and images
- `references/`: longer texts, in Markdown only

`SKILL.md` lists what the skill needs in a block marked `secrets`, one line each, never with a value:

```secrets
NAS_PASSWORD=nas.example.com:5001   # The account's password
setting NAS_URL=https://nas.example.com:5001   # The address
```

A comment that starts with "Optional" marks a value that the skill can run without.

### When JClaw converts a skill {#conversion}

JClaw converts a skill when you import or promote it. It removes files that hold keys, replaces keys in other files with their names, and turns documents into Markdown without pictures. It keeps none of the values, so enter them in Secrets.

Press **Show details** to see every change. Lines with an amber warning sign are for you to fix, such as a script that still reads a removed file.

:::gotcha JClaw can miss a password
A password made of plain words looks like any other text. JClaw also does not look inside archives, databases, or text files over 2 MB. Check a skill yourself before you share it.
:::

A library skill marked **Old format** is not converted yet. Import it again, or promote an agent's copy.

## Export a skill to Claude {#export}

Point at the skill in **Global Skills** and press **Export for Claude**. For Claude Code, unzip the file into `~/.claude/skills/`. For the Claude app, upload the zip.

The zip leaves out the values in a `credentials/` folder. If Claude would refuse the skill, JClaw saves nothing and tells you why.

## Where to go next

- [Tools](/guide#tools): what an agent can do.
- [Agents](/guide#agents): switch skills and tools on and off.
