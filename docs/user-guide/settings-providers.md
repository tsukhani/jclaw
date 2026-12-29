# Settings: Providers

A provider is a service or a server that JClaw calls. This group of the [Settings](/settings) page sets up the models your agents need, and the search and proxy services they can use.

## LLM Providers {#llm-providers}

An LLM provider runs the models that answer your chats. With none set up, no agent can reply.

A new install starts with these cards:

| Group | Providers | What you need |
|---|---|---|
| **Remote** | **Ollama Cloud**, **OpenRouter**, **TogetherAI** | An API key from the provider. It bills your account. |
| **Local** | **Ollama Local**, **LM Studio**, **vLLM**, **llama.cpp** | The server running on your own hardware. No key, unless you set one on the server. |

To use a card:

1. For a remote provider, paste your **apiKey**. JClaw encrypts it and never shows it again.
2. For a local one, check that **baseUrl** is your server's address.
3. Press the refresh icon in the **models** row to discover the provider's models.
4. Select the models you want and press **Add Selected**.
5. Choose a model for each agent on the [Agents](/agents) page.

Everything an agent works with goes to the provider of its model: your messages, files, memories, and tool results.

:::gotcha Switching a provider off does not stop it
The switch on a card hides the provider when you pick a model, and the Model Router skips it. Agents and chats that already use it keep sending to it. Move them to another model first.
:::

## Add or delete a provider {#add-a-provider}

Press **Add provider** and fill in the form:

| Field | What to enter |
|---|---|
| **name** | Lowercase letters, digits, and hyphens. You cannot change it later. |
| **displayName** | Optional. The name to show instead. |
| **type** | **OpenAI-compatible** fits most providers. The others are **Anthropic-compatible** and **Ollama**. |
| **baseUrl** | The address of the provider's API. |
| **local** | Tick it only for a server you host yourself. |
| **apiKey** | You can add it later. A remote provider stays inactive until it has one. |

Press **Save**, then add models on the new card.

To delete a provider you added, press the trash icon on its card. Its key and models go with it, and you cannot undo this. JClaw refuses while an agent, a task, or a setting still uses the provider, and lists each one. You cannot delete the cards that JClaw came with.

