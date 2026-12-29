# Scrapes

A scrape reads a website: one page, then the pages it links to, as deep as you choose. An agent can read a few pages during a chat. For more pages, use a **background scrape**, which keeps going after the chat turn ends.

## Start a background scrape

- **From a chat**, ask an agent for a large scrape. A card in the chat shows the progress, and the agent replies when it ends.
- **From the [Scrapes](/scrapes) page**, press **New scrape**. Enter a starting address and pick the agent whose workspace gets the pages.

The form starts with the values from your Settings, and your changes apply to this scrape only:

| Option | What it does |
|---|---|
| **Pages**, **Links deep**, **Time limit** | How much to read. The limits in Settings hold for agents. You can go higher here. |
| **Crawl** | Stay on the same site, follow the site's `robots.txt`, add pages from its sitemap, and set a language. |
| **Output** | Markdown, plain text or JSON. |
| **Fields to extract** | Collect named values from every page with CSS selectors, such as `h1` or `.price`. The output is then JSON. |

If a value is wrong, the reason appears beside the field and no scrape starts.

## Follow a scrape

The page lists every background scrape, newest first, and updates by itself.

| State | What it means |
|---|---|
| Waiting | It waits for its turn. By default, two scrapes run at once. |
| Running | It is reading pages. |
| Paused | You stopped it for now. It keeps its place. |
| Interrupted | JClaw restarted three times while it ran. Press **Resume** to go on. |
| Finished | It ended and read at least one page. |
| Failed | It read no page, or the scrape itself failed. It shows the reason. |
| Stopped | You ended it early. |

If JClaw stops while a scrape runs, the scrape continues when JClaw is back.

## Pause, stop or delete a scrape

- **Pause** finishes the pages it is reading and starts no more.
- **Resume** continues from the pages it already has.
- **Stop** ends it for good. You keep the pages, but you cannot resume it.
- **Delete** removes the scrape, its pages and its folder. You cannot undo this.

## Read the results

Open a scrape to see every page it tried, and whether the page was read or blocked. Select a page to read its text.

The viewer loads nothing from the website, so the site cannot see that you are reading. Images appear as links.

**Download all pages** gives you one file with everything. The same file is in the agent's workspace, in the `scrapes/` folder, next to one file for each page.

## Use a proxy

A proxy hides your own address from the website. Set one up in [Settings: Providers](/guide#settings-providers). A scrape reads that setting when it starts, so a later change applies to the next scrape.

With DataImpulse, you can also choose a plan for one background scrape in a chat. For example: "scrape this site in the background through the mobile plan". The plan needs a saved login in Settings. Only you can choose a plan: JClaw refuses when someone else asks.

## Where to go next

- [Settings: Agents & Automation](/guide#settings-agents): the limits for agents, and how many pages JClaw reads at once.
- [Tools](/guide#tools): how agents read single web pages.
