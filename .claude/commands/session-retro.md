---
description: Turn a finished or corrected session into the smallest verified changes to the agent workflow (a check, a command step, a topic-guide line, an AGENTS.md rule or a memory), each tested against what the setup already says. Proposes only; changes nothing without approval.
argument-hint: "[empty = this session | <the correction or failure to examine>]"
---

# Session retrospective

Examines one session: what the operator corrected, what failed and was redone, and where a rule was missing, unclear or not followed. An epic's retrospective is `bmad-retrospective`. This command never edits AGENTS.md's managed `bmad:context` block, which `bmad-project-context` owns, nor `CLAUDE.md`, which only points to AGENTS.md.

1. **Collect findings with evidence.** List each correction, failure, redo or slow detour, with the transcript quote, command or output that shows it. A finding without evidence is dropped.
2. **Measure what the session spent.** Run `node bin/session-tokens.mjs <this session's transcript>`, the newest file in this project's folder under `~/.claude/projects/` (bin/README.md). A record that stayed in the context and was not needed is a finding like any other: an instruction file reloaded, hook text nothing acted on, a whole ticket returned where its status would do, a file read twice, a long output not sent to a file. The report's line is its evidence.
3. **Name the cause.** For each, say which applies: no rule existed; the rule lived where the agent did not look; it was ambiguous; two instructions contradicted each other; or the rule was clear and was not followed. Only the first four call for a setup change. The last is reported, and becomes a change only if it recurred or cost something real (a red release, lost data, the live instance).
4. **Search before proposing.** Look for the same rule in `AGENTS.md`, `docs/agents/`, `.claude/commands/`, `.claude/skills/`, `skills/`, `bin/policy-guard.mjs`, `.githooks/`, the `*ConformanceTest` classes and the harness's memory, by its key words and their synonyms (`git grep -n -i`). Where it exists, propose sharpening or moving it, never a second copy. Where two places disagree, quote both and say which the code or the evidence supports.
5. **Choose the smallest durable fix**, enforcement before prose: a test, conformance test or hook when the rule is mechanical; a step in the command that missed it; a line in the subsystem's topic guide; an AGENTS.md rule only when every agent needs it, outside the managed block and with its reason; a memory for an operator preference that belongs in no file.
6. **Propose and stop.** For each item give the finding, its evidence, the cause, the exact change (file, old text, new text, or the check to add) and how to verify it took (the check that fails without it). Wait for the operator's approval item by item, apply only what is approved, each as its own small change, and commit only when asked.

Never weaken a NEVER or MUST rule, a policy-guard check or a permission to fit what happened: a rule that blocked correct work is reported for the operator to decide. Never add a skill or command unless a distinct capability is missing and the report says why no existing one fits.
