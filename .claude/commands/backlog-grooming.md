---
name: backlog-grooming
description: "Groom the JF Jira backlog: merge duplicates, give every ticket an epic, points and links, plan the sprints within velocity and order the active one. Writes only after approval. Not for BMAD's sprint-status file, which bmad-sprint-planning owns."
category: Planning
tags: [jira, backlog, sprint, planning, estimation, consolidation]
argument-hint: "[empty | plan] [capacity=<points>] [nfr=<percent>]"
---

**Backlog Grooming**

Brings the JF backlog into a plannable state in six passes — consolidation, epics and links, estimates, sprints, the active sprint's order, goals — against live Jira data. Every pass lands in one plan, and nothing is written until the operator approves it: Jira is shared state, and a wrong bulk write means hand-repairing dozens of issues.

**Arguments** — `$ARGUMENTS` may combine, in any order:

- *(empty)* → survey, build the plan, ask for approval, apply, verify.
- `plan` → survey and build the plan only; no question, no Jira writes.
- `capacity=<points>` → override the velocity-derived sprint capacity (step 4).
- `nfr=<percent>` → target share of each sprint's points for non-functional work (default `30`).

Reject anything else with a clear message; do not guess.

---

**Jira access**

Reads may use the `mcp__jira-confluence__*` tools. Every **write** goes through REST: the MCP's Markdown converter corrupts descriptions, and `jira_link_to_epic` reports success without writing. Put this helper in the session scratchpad and import it from each phase's script; never print the token.

```python
import json, os, urllib.error, urllib.parse, urllib.request
env = json.load(open(os.path.expanduser("~/.claude.json")))["mcpServers"]["jira-confluence"]["env"]
BASE, TOKEN = env["JIRA_URL"].rstrip("/"), env["JIRA_PERSONAL_TOKEN"]

def api(method, path, body=None):
    req = urllib.request.Request(BASE + path, method=method,
                                 data=None if body is None else json.dumps(body).encode())
    req.add_header("Authorization", "Bearer " + TOKEN)
    req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req) as r:
            raw = r.read().decode()
            return r.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()[:500]

def search(jql, fields):
    out, start = [], 0
    while True:
        q = urllib.parse.urlencode({"jql": jql, "fields": fields, "maxResults": 100, "startAt": start})
        code, d = api("GET", "/rest/api/2/search?" + q)
        if code != 200:
            raise RuntimeError(f"JQL rejected ({code}): {d}")
        for i in d["issues"]:
            i.setdefault("fields", {})  # Jira omits "fields" when none of the requested ones exist on the issue type
        out += d["issues"]; start += len(d["issues"])
        if start >= d["total"] or not d["issues"]:
            return out
```

Facts of this instance (verified 2026-09-26; if a call fails on one, re-read it rather than guess):

