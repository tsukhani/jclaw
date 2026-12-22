---
description: Audit the agent setup — AGENTS.md, docs/agents/, .claude/commands/, .claude/skills/, bin/policy-guard.mjs, .githooks/ and .claude/settings*.json — for instructions stated twice or contradicting each other, rules a test or hook now enforces, skills and commands whose descriptions overlap, and stale local settings. Outputs a deletion and move proposal; edits nothing.
argument-hint: "[empty = all four passes | duplicates | enforced | overlap | settings]"
---

# Agent setup audit

Read-only. Each pass reports findings with evidence (file:line, or a command and its output) and edits nothing; the operator approves items one by one afterwards. AGENTS.md's managed `bmad:context` block is read for duplicates but never proposed for an edit here: `bmad-project-context` owns it. Never print a settings `env` value or anything from `certs/.env`: name keys only.

1. **Duplicates and contradictions.** For each rule in AGENTS.md and the topic guides, search the commands, skills and other guides for the same rule (`git grep -n -i` on its key words). Classify each pair:
   - *same rule, two homes:* keep it in its canonical home (AGENTS.md for a rule every agent needs, the topic guide for one subsystem, the command for its own procedure) and turn the other into a pointer;
   - *deliberate restatement:* a command that must work on its own and quotes a policy; keep it and say so;
   - *contradiction:* quote both, say which matches the code, and propose correcting the other.
2. **Rules now enforced.** For each NEVER, MUST, "always" or "only" rule, find what enforces it: `bin/policy-guard.mjs`, `.githooks/`, a conformance or ArchUnit test, a build check (Error Prone, doclint, Spotless, `./jclaw.sh check`) or Jenkins, and name the test case or guard rule that refuses a violation. Report each as enforced, partly enforced (say what slips through) or prose only (a candidate for a check). Never propose deleting a NEVER or MUST rule because a check enforces it: its text carries the reason and tells the agent what to do when the check refuses. At most, propose shortening it to the rule, its reason and a pointer to the check.
3. **Overlapping descriptions.** Compare the `description` lines of `.claude/skills/*/SKILL.md`, `.claude/commands/*.md` and the enabled plugins' skills. Leave out `skills/`: it holds JClaw's product skills, which its own agents load, not coding agents. List each pair that one request would trigger together, and propose a description edit that separates them. A skill whose description starts "Deprecated" is listed as a forwarder, not an overlap. Never restructure a BMAD skill; report its overlap for the operator.
4. **Stale local settings.** In `.claude/settings.json` and `.claude/settings.local.json`, check each permission entry (does the command still exist and run, or does the build refuse it; does any script, hook, command or skill still call it), each hook (does its script exist), each `env` key (does anything read it) and each enabled plugin (is it installed). Propose only deletions or narrowing: never a broader permission, a new allow entry or auto mode.

Report one table per pass (finding, evidence, proposal: delete, move, replace with a pointer or keep, and risk), then stop.
