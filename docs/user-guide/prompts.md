# Prompts

The [Prompts](/prompts) page keeps the messages you send often, so you do not type them again. You save a prompt once, then load it into [Chat](/chat) and change it before you send it.

All your agents share one library.

## Use a saved prompt {#use}

1. Open [Prompts](/prompts) and find the card. Use the category buttons, or search in titles, text and tags.
2. Press **Run**. Chat opens with the text in the message box.
3. Change the text if you want, then send it.

**Run** never sends anything by itself. The prompt goes to the agent that is picked in Chat. To copy the text instead, press the copy button on the card.

### Without leaving Chat {#from-chat}

Type `/prompt` and a space, then part of a title or tag. Pick a prompt from the list, and its text goes into the message box.

On Telegram and WhatsApp, `/prompt` sends you the text to copy. On Slack, type `!prompt`. There it answers only the owner of the connection. See [Who can use each command](/guide#slash-commands-who-can-use).

## Create a prompt {#create}

1. Press **New prompt**.
2. Say in a sentence what the prompt is for, and press **Generate**. A model writes the title, category, text and tags.
3. Change what you like, then press **Create**.

| Field | What it is |
|---|---|
| **Title** | The name on the card. |
| **Category** | One of **Coding**, **Writing**, **Analysis**, **Creative**, **Business** or **Custom**. You cannot add categories. |
| **Prompt text** | The text that goes into the message box. |
| **Tags** | Your own labels, with commas between them. Optional. |

**Generate** uses the model of the Main Agent. If it says "Prompt generation is unavailable", set up a provider in [LLM Providers](/guide#settings-providers-llm-providers). To add prompts without a model, use **Import**.

## Change or delete a prompt {#change-or-delete}

Press the pencil on a card to change it, then **Save**. Press the trash button to delete it. JClaw asks first, and you cannot undo it.

If you delete every prompt, JClaw adds its sample prompts again at the next start.

## Move prompts to another JClaw {#import-and-export}

**Export** saves the whole library in one file, `jclaw-prompts.json`. **Import** reads such a file, or a JSON list that you wrote yourself. Each prompt in it needs a `title` and a `content`. JClaw then asks what to do:

| Choice | What happens |
|---|---|
| **Merge** | Adds the prompts to your library. |
| **Replace all** | Deletes your library, then adds the prompts. |

:::gotcha Replace all cannot be undone
Press **Export** first if you may want your old prompts back.
:::

## Who can see and change prompts {#access}

An agent with the `jclaw_api` tool can read every prompt, so do not save passwords or other secrets in one. Only you and the Main Agent can create, change or delete prompts. See [What jclaw_api lets each agent do](/guide#agents-jclaw-api-permissions).