| What | Value |
| --- | --- |
| Project / board | `JF` (id 12500) / board **31** |
| Sprint / Epic Link / Epic Name / Story Points | `customfield_10001` / `customfield_10002` / `customfield_10004` / `customfield_10006` |
| Epic issue type id | `10000` |
| An epic's children | `"Epic Link" = JF-N` — `parent = …` matches nothing on this Server instance |
| Story Points write | `node bin/jira-release.mjs estimate <key>=<points>…` (JF-1415), which calls `PUT /rest/agile/1.0/issue/{key}/estimation?boardId=31`, the only write: the field is on no edit screen, so the Jira MCP's update refuses it. Since 2026-12-24 the field's context covers Story, Bug, Task and Epic; an issue type outside it answers 400 "not editable due to its issue type" |
| Link types | `Duplicate` (duplicates / is duplicated by), `Relates`, `Blocks`, `Cloners`, `Problem/Incident` |
| Rank | `customfield_10000`, read with `ORDER BY Rank ASC`. `PUT /rest/agile/1.0/issue/rank` with `{"issues":[…],"rankAfterIssue":"JF-N"}` (or `rankBeforeIssue`), at most 50 keys → 204, and they land in the order listed. Adding an issue to a sprint leaves its rank alone, so a new ticket sits near the sprint's bottom until someone ranks it. `?expand=changelog` holds each change as a `Rank` entry |
| Closing | transitions are To Do 11, In Progress 21, Done 31, Review 41; there is no Won't Do or Duplicate resolution that can be applied — 31 stamps Done |
| Epic Status | `customfield_10003`, separate from the workflow status and on no edit screen. Write it with `POST /rest/agile/1.0/epic/{key}` and `{"done": true}` (or `false`). The backlog's Epics panel is `GET /rest/agile/1.0/board/31/epic?done=false`, so an epic closed without it stays listed |
| Epic pill | a story's epic pill on the backlog shows the epic's Epic Name (`customfield_10004`) in its Epic Color (`customfield_10005`, on no edit screen); an epic missing either shows no pill on any of its stories. Set both with `POST /rest/agile/1.0/epic/{key}` and `{"name": …, "color": {"key": "color_N"}}` (`color_N` is the field's `ghx-label-N`) |
| Versions | one Jira version per sprint, same name (`v1.1`); the backlog's Versions panel groups by `fixVersion`. Create with `POST /rest/api/2/version` `{"name","project":"JF","description","startDate","releaseDate"}`; each sprint is named after the minor release it ships, from `v1.0` (the 1.0.x releases) on |

---

**Phase 1 — Survey (read-only)**

1. **Sprints** on board 31, all states (`/rest/agile/1.0/board/31/sprint`, paginate until `isLast`). Record the active sprint, any future sprints, and the highest `v<major>.<minor>` sprint name in any state — the naming rubric continues from it.
2. **Open issues**: `project = JF AND statusCategory != Done ORDER BY Rank ASC` with `summary, description, issuetype, status, priority, labels, fixVersions, issuelinks, comment, customfield_10001, customfield_10002, customfield_10006`. Backlog rank is the final tiebreak everywhere below. Outside the active sprint it mostly follows creation order (95% of adjacent open stories on 2026-10-20), so a low rank there often means a new ticket, not a minor one. Save the active sprint's open issues in rank order to the scratchpad: steps 22a and 32a compare against that list, and writing it back undoes a re-rank.
3. **Epics**: open epics with summary, description, labels and open-child count; closed epics' summaries too. A story that matches only a closed epic gets a new follow-up epic — never a link to the closed one. An open epic whose stories are all resolved is a closing candidate — unless its own description sets an exit criterion still unmet (JCLAW-305's coverage bar), or it never had stories and no decision about it is recorded; list those instead. An open epic with no Epic Name or no Epic Color gets one: ten had none on 2026-09-27, and their stories showed no pill.
4. **Capacity**: completed points of the last three closed sprints from `GET /rest/greenhopper/1.0/rapid/charts/sprintreport?rapidViewId=31&sprintId=<id>` (`contents.completedIssuesEstimateSum.value`). Capacity is their median unless `capacity=` overrides it. Print each and the median, so the operator sees what the number rests on; JCLAW's sprints ranged from 74 to 332 points. Print the points the active sprint has completed so far and its days left beside them: a sprint running well ahead of the median can hold more, which is the operator's call. With fewer than three closed sprints, use those there are, and with none, stop and ask for `capacity=` rather than guess.
5. **Pins**: a label or `fixVersion` that names an **active or future** sprint pins the issue to that sprint. An issue already in the sprint carries its version from step 23a, so there only a label, or a comment that asks for that sprint, pins it. One that names a closed sprint is stale — it pins nothing and goes on the plan's stale list. One that names a version beyond every sprint this plan creates (`v1.0`) keeps the issue in the backlog on purpose; list those as well. So does a story whose own comment records a deferral ("Deferred — leaving To Do", a revisit trigger that has not fired), unless a later operator decision overrides it — the first run scheduled two such stories (JCLAW-801/802) by never reading comments.

**Phase 2 — Consolidation**