:::gotcha What local means
[Memory](/guide#settings-security) embeddings and reranking use only providers marked **local**, and send them the full text of your memories. If you mark someone else's server as local, your memories can go there.
:::

## Set up a model {#models}

Press the gear icon in the **models** row to see, edit, or delete a provider's models. Check these fields:

| Field | What it does |
|---|---|
| **Context Window** | How many tokens (pieces of words) the model can read at once. 0 means unknown. Enter the provider's number, because JClaw uses it to shorten long chats in time. |
| **Max Tokens** | The longest answer to ask for. 0 leaves it to the provider. |
| **Input $/M tokens**, **Output $/M tokens** | Prices, for the cost figures on the Dashboard. |
| **Levels** | How hard the model can think, lowest first, such as `low, high, max`. Blank means low, medium, high. |

When you discover models, a badge such as **vision?** is a guess from the model's name. A model marked **no tools** cannot use an agent's tools or skills.

## Tell JClaw how you pay {#billing}

These rows change the cost figures on the [Dashboard](/guide#logs-and-dashboard), not your bill.

| Setting | What it does |
|---|---|
| **paymentModality** | **PER_TOKEN** estimates cost from each model's prices. **SUBSCRIPTION** counts a monthly fee instead. For the providers JClaw came with, this is fixed. |
| **subscriptionMonthlyUsd** | Your monthly fee in US dollars. |
| **subscriptionStartedAt** | The day the subscription began. No fee counts from before it. |

The **Ollama Cloud** card also shows how much of your plan you have used.

### Keep prices current {#model-prices}

**Auto-update model prices nightly** is off by default. When it is on, JClaw reads prices each night from the providers and from public lists. **Refresh now** does it at once. It keeps any price you entered yourself. It also removes a model that its provider has not listed for three nights, unless something still uses the model.

## Primary provider

Memory embeddings use the **Primary Provider** when you have not chosen one for them. If you pin none, JClaw takes the first configured provider in alphabetical order.

Agents never fall back to it. Give each agent its own fallback on the [Agents](/agents) page.

## When a provider misbehaves

JClaw handles a failing provider in this order:

1. **It tries again**, up to three times. It does not repeat a request that the provider rejected, such as a wrong key or an empty balance. If the provider asks JClaw to slow down, it waits up to 60 seconds first.
2. **It pauses the provider.** Three failures in a row, or half of the last ten calls, open the provider's *circuit breaker*. Calls then fail at once for 60 seconds, before JClaw tests the provider again.
3. **It uses the agent's fallback**, if the agent has one. Without a fallback, the reply ends with an error.

Once part of an answer is on your screen, another provider cannot take over. A failure after that ends the reply.

| What you see | What to do |
|---|---|
| **provider not configured** on the Agents page | Add the provider's API key. |
| The card's **circuit breaker** is open | Wait, or press **Restore** to try again now. |
| A reply never starts | Wait, or stop it. A local model can take minutes to load. JClaw gives up after 10 minutes. |
| A reply stops halfway | JClaw ends it after 5 minutes of silence. Send your message again. |

Change these limits under **Circuit breaker tuning**.

## Decision Providers

A decision provider picks one of the options it is given, and never answers a chat. It is optional. Two features use one: the [Model Router](/guide#settings-agents-model-router)'s classifier, which sorts prompts by task, and the Jev browser engine.

| Provider | Where it runs | What leaves this machine |
|---|---|---|
| **JEV (TypeSafe AI)** | TypeSafe AI | The first 4000 characters of each prompt the router sorts. With the Jev browser engine, also each page's content with its form values, your goal, and the text typed so far. |
| **Laya** | Your own server | Nothing, if the server runs on this machine. |
| **Ollama** | Your own Ollama server | Nothing, if the server runs on this machine and the model is not a [cloud model](/guide#settings-providers-ollama-cloud). |
| **Baseten** | Baseten | The first 4000 characters of each prompt the router sorts. |

TypeSafe AI may record or keep what it is sent. JClaw does not send it hidden password fields.

JEV and Baseten need an API key, which you enter on their card. If a decision provider fails or asks for payment, the router uses its free keyword rules. A Jev browser run ends with an error.

## Laya

Laya is a free decision model that you run yourself:

1. Install it with `pip install "laya[serve]"`.
2. Start it with `laya-serve`. JClaw does not start it for you.
3. Check that the card shows **reachable**. The address is `http://localhost:8000` unless you change it.
4. Choose a Laya model as the classifier in [Model Router](/guide#settings-agents-model-router).

If you started the server with a key, enter it in **apiKey (optional)**. JClaw sends the key to the address on the card, so remove it before you change that address. Over `http://`, the key and your prompts are not encrypted.

### Laya's limits {#laya-limits}

- **Open to your network.** By default, `laya-serve` accepts calls from other machines, with no key. To prevent that, set `LAYA_HOST` and `LAYA_API_KEY` before you start it.
- **Short reading limit.** `english` reads 512 tokens per question. `multilingual` and `typed-decisions` read 1,024. Laya cuts longer text without an error, and the route then says how much it read.
- **Accuracy.** In a test of 40 written prompts, `english` was right on 33, the same as the free keyword rules. `typed-decisions` was right on 31, and `multilingual` on 23. Laya can report high confidence when it is wrong.
- **Language.** `english` works for English only.
- **Memory.** Each loaded model takes about 2 to 3 GB, and the server keeps two loaded. Set `LAYA_MODELS` to the ones you use.
- **Slow first answer.** A model that is not loaded yet can miss the router's time limit. The keyword rules then decide.

## Ollama

This card is for decision models on your own Ollama server, such as `d1` and `tev1`. It uses the address of **Ollama Local** unless you press **Change**.

Pull a model, for example with `ollama pull tev1`, then press **Refresh**. JClaw keeps the model you choose loaded in memory, so that it can answer in time.

### Ollama's cloud models {#ollama-cloud}

A model with *cloud* in its name, such as `clef:cloud`, does not run on your server. Your server passes each request on to ollama.com.

- **What leaves this machine:** the first 4000 characters of every prompt that the Model Router sorts. Ollama says it does not train on them.
- **Cost:** Ollama bills each request by its input. You need a paid plan or usage credits.
- **What you need:** Ollama 0.40.5 or later on your server, signed in to ollama.com. Then run `ollama pull clef:cloud` and press **Refresh**.

## Baseten

Baseten runs two decision models, `elephant-1` and `mammoth-1`. Enter your Baseten API key on the card, then choose a model in [Model Router](/guide#settings-agents-model-router).

### Baseten's data and billing {#baseten-data}

- **What leaves this machine:** the first 4000 characters of each prompt that the Model Router sorts, with two questions about it. Nothing else from the chat goes to Baseten.
- **What Baseten keeps:** Baseten states that it keeps none of this content and does not train on it. See [its security practices](https://www.baseten.co/security-practices/).
- **Cost:** Baseten bills your account for each request, by the tokens it reads and writes. See [its prices and limits](https://docs.baseten.co/inference/model-apis/pricing-and-limits).

## Search Providers

The `web_search` tool needs at least one search provider. All are off by default: **Ollama**, **Exa**, **Perplexity**, **Brave Search**, **Tavily**, and **Felo**.

1. Get an API key from the link on the provider's row.
2. Enter it and switch the provider on. The row shows **active**.
3. Drag the rows into the order you prefer.

JClaw sends each search to the first active provider. If that fails, the next one gets it. Prices differ, and some providers have a free tier.

For Perplexity, **recencyFilter** limits results to recent pages. The default is **month**.

## Proxy Providers

A proxy passes on your agents' web requests, so that websites see its address instead of yours. Only `web_fetch` and `web_scrape` use it. By default there is none.

| Choice | When to use it |
|---|---|
| **None** | Connect directly. |
| **DataImpulse** | You have a DataImpulse plan. Enter the plan's login and password, and select the plan. |
| **Manual** | Any other proxy, as `http://host:port` or `socks5://host:port`. |

Press **Save**, which also switches the proxy on, then press **Test connection**. The test uses a little of your plan's traffic.

### Proxy limits

- Enter the login in **username** and **password**, never in the address, which JClaw shows in full.
- JClaw uses a `socks5://` proxy without a login.
- An `http://` proxy must allow `CONNECT` to any port. The test does not check this, so pages can still fail after a good test.
- If you save a different host, JClaw clears the saved username and password.
- A hostile website may reach what the proxy's own network can reach. Choose a proxy outside your private network.
