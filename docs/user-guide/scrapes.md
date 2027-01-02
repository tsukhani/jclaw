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

### One scrape for each address

Each agent has one scrape for a starting address. If you enter an address that the agent has already scraped, no second scrape starts. The form shows you the one that exists, and you can press:

- **Run again with these options**, to read the website again with the values in the form. You see it only when the scrape has ended.
- **Open the scrape**, to look at it first.

These differences do not make a new address: `http` or `https`, `www.` or none, a slash at the end, and capital letters in the site's name.

An agent follows the same rule. Ask it for a background scrape of that address and it runs the scrape again. If the scrape has not ended, the agent starts nothing and tells you so.

## Follow a scrape

The page lists every background scrape and updates by itself. The one that someone last asked to run comes first.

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
- **Stop** ends it. You keep the pages it has read, but you cannot resume it. You can only run the scrape again from the start.
- **Delete** removes the scrape with all its versions, pages and files. You cannot undo this.

## Run a scrape again

When a website has changed, press **Run again** on the Scrapes page or on the scrape's own page. It is there once the scrape has finished, failed or been stopped. The scrape then reads every page again.

Each run that reads at least one page is kept as a **version**. Nothing you read before is lost. Open a scrape to see its versions, and select one to read its pages.

The version at the top of the list is the **latest version**. It is the one that opens first and the one your agent uses. **Run again** uses the options of the latest version.

- While a new run goes on, the latest version stays as it is. **Show its pages so far** opens the pages of the new run.
- When the run finishes, it becomes the latest version.
- If the run fails or you stop it, its version goes below the latest one.

### Choose the latest version

If a new version is worse than an earlier one, move the earlier one to the top:

- Drag it by the handle at its left.
- Or select the handle and choose **Move to top**.
- Or press **Alt+↑** and **Alt+↓** while a control in its row has focus. On a Mac, Alt is the Option key.

The order stays until you change it or a new run finishes.

### Delete a version

**Delete** in a version's row removes the pages and files of that version only. If it was the latest version, the next one in the list takes its place. A scrape's only version has no **Delete**: delete the scrape instead.

## Read the results

Open a scrape to see every page that its latest version tried, and whether the page was read or blocked. Select a page to read its text.

The viewer loads nothing from the website, so the site cannot see that you are reading. Images appear as links.

**Download all pages** gives you one file with every page of the version you have open. The same file is in the agent's workspace, in the `scrapes/` folder, next to one file for each page. Each version has a folder of its own.

If someone removed those files from the workspace, the page says that the files of this version are gone. To get the text back, run the scrape again.

## Search a scrape

To find a word in a scrape's pages, index them first. Open the scrape and press **Index for search**. JClaw reads the pages of the latest version from the workspace, which takes a few seconds. It indexes nothing until you ask.

Then enter your words in the search box. You get the pages that hold all of them, with the text around the first match. Select a page to open it.

The search finds words, not meaning. It also finds other forms of a word, such as the plural, and longer words that begin with yours.

- **The agent can search too.** The agent that owns the scrape gets the `scrape_search` tool from its next turn on. Ask it, for example: "What do the pages you scraped say about refunds?" No other agent can search them, not even the Main Agent.
- **The search follows the latest version.** When a run finishes, or you move another version to the top, JClaw indexes that version instead.
- **A page whose file is gone is left out.** The scrape's page says how many there are.
- **Remove index** ends the search. The pages and their files stay.

People who can message a custom agent can ask it to search these pages. The Main Agent searches its scrapes only for you.

If a version cannot be indexed, you see the reason. Fix it, then press **Try again**. If the reason says that JClaw must be restarted, restart it: it then tries again by itself.

## Use a proxy

A proxy hides your own address from the website. Set one up in [Settings: Providers](/guide#settings-providers). A scrape reads that setting when it starts, so a later change applies to the next scrape.

With DataImpulse, you can also choose a plan for one background scrape in a chat. For example: "scrape this site in the background through the mobile plan". The plan needs a saved login in Settings. Only you can choose a plan: JClaw refuses when someone else asks.

## Where to go next

- [Settings: Agents & Automation](/guide#settings-agents): the limits for agents, and how many pages JClaw reads at once.
- [Tools](/guide#tools): how agents read single web pages.