6. Find stories that duplicate each other, sit inside another's scope, build the same mechanism twice, ask for something that already ships, or were already decided against. This runs before epics and estimates so nothing is linked or sized twice. Use all three candidate sources below — each misses what the others find. Measured on 231 stories on 2026-09-26: word similarity ranked five known overlaps between 12th and 3,097th of 26,565 pairs; a model reading one-line summaries found all five, but missed a cross-epic pair word similarity ranked 10th; and neither saw the eight stories whose own comments recorded a decision not to build them.

   **Candidates from the stories' own comments.** Scan every open story's comments for a recorded disposition — `CLOSED —`, `not worth building`, `not implementing`, `superseded`, `absorbed into`, `obsolete`, `withdrawn`, `won't do` — and read each hit in full: a match can be a negation ("deliberately NOT superseded") or the word in another sense. Before 2026-08-07 this project left decided-against stories at To Do, since there was no Won't Do transition; the operator's rule since then is to close them to Done with a comment saying no code was delivered, so every such story is a closing candidate.
7. **Candidates from a catalog read.** Write every open non-epic story as `KEY: summary`, grouped by epic, then the Done stories resolved in the last 180 days. Give it to one `Agent` with no hints about expected pairs: find groups that duplicate, contain or overlap one another — across epics especially, since siblings in one epic are usually a deliberate breakdown — or that ask for what a Done story delivered. It returns `{keys, kind, why}` per group.
8. **Candidates from word similarity.** Score every pair of open non-epic stories and keep the **cross-epic** pairs in the top 1% (cosine ≈ 0.16 on the first run). Same-epic pairs fill the top of the ranking and are sibling breakdowns, not duplicates:

   ```python
   import collections, itertools, math, re
   STOP = set("the and for with that this from are was will should into than then them they their what when which "
              "also only more most can may must has have implement add new story epic acceptance criteria jclaw agent agents".split())
   def toks(t):
       t = re.sub(r"\{\{|\}\}|\{code[^}]*\}|\{noformat\}|h[1-6]\.", " ", (t or "").lower())
       return [w for w in re.findall(r"[a-z][a-z0-9_]{2,}", t) if w not in STOP]
   def similar_pairs(issues):  # open non-epic issues from step 2; best first
       docs = {i["key"]: toks(i["fields"]["summary"]) * 3 + toks(i["fields"].get("description")) for i in issues}
       df, n, vec = collections.Counter(w for d in docs.values() for w in set(d)), len(docs), {}
       for k, d in docs.items():
           v = {w: (1 + math.log(c)) * math.log(n / df[w]) for w, c in collections.Counter(d).items() if df[w] > 1}
           norm = math.sqrt(sum(x * x for x in v.values())) or 1.0
           vec[k] = {w: x / norm for w, x in v.items()}
       cos = lambda a, b: sum(x * b.get(w, 0.0) for w, x in a.items())
       return sorted(((cos(vec[a], vec[b]), a, b) for a, b in itertools.combinations(vec, 2)), reverse=True)
   ```
9. Drop any pair already joined by an issue link — someone has judged it — and merge the remaining candidates into groups.
10. **Verify every group** against the full descriptions and acceptance criteria, never the summaries: the catalog read over-reports (36 groups on the first run, many sharing only a fix pattern across different code). Read each story's comments too — a prior thread may have kept two stories apart on purpose. Where an outcome may already exist, check the code (`graphify query` first, then `git grep -P`) or the Done story, as JCLAW-1119 was confirmed shipped. Verdicts:
    - **duplicate** — the same outcome in other words: keep one, close the other.
    - **subsumed** — one story's scope sits inside the other's: close the smaller; its criteria the survivor lacks move to the survivor.
    - **merge** — the same mechanism built twice with different edges: combine into the survivor, moving the closed story's criteria over.
    - **shipped** — the outcome exists in code or a Done story: close it, citing the evidence. Prove it in the code: on the first run only 3 of the catalog read's 18 shipped claims held, and one cited Done story (JCLAW-1215) had itself been closed with no code delivered — read a cited story's comments before trusting its status.
    - **withdrawn** — the story's own thread records a decision not to build it (a measured premise that failed, an obsolete need, a scope deferred to a trigger that has not fired) and nothing later reverses it: close it, citing that decision.
    - **distinct** — related but separate work: keep both, linked `Relates` so the next run skips the pair; a real ordering between them becomes a `Blocks` link instead. A pair that shares only vocabulary gets no link.

    The survivor is the story in progress or in the active sprint, else the one with more links and clearer criteria, else the lower key. When unsure, the verdict is **distinct**: closing a live story loses work, while a missed duplicate is caught by the next run.
11. With more than ~15 groups, fan verification out: one `Agent` per batch, all in one message, each returning `{keys, verdict, survivor, closes, reason, absorbed_criteria}`. Closed stories leave every later phase; a survivor is estimated on its merged scope in Phase 4, with its old estimate shown beside the new one, and moves to the earliest sprint holding it or any story it absorbs, so absorbed work never slips. A survivor over 13 points stays unplanned, and the plan names what now waits on its split.

**Phase 3 — Epics and links**

12. For every open non-epic issue with no Epic Link, find its epic, strongest signal first, and record which signal decided it:
    - a label `epic-JF-N` naming an open epic;
    - a summary prefix shared with an open epic (`Context Shards: …` → `Context Shards: Shared Memory Pipeline for AI Agents`);
    - an issue link to an epic, or to a story already under one;
    - subject matter, judged from the story's description against the epic's — not from titles alone. A match on this signal alone gets a one-line reason in the plan.
13. Cluster the stories no open epic fits by theme, and propose one new epic per cluster — a cluster of one is allowed, since every story ends with an epic. Each proposal carries a summary, a short Epic Name, a two-to-four sentence description of the problem its stories share, and the story keys. A proposed epic whose theme an open epic already covers is a missed match from step 12, not a new epic.
14. **Key collision check.** Find the highest key (`project = JF ORDER BY key DESC`); for each key the new epics will take (highest+1 … highest+N) run `git grep -nP 'JF-<n>\b'`. A hit means work was committed under a ticket that does not exist yet, and filing an epic onto that key would repoint every reference to it: stop and report it.
14a. **Links.** Give each open issue the links that someone picking it up needs, and no others. Read its description and comments for an ordering put in words ("blocked by", "depends on", "once JF-N lands") and for keys they name with no link to them. A named key is a lead, not a reason: 101 of the active sprint's 160 open tickets named an unlinked one on 2026-12-29, and a cited precedent needs no link.
    - One cannot start, or cannot be finished, before the other: `Blocks`.
    - Doing one changes the other, they touch the same code or behavior, or one is a follow-up to the other or verifies it: `Relates`.
    - Nothing fits: no link. The plan gives the count of issues left without one.

**Phase 4 — Estimates**

15. Estimate every open Story, Bug and Task that has no Story Points, the active sprint's included, and every merge survivor from step 10. Keep all other existing estimates — re-estimating is the operator's call, not a grooming side effect. Epics get no points: their stories carry them, and epic points would be counted twice in a sprint's sum.
16. Use the Fibonacci scale the project's existing estimates use, `1, 2, 3, 5, 8, 13`, and anchor by comparison: pull Done stories from the same epic or theme with their points (`"Epic Link" = JF-N AND statusCategory = Done AND "Story Points" is not EMPTY`) and size relative to them. Size against the code, not the title — `graphify query "<subject>"` first, then `git grep -P` for the classes and files the description names — counting subsystems touched, test surface (a backend change pays the test suite, `./gradlew test`, a frontend one `pnpm test` and typecheck) and open unknowns.
    - **1** — one file, an obvious change, an existing test pattern.
    - **2** — two or three files, or one change that needs a new test.
    - **3** — one subsystem, clear design, moderate test work.
    - **5** — two subsystems, or one with a design decision to make.
    - **8** — several subsystems or a new component (a sidecar, a settings panel with its endpoints).
    - **13** — the ceiling: estimate it, and list it as a split candidate.
    - Larger than 13 is not estimated: flag it for splitting and leave it out of the sprint plan.
    - A spike is time-boxed at 2 or 3.
17. With more than ~30 stories to estimate, fan out: one `Agent` call per epic batch, all in one message so they run concurrently, each given its stories, the anchors and the guide above, returning `key → points + one-line reason`. Before accepting them, compare across batches — the same kind of change gets the same number whichever batch saw it.

**Phase 5 — Sprint plan**

18. **Classify** every plannable issue as **feature** or **NFR**. NFR is: every Bug; labels `security`, `sev-*`, `vulnhunt-*`, `performance`, `reliability`, `observability`, `accessibility`, `testing`, `audit`, `regression`, `infrastructure`, `governance`, `safety`, `documentation`; stories under audit, remediation, refactor or security epics; and any story whose substance is a defect fix, refactor, hardening, performance or test work, whatever its labels. Everything else is feature. A judgment call gets a reason in the plan.
19. **Placement rules**, each subordinate to the ones above it:
    1. An In Progress or Review issue never moves. A To Do issue in the active sprint stays unless step 19a proposes that it leaves. An issue in a future sprint stays unless that sprint is over capacity; then the last by step 22a's order move out first, those the operator placed there recently after the others.
    2. A pinned issue (step 5) goes to its sprint.
    3. An issue that `is blocked by` an open issue lands in its blocker's sprint or a later one. So does one whose description or estimator note says it is blocked by, or depends on, another open story.
    4. Highest/High priority and `sev-high` issues go before the rest.
    5. An epic's stories stay together where capacity allows, so a sprint finishes epics rather than touching many.
    6. Backlog rank.
19a. **Leaving the active sprint.** Propose moving a To Do issue to the next sprint, or to the backlog when no sprint should plan it yet, for one of these reasons:
    - it cannot be worked before the sprint ends: it waits for open work outside the sprint, for equipment, or for a decision or another person;
    - the sprint holds more points than it can finish (step 4): the last by step 22a's order leave first;
    - it belongs with work planned later, and nothing in this sprint needs it.

    A bug or a High issue does not leave to make room while a lower-priority feature or chore stays. An issue that blocks one staying in the sprint does not leave, nor does a pinned one. Weigh each case on the ticket's own facts rather than by rule, and give every proposed move its reason in the plan: the operator approves them by name.
20. **Fill** sprints in order — the active sprint, once step 19a's proposals are taken out of it, then existing future sprints, then new ones — up to capacity, counting estimated points only. A sprint's room is capacity minus every point already in it, done or open. When the last sprint is full, propose the next by the rubric: `v<major>.<minor+1>` after the highest name from step 1, never reusing a name, even a closed sprint's. It starts the day after the previous sprint ends, with the same length, time of day and UTC offset.
21. **Balance**: each sprint's NFR share of points should sit within ±10 percentage points of the `nfr=` target. Out of band, swap across adjacent sprints — the lowest-ranked item of the over-represented class moves later, the highest-ranked of the under-represented class moves earlier — without breaking rules 19.1–19.3, and never moving a bug or a High issue out of the active sprint to reach the target: every bug counts as NFR, and step 19a keeps them in the sprint. First measure the NFR share of everything being placed: when that pool itself sits outside the band, no arrangement keeps every sprint inside it, and holding early sprints to the target only piles the surplus into the last ones (the first run: a 48% NFR pool against a 30% target left v0.22 at 63% and v0.23 at 97%). Spread at the pool's own share instead, and report the gap between it and the target.
22. **Epics in sprints**: an open epic goes in the earliest sprint holding one of its planned stories (Jira keeps an issue in one open sprint at a time), as JCLAW-1255 sits in v0.19 with its stories.
22a. **Order the active sprint's To Do issues**, those joining it included, by epic, and inside each epic by WSJF (weighted shortest job first), highest first. The operator chose this on 2027-01-02 over one WSJF list for the whole sprint. Jira has no field for WSJF, so score each issue from its description and comments, not its title:
    - *Value* to the operator or a user: a fault met every day, or a feature the operator has asked for, scores high; a corner case scores low. A standing wish of theirs counts here and gets no fixed place of its own.
    - *Urgency*: what is lost by waiting, such as a fault that is happening now, or a check of a release already out.
    - *Risk and opportunity*: data or messages lost, credentials exposed, or other issues it opens the way for.

    Each takes 1, 2, 3, 5, 8, 13 or 20. WSJF is their sum divided by Story Points. Being a bug, or High, adds nothing by itself: what makes it matter is already in the three scores, so a large bug few people meet can rank below a small check.

    Round WSJF to the nearest half, since the scores are estimates. Then:
    - **Epics.** An epic's issues stand together. The epics go by their own WSJF: the summed scores over the summed points of their To Do issues in this sprint, leaving out those nobody can start now. Equal epics go by their best issue's WSJF, then by backlog rank. An issue with no epic is a group of its own.
    - **Inside an epic**, an order its issues already have comes before WSJF: `Blocks` links, phases or numbered steps in the epic's description or the issues' own, or an issue that builds on what another delivers. Key order is not one, since it only says which was filed first. Where only some of the issues have such an order, they stay together as a run, placed among the rest by the better of two scores: its first issue's, or the summed scores over the summed points of the run. A cheap blocker of something valuable rises that way. Settle equal scores by bugs and High issues first, then by backlog rank.
    - **Across epics**, a blocker still goes above every issue it blocks. When its epic comes after the one it blocks, move the blocker alone, with whatever blocks it, to directly above that epic, and leave the rest of its epic in place.
    - An issue nobody can start now goes at the end of its epic, with the issues that wait on it, whatever its score, and the plan says what it waits for: a decision or go-ahead, a machine, a person. An epic with nothing anyone can start goes below the others.
    - An epic's own ticket, which has no points, goes below every group.
    - An order the operator chose outweighs the epics and the scores unless they have since asked for another. Read the rank changelog: many issues ranked within a minute are a re-rank, and one ranked on its own was placed by hand. The plan names each issue or group so placed that the new order moves, and why.

    A priority that looks wrong is listed in the plan, never changed. The AFK factory takes its tickets in rank order too, so the plan names any `afk` ticket whose turn changes.
23. **Sprint goals**: every active and future sprint gets a goal naming what it delivers, in the shape the board uses — `<Theme>: <deliverables>. <Theme>: <deliverables>.` — one clause per epic or theme carrying most of the points, with NFR work named as its own theme (`Hardening: …`). One to three sentences, no ticket keys. Rewrite an existing goal only when it no longer describes the sprint; a bare version name (`v0.18`) never does. The sprint's version gets the short form as its description, the way the early versions read (`Memory Intelligence`, `MCP + Observability`), and the sprint's dates as its start and release dates.
23a. **Versions**: every story in a sprint carries exactly that sprint's version as its `fixVersion`, replacing any stale one; an open epic carries the version of the last sprint holding its open stories — the release it finishes in. An open story in no sprint carries no version except a target the operator set on purpose. A version label (`v<major>.<minor>` in `labels`) naming a closed sprint is removed from open issues: the version lives in `fixVersion`, and a stale label on the card contradicts it. First run: fixVersions had lapsed since v0.13, so the Versions panel showed none of the planned sprints. History stays true too: a version whose sprint has closed is released, dated from the sprint's activation to its completion; a Done issue resolved inside its last closed sprint carries that sprint's version; and a story closed without being built carries none — 23 did on 2026-09-27, which listed unbuilt work as shipped in v0.15–v0.19. A spike that finished its research, or a story whose dropped half was the only part not built, keeps its version.

**Phase 6 — Plan and approval**

24. Write the full plan to the session scratchpad as `backlog-plan-<YYYY-MM-DD>.md`:
    - **Capacity** — the three velocities, the median, any override.
    - **Consolidation** — `group | verdict | survivor | closes | reason`, each closing verdict with the criteria that move to its survivor; then the pairs checked and kept distinct, with the link each gets.
    - **Epic links** — `key | summary | → epic | signal`.
    - **New epics** — summary, Epic Name, description, stories.
    - **Links** — `key | link type and direction | key | reason`, and the count of issues left without one.
    - **Estimates** — `key | summary | points | reason`, split candidates listed separately; merge survivors show `old → new`.
    - **Sprints** — per sprint: name, dates, goal, points against capacity, NFR share, then `key | points | class | epic` per issue.
    - **Leaving the active sprint** — `key | summary | points | → sprint or backlog | reason`.
    - **Active sprint's order** — the epics first, `place | epic | WSJF | issues | points`, naming what the order rests on for each epic whose issues have one of their own; then the issues, `new place | old place | epic | key | type | priority | points | value | urgency | risk | WSJF | summary`, with a reason wherever an issue departs from its WSJF or stands outside its epic; then the hand placements it moves, the issues that wait and for what, and the priorities that look wrong.
    - **Left in the backlog**, each with its reason.
    - **Versions** — per sprint, its version with description and dates; the fixVersion changes by kind (sprint stories, epics, stale versions cleared) and the stale version labels to remove.
    - **Anomalies** — key collisions, overloaded active sprint, anything else that needs a human.
25. Summarize in chat: the count per section — stories to close, by verdict, first — one line per sprint (`v1.0 · 2026-10-28 → 2026-11-27 · 281/287 pts · NFR 31% · <goal>`), and the plan's path. For the active sprint, list the epics in their new order, the first ten issues, and every issue that would leave it with its destination and reason.
26. With `plan`, stop here. Otherwise ask with `AskUserQuestion`, one multi-select question whose options are the parts to apply: the consolidation closures / epics, estimates and links / the active sprint: its new order, and the issues joining and leaving it / the later sprints, goals and versions. Each option gives its counts, and the third names the issues that leave when there are ten or fewer. A part not chosen is not written, nor is anything that depends on it, and the report says which. An answer with edits ("put JCLAW-902 in v0.21", "keep JCLAW-924 open") is folded into the plan; show the lines that changed and ask again.

**Phase 7 — Apply**

In this order, since each step uses the one before. Stop at the first unexpected failure and report exactly what was and was not written — a half-applied plan is recoverable only from a precise stopping point.

27. **Consolidation**, per closing verdict:
    1. **Survivor** (duplicate, subsumed, merge): append the moved criteria to its description under `h3. Absorbed from JF-N` — `GET /rest/api/2/issue/{key}?fields=description` returns the raw wiki markup; `PUT` it back with the section added at the end, leaving the existing text byte-for-byte unchanged.
    2. **Close** with `node bin/jira-release.mjs drop <closed> "<reason>"`, the reason in wiki markup: `Closed as a duplicate of JF-S` (or `merged into JF-S`), and that its acceptance criteria now live in JF-S. A shipped verdict's reason names the code or Done story that already delivers it. Done is the only closing status, so `drop` puts *no code was delivered* ahead of the reason: that comment is what tells a closed-unbuilt ticket from a shipped one. It then takes the story out of its sprint before moving it to Done, because a story closed inside a sprint counts as completed points in that sprint's report, and those reports are where step 4 measures capacity. It clears the story's points and `fixVersions`, since an unbuilt story ships in no release, and marks a closed epic's Epic Status done. The transition alone leaves Epic Status at To Do, which keeps the epic in the Epics panel (41 closed epics were still listed there on 2026-09-27). Reopening an epic takes `POST /rest/agile/1.0/epic/{key}` with `{"done": false}`. `drop` refuses, with exit 1, a story that a commit on a branch names: that story reaches Done at its release, so leave it and list it in the report. Exit 2 names the Jira call that failed after the line for what it did, and rerunning `drop` finishes the job.
    3. **Link**: `POST /rest/api/2/issueLink` with `{"type":{"name":"Duplicate"},"inwardIssue":{"key":<closed>},"outwardIssue":{"key":<survivor>}}` → 201, reading "<closed> duplicates <survivor>". On this instance the inwardIssue takes the outward verb — a `Blocks` link built the other way round came out inverted in 2026-07. Shipped and withdrawn verdicts have no survivor and get no link.

    Then the links: the distinct pairs' and step 14a's, as `Relates` or as `Blocks` with the blocker as inwardIssue.
28. **Epics**: `POST /rest/api/2/issue` with `{"fields":{"project":{"key":"JF"},"issuetype":{"id":"10000"},"summary":…,"customfield_10004":<Epic Name>,"description":…}}` → 201; record each new key, then give it a colour with `POST /rest/agile/1.0/epic/{key}` and `{"color": {"key": "color_N"}}` so its stories show a pill. REST stores the description verbatim, so write **Jira wiki markup** (`*bold*`, `{{code}}`, `*` bullets) — Markdown would show literal `**` — and keep every `{{…}}` span on one line.
29. **Epic links**: `PUT /rest/api/2/issue/{key}` with `{"fields":{"customfield_10002":"JF-N"}}` → 204.
30. **Estimates**: `node bin/jira-release.mjs estimate <key>=<points>…`, which leaves an existing estimate and an epic as they were (exit 1) and stops at Jira's first refusal (exit 2). An issue type the field's context does not cover answers 400 "not editable due to its issue type": record it and continue. The plan still counts it toward capacity, because the work is real, so that sprint's sum in Jira reads lower by that much.
31. **Sprints and versions**: new sprints via `POST /rest/agile/1.0/sprint` with `{"name":"v<major>.<minor>","originBoardId":31,"goal":…,"startDate":…,"endDate":…}` → 201, each with its version via `POST /rest/api/2/version` → 201 (existing versions: `PUT /rest/api/2/version/{id}` → 200). Goals of existing sprints via `POST /rest/agile/1.0/sprint/{id}` with `{"goal":…}` — POST is the partial update; `PUT` replaces the sprint and needs every field.
32. **Membership**: `POST /rest/agile/1.0/sprint/{id}/issue` with `{"issues":[…]}`, at most 50 per call → 204; the same call moves an issue from another open sprint. Back to the backlog: `POST /rest/agile/1.0/backlog/issue` — the MCP has no tool for it. Then the step 23a versions: `PUT /rest/api/2/issue/{key}` with `{"fields":{"fixVersions":[{"name":"<the sprint's name>"}]}}` (or `[]`) → 204, and `{"update":{"labels":[{"remove":"<the stale label>"}]}}` for a stale version label.
32a. **The active sprint's order**, last, since issues joining and leaving change it. Read the current order again first: where it differs from the list step 2 saved in more than this run's own moves, the operator or another session has moved something since, so show the difference and ask before writing. Then rank the plan's first issue before the top To Do issue, unless it is that issue, and the rest after it in batches of at most 50, each batch `rankAfterIssue` the last key placed.

**Phase 8 — Verify and report**

33. Re-read from Jira, never from write responses — a 2xx is not proof the value landed:
    - Each closed story is Done, in no sprint, and — for a duplicate, subsumed or merge verdict — shows `duplicates <survivor>` under `outwardIssue` when read from its own side; each survivor's description ends with its `Absorbed from` section, and `?expand=renderedFields` shows no leftover `{{` or `h3.`.
    - `project = JF AND statusCategory != Done AND issuetype != Epic AND "Epic Link" is EMPTY` → none.
    - `project = JF AND statusCategory != Done AND issuetype in (Story, Bug, Task) AND "Story Points" is EMPTY` → only the split candidates.
    - Each link reads the right way round: a blocked issue shows its blocker under `inwardIssue`.
    - The active sprint's To Do issues, by `ORDER BY Rank ASC`, are in the plan's order, and each issue that left is in its new sprint with that version, or in the backlog with none.
    - Per sprint: its issues match the plan, and its point sum and goal match; every story in it carries exactly its version, and `fixVersion = "<its name>"` returns no story outside it.
    - `GET /rest/agile/1.0/board/31/epic?done=false` lists exactly the open epics, each with an Epic Name and an Epic Color.
    - Only versions of open sprints are unreleased, and no released version holds an open issue or a story closed without being built.
34. Report what changed — stories closed by verdict with their survivors, links added, new epic keys, epic links, estimates, sprints created, goals set, issues placed, issues that left the active sprint, and its epics and first ten issues in the new order — then each sprint's line from step 25, then what is left for the operator: split candidates, collisions, and any sprint whose balance could not reach the band.

---

**Hard rules**

- No Jira write before Phase 7, and none without approval.
- Never modify a closed sprint, or move an In Progress or Review issue. An issue leaves the active sprint only when the approved plan names it, to move it with a reason or to close it; one the plan closes leaves its sprint before it is closed.
- Never change the rank of an issue outside the active sprint, or any issue's priority.
- Never start or complete a sprint. Transition an issue only to close a story the approved plan consolidates, and only after its comment says no code was delivered and where its work went.
- Never rewrite an existing issue's summary or description. The one edit allowed is the append-only `Absorbed from` section on a merge survivor. Labels change only to remove a stale version label (step 23a); fixVersions follow the sprint plan and nothing else.
- Never overwrite an existing estimate, except a merge survivor's, shown `old → new` in the plan.
- Never delete an issue, epic or sprint.
