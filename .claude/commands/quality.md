---
name: quality
description: Seven-pass source-quality sweep of app/ (the modernize pass also covers test/) — trim verbose/redundant comments, normalize British spellings to American, remove provably-dead code, modernize to Java 25 idiom, replace inline fully-qualified names with imports, drop unused dependencies, and retire config keys no code reads — each behavior-preserving, applied in an isolated worktree, and gated on spotlessApply + compile + the full test suite. Destructive passes (dead code, deps, config keys) present evidence and confirm before removing.
category: Quality
tags: [quality, refactor, cleanup, dead-code, java25, modernization, imports, dependencies, comments, spelling, worktree]
argument-hint: "[empty | comments | spelling | deadcode | modernize | imports | deps | configkeys] [path-scope]"
---

**Code Quality Sweep Workflow**

Run up to seven behavior-preserving cleanup passes over JClaw's production Java, and for the modernize pass its test Java too: **(1)** trim verbose/redundant comments, **(2)** normalize British spellings to American, **(3)** remove code that is *provably* dead, **(4)** modernize stale syntax to idiomatic Java 25, **(5)** replace inline fully-qualified names with imports, **(6)** remove dependencies that are *provably* unused, and **(7)** retire Config DB rows no code reads. Every pass runs in an **isolated git worktree**, is validated with `./gradlew spotlessApply && ./gradlew compileJava compileTestJava` and — for the passes that change behavior surface (spelling's identifier renames, dead code, modernization, imports, deps) — a full `./gradlew test --rerun`, and lands as its **own commit**. Nothing is pushed. Use `/usr/bin/git` for every git invocation (project convention).

The bias throughout is **conservatism**: this codebase already scored A-/A on Clean Code and Imports & Idiom in the JCLAW-717 audit — its comments are largely intentional "why"s, its idiom is already broadly Java-25, and its deps are lean. So the job is to find the genuine residue, not to churn healthy code. **When in doubt, leave it and report it** rather than change it.

**Arguments** — `$ARGUMENTS` may be:
- *(empty)* → all seven passes in order (comments → spelling → dead code → modernize → imports → deps → config keys), scoped to `app/`, except the modernize pass, which covers `app/` and `test/`.
- a pass word — `comments` | `spelling` | `deadcode` | `modernize` | `imports` | `deps` | `configkeys` → run only that pass.
- an optional **path scope** as the last token (e.g. `deadcode app/services`, `modernize app/tools/TaskTool.java`, or just `app/channels` to sweep that subtree). Defaults to `app/`, and to `app/` plus `test/` for the modernize pass; a path under `test/` is a scope for `modernize` alone.

**Scope & the deps pass.** The comments, spelling, dead-code, modernize, and imports passes honor the path scope. The **deps pass (Phase 6) is whole-tree by nature** — it analyzes `build.gradle.kts` against usage everywhere — so it runs **only when the scope is the full production tree**: an empty/default run, or an explicit `app/` / `app`. A narrower subtree scope (`app/utils`, a single file, …) runs passes 1–5 and **skips Phase 6 with a one-line note** pointing the user at `/quality deps`. Naming the pass explicitly (`/quality deps`) always analyzes the whole tree, ignoring any trailing path. The **config keys pass (Phase 7)** is whole-tree for the same reason, and follows the same rule: `/quality configkeys` runs it, a narrower scope skips it with a one-line note.

Reject anything else with a clear message; do not guess.

**Always out of scope** (never touch): the vendored `app/com/aspose/**` blob, anything under `precompiled/` or generated, `conf/routes` semantics (read it, don't rewrite it), and the entire `frontend/` tree. The `test/` tree is read (to prove usage) and only edited when a pass legitimately requires it (e.g. a test referencing code you're modernizing), when the spelling pass renames an identifier declared there, or by the modernize pass, whose scope includes it.

---

**Phase 0 — Setup: isolated worktree + scope**

1. Create a dedicated worktree off `main` so nothing touches the primary tree (its dev server keeps running):
   ```bash
   /usr/bin/git worktree add ../jclaw-quality -b quality-sweep
   ```
   The `post-checkout` hook runs `init-worktree`, which seeds `certs/.env` with its secret. The suite runs on Gradle's test task, which binds a free port in each of its JVMs, so it shares no port with a run in another checkout.
   Do all work in `../jclaw-quality`. Establish a green baseline first (`cd ../jclaw-quality && ./gradlew test --rerun`, after the pre-run checks in AGENTS.md) so any later red is attributable to the sweep, not a pre-existing flake.
2. Resolve the **scope set**: the `.java` files under the path argument (default `app/`, and `app/` plus `test/` for the modernize pass), minus the always-out-of-scope paths above. Report the file count so the run's breadth is visible.

---

**Phase 1 — Trim verbose / redundant comments**

Goal: comments become concise; genuinely unnecessary ones are removed. This is the lowest-risk pass (comments don't affect compilation) but the **highest-judgment** one — the audit explicitly praised this codebase's comment culture ("comments explain *why*, anchored to JCLAW ticket IDs, capturing threat models and perf rationale"). Do not strip that value.

3. **Remove or tighten** — comments that restate the code (`// increment i`, `// return the result`), redundant Javadoc that only echoes the signature, commented-out dead code, stale TODOs already done, and multi-sentence preambles that could be one line. Collapse a 5-line comment that makes one point into that one line.
4. **Keep (do NOT trim)** — anything that explains *why* over *what*: threat-model notes, performance/allocation rationale, framework-quirk warnings (Play control-flow-throws, JDK bug refs, hot-path caveats), `JCLAW-xxx` ticket anchors, non-obvious invariants, and `catch (X _)` intentional-ignore justifications. When a comment's value is ambiguous, keep it.
5. Apply edits across the scope set, then verify nothing else moved: `./gradlew spotlessApply` and `./gradlew compileJava compileTestJava` (comments shouldn't break compilation — if they do, an edit strayed into code). Commit:
   ```
   docs(app): tighten verbose/redundant comments
   ```
   Report roughly how many comments were trimmed vs removed, and name any you deliberately kept despite verbosity (with why).

---

**Phase 2 — Normalize British spellings to American**

Goal: one dialect across the source prose. American is the house convention — it matches the JDK and framework vocabulary the code sits in, and the existing majority. Runs after Phase 1 so it only normalizes comment text that survived trimming.

6. **Scope: comments, Javadoc and identifiers** — in the path scope, plus identifiers declared in `test/` (test method names, helpers, locals), since a rename carries every reference with it wherever it lives. Not string literals, not config keys, not resource files.
   - **Identifiers are renamed with every reference.** In an identifier, match the listed words as camelCase or `UPPER_SNAKE` segments: `semanticNeighbours` → `semanticNeighbors`, `realisedCounts` → `realizedCounts`, `createHonoursPaused` → `createHonorsPaused`. A class rename moves its file too (`/usr/bin/git mv`).
   - **Identifiers that keep their spelling**, each named in the report with its reason:
     - the `cancelled` / `cancelling` family (`isCancelled`, `cancelledReturn`, `STREAM_CANCELLED_MSG`, `RunCancelledException`, `onCancelled`). The JDK spells it that way (`Future.isCancelled()`, `CancellationException`), and JClaw's own names follow the JDK: the operator's decision (2026-09-25). Comments still become "canceled".
     - a name that overrides or implements a JDK or library method.
     - a name that is a wire or storage contract. That covers every field and class in `models` (JPA maps a column or table name from the Java name unless `@Column`/`@Table` pins it); a field or record component Gson serializes onto the API (the name is the JSON key the SPA reads); a Play controller action or its parameters (`conf/routes` and HTTP parameters bind by name); and any name read reflectively (`getDeclaredMethod("…")`, `getDeclaredField("…")`), where a missed string only fails at run time.
   - **Frozen ArchUnit stores key on signatures.** Before renaming a member, `grep -rn` it in `archunit_store/`. A listed member's line must change in the same commit, or the frozen rule fails the suite, naming the stale line.
   - **String literals are reported, never changed.** Tests assert on message text and config keys are persisted in the DB, so a silent rewrite reddens the suite or orphans stored state. List any British spelling found in a literal and hand it to the user as a separate decision.
   - **Never touch** `LICENSE`, SPDX identifiers, third-party API names, quoted external text (a library's error strings, spec excerpts), the vendored `app/com/aspose/**` blob, or anything under `precompiled/`.

7. **Match an explicit word list — never a suffix regex.** `s/ise/ize/` is wrong: *advertise, exercise, supervise, compromise, surprise, disguise, revise, despise, improvise, enterprise, franchise, merchandise, televise, chastise, precise, concise, arise, promise, premise* are `-ise` in both dialects. Same trap for `-re` (*acre, genre, ogre*) and `-our` (*your, four, pour, tour, contour*). Grep each listed word with `grep -nw`, review every hit, then replace.

   | Class | British → American |
   |---|---|
   | `-ise` / `-isation` | normalise, serialise, deserialise, initialise, organise, optimise, sanitise, summarise, prioritise, synchronise, categorise, minimise, maximise, recognise, authorise, customise, utilise → `-ize` / `-ization`; analyse → analyze |
   | `-our` | colour, behaviour, favour, honour, neighbour, labour, flavour, rumour, endeavour → `-or` |
   | `-re` | centre, metre, fibre, theatre, calibre → `-er` |
   | doubled `-ll-` | cancelled, cancelling, labelled, labelling, modelled, modelling, travelled, travelling, signalling, marshalling, fuelled → single `-l-` |
   | `-ce` noun | defence, offence, licence, pretence → `-se`; practise (verb) → practice |
   | `-logue` | catalogue, dialogue, analogue, monologue → `-log` |
   | misc | grey→gray, artefact→artifact, whilst→while, programme→program, judgement→judgment, acknowledgement→acknowledgment, fulfil→fulfill, enrol→enroll, storey→story, sceptic→skeptic, draught→draft |

   **Looks like a hit, is not:**
   - `cancellation` and `cancellable` carry the double `l` in *both* dialects — only `cancelled` / `cancelling` change.
   - `analysis` is unchanged; only the verb `analyse` becomes `analyze`.
   - `practice` (noun) and `license` (verb) are already correct in both — only the British noun `licence` and the British verb `practise` move.
   - `programme` → `program`, but never inside a proper noun.

8. **Change the spelling and nothing else.** Do not re-hyphenate (`multi-part` → `multipart`), rewrap lines, reflow paragraphs, or fix grammar while you are in the comment. Those are separate judgments carrying their own risk, and bundling them is how a sweep silently changes meaning — an observed run turned *"skips the frame work entirely"* into *"skips the framework entirely"*, which says something different and wrong. If a comment also reads badly, report it for Phase 1 rather than fixing it here.

   Commit comments and identifiers separately, so the prose change reviews apart from the API change. After the comment edits, `./gradlew spotlessApply` and `./gradlew compileJava compileTestJava`: a compile error means an edit strayed out of a comment and into code. Commit:
   ```
   docs(app): normalize British spellings to American
   ```
   After the identifier renames, `./gradlew spotlessApply`, `./gradlew compileJava compileTestJava`, then a full `./gradlew test --rerun`. A compile only proves the references javac can see; a name bound by reflection, a route or a serializer fails at run time. A red test means a rename crossed a contract: restore it and add it to the kept list. Commit:
   ```
   refactor: rename British-spelled identifiers to American
   ```
   Report the words changed with per-word counts, the identifiers renamed and the ones kept (with reasons), plus the string-literal hits left for the user.

---

**Phase 3 — Remove dead / redundant code**

Goal: remove code **definitely** not in use. The standard is *proof of non-use*, not *absence of an obvious caller* — Play reaches a lot of code indirectly.

9. **Candidate discovery** — private methods/fields with zero references, unreferenced classes, unreachable branches, redundant local variables, dead `else`/guard arms, and duplicated helpers superseded by a shared one. Unused *imports* are handled by `spotlessApply` — don't hand-remove them.
10. **Prove non-use before proposing removal** — a symbol is only a candidate if it survives ALL of these:
   - `grep` the whole tree (app + test) for every reference, including string-literal references.
   - **Not** reachable via Play's indirection: a public method on a controller invoked by `conf/routes`; a `Model` finder / lifecycle callback; an `@OnApplicationStart` / `@Every` / `@On` job; a `@Before`/`@After`/`@Catch` interceptor.
   - **Not** loaded reflectively: `Class.forName`, `ServiceLoader`/`META-INF/services`, the `services.compression` SPI, tool/channel/harness registries (a tool wired into a registry map *looks* unreferenced but is dispatched by name).
   - **Not** a serialization/JSON/DTO field a serializer reads reflectively (Gson/Jackson), nor an entity column mapped by JPA.
   - **Not** consumed only by the frontend over an HTTP endpoint.
   - **Not** marked as a deliberate keep: a retention Javadoc, `@SuppressWarnings("unused")`, a reflection test, or a `renameKeyIfPresent` call in `DefaultConfigJob`, which stays once applied (AGENTS.md).
   If a symbol is reachable by any of these, it is **not** dead — leave it. If evidence is merely *thin* (can't find a caller but can't rule out reflection), classify it **"possibly dead — needs human confirmation"** and report it; do not remove it.
11. **Present the candidate list** (symbol, file:line, the non-use evidence) and get a quick confirmation before deleting anything. Then remove the confirmed-dead code, plus only the orphans your own deletion creates.
12. Verify: `./gradlew spotlessApply`, `./gradlew compileJava compileTestJava`, then `./gradlew test --rerun`. A compile error or a newly-red test means the code wasn't dead — restore it and reclassify. Commit:
   ```
   refactor(app): remove dead/unreachable code
   ```

---

**Phase 4 — Modernize to Java 25 idiom**

Goal: upgrade stale syntax to modern Java 25 in `app/` and `test/`, behavior-preserving. This codebase is *already* broadly modern (records, sealed hierarchies, arrow-switch, text blocks, `var`, pattern-`instanceof`, `_` are pervasive) — so target the **residue**, and never re-churn code that's already idiomatic. Measured 2026-12-21: arrow `switch` cases outnumbered colon cases 1,373 to 7 in `app/` and 282 to 21 in `test/`, and of about 3,300 multi-line for-each loops, about 360 had a body a stream replaces outright. These rules serve readability and consistency, not speed (the operator's decision, JF-1320): under a load test with JFR, stream pipelines were 0.9% of CPU samples and JClaw's hottest code was database reads, so loop shape costs a turn nothing measurable, and the hot-path exception below covers no loop measured so far.

13. **Modernization targets** (apply only where it's a clear, behavior-preserving win):
    - Anonymous inner classes → lambdas / method refs (mind the Play `Model` finder trap: `S1612` method refs on finders bind to `GenericModel` and break at runtime — keep those as lambdas).
    - Old `switch` statements → arrow `switch` expressions; add record-deconstruction patterns where a chain of `instanceof`+cast begs for it.
    - `instanceof X x` binding to drop explicit casts; unnamed `_` for ignored bindings/catch vars.
    - Verbose `StringBuilder` concatenation → **text blocks** where a multi-line literal is clearer.
    - Explicit generic types → `var` where the RHS makes the type obvious (don't `var` where it hurts readability).
    - JDK helpers over hand-rolled equivalents: `Math.clamp`, `HashMap.newHashMap`, `List/Map.of`, `String.isBlank`/`strip`, `Optional` at internal boundaries (the JCLAW-705 convention), Sequenced-Collection accessors, `StringBuilder.isEmpty()`.
    - Interface constants/utility classes → `record`s / `sealed` where a real closed hierarchy or value carrier is hiding in old class-based code.
    - **Loops that only transform → streams.** A loop whose whole body adds or puts one value into one collection (with or without an `if`), tests one condition and returns, or folds into one counter or total becomes a stream: `filter`/`map` with `toList()`, `anyMatch`/`allMatch`/`noneMatch`/`findFirst`, `count`, `mapToInt(…).sum()`, `Collectors.joining`, `groupingBy` or `toMap`. Keep what the loop promised: `toList()` is unmodifiable, so use `Collectors.toCollection(ArrayList::new)` when a caller adds to the result; `toMap` throws on a duplicate key where `put` kept the last, so pass a merge function; and `toMap` and `groupingBy` build a `HashMap` unless given `LinkedHashMap::new`, so pass it where the order mattered.
    - **Loops that stay loops.** Keep a for-each loop whose body does I/O, logs, saves or has another side effect, updates more than one thing, returns early after a side effect, throws a checked exception, changes the collection it walks, or runs on a hot path a measurement names. A stream there reads worse and allocates more, and style earns no extra memory or CPU. Never turn such a for-each loop over a collection into `forEach`.
    - **Index loops → `IntStream`.** A C-style `for (int i = 0; i < n; i++)` becomes `IntStream.range(0, n)`, with `forEach(i -> …)`, or `forEach(_ -> …)` when the index goes unused, even where its body has side effects (the operator's ruling, 2026-12-21). It stays a loop when it breaks, continues, throws a checked exception or updates several locals. One that walks a list by index only to read each element becomes a for-each loop or a stream instead.
    - `if`/`else if` chains that all test one value or type → a `switch` with patterns and `when` guards.
    - Explicit `Iterator` loops → for-each, or `removeIf` for a loop that removes as it walks.
    - A map's get, check and put → `computeIfAbsent`, `merge` or `getOrDefault`.
    - In `test/`, a modernization changes how a test reads, never what it checks: the same assertions on the same values.
    Do **not**: introduce virtual threads (opt-in, config-gated — out of scope here), change public API shapes, or "modernize" purely for style where the old form is equally clear.
14. Apply per file, `./gradlew compileJava compileTestJava` frequently (catch a bad rewrite early), then across the scope `./gradlew spotlessApply` and `./gradlew test --rerun` — a modernization that changes a test outcome changed behavior and must be reverted. Commit:
    ```
    refactor(app): modernize to Java 25 idiom
    refactor(test): modernize to Java 25 idiom
    ```
    One commit for `app/`, one for `test/`. Report the transformations by kind and count, the loops turned into streams apart from those kept, with the reason for each kept kind.

---

**Phase 5 — Tighten fully-qualified names**

Goal: an inline `java.util.Map` or `@play.mvc.Util` becomes an import plus `Map` / `Util`. Purely source-level — the compiled result must be identical — so the whole risk of this pass is binding a *different* type by accident, which still compiles. Placed before the deps pass deliberately: that pass keys candidacy on imports, so converting real usage into real imports makes its evidence sharper.

15. **Convert** an inline fully-qualified **type reference in code**: a parameter or return type (`java.util.Map<String, String>`), an annotation (`@play.mvc.Util`), a cross-package static call (`controllers.ApiAuthController.stamp(...)`), a `new` expression, a catch type. Add the import, use the simple name. `java.lang.*` needs no import at all — just drop the qualifier.
16. **Leave these alone** — each has bitten or would:
    - **String literals — never touch.** `TikaHolder` holds `"org.apache.tika.parser.pkg.RarParser"` for a `Class.forName` lookup, in a file that *also imports* `org.apache.tika.parser.Parser` — so a pattern that matches code will match the literal too. Shortening it makes the lookup fail silently, the parser exclusion is lost, and the warnings it suppresses come back. Same for `META-INF/services` entries, config keys, and logger/MDC names.
    - **Comments and Javadoc** — Phase 1's territory. `{@link java.util.Map}` stays as written.
    - **Any simple-name collision.** Two FQNs sharing a simple name in one file (`java.util.Date` / `java.sql.Date`), or one colliding with an existing import or a type in the same package. There the qualification is load-bearing: converting it changes which type binds and **may still compile**.
    - **Deliberate cross-layer qualification.** `controllers.X` called from `services` announces a layer hop that a bare class name hides. That is a judgment call, not residue — report it, do not auto-convert.
    - **Do not introduce static imports.** Turning `Foo.bar()` into `bar()` removes the receiver from the call site; that is a readability change, not a qualification change, and belongs to no pass here.
17. **Present the candidate list** (file:line, the FQN, the simple name it would become, and for anything in the "leave alone" categories why it was skipped) and get a quick confirmation before editing — some of these are judgment, not mechanics.
18. **Verify against bytecode, not only tests.** A wrong binding compiles, and an untested path will not fail the suite, so tests alone cannot clear this pass. Build before and after, then compare the disassembly with line numbers filtered — adding an import shifts every later line, so raw class-file bytes legitimately differ while the instruction stream must not:
    ```bash
    javap -p -c -cp build/classes/java/main <FQCN> | grep -vE 'LineNumberTable|^\s+line [0-9]+:' > /tmp/before.txt
    # apply the edits, ./gradlew compileJava
    javap -p -c -cp build/classes/java/main <FQCN> | grep -vE 'LineNumberTable|^\s+line [0-9]+:' > /tmp/after.txt
    diff /tmp/before.txt /tmp/after.txt   # must be empty
    ```
    Any difference means the edit changed a type reference — revert that file. Then `./gradlew spotlessApply`, `./gradlew compileJava compileTestJava`, and `./gradlew test --rerun`. Commit:
    ```
    refactor(app): use imports instead of fully-qualified names
    ```
    Report the conversions by file and count, plus every FQN deliberately left and its reason.

---

**Phase 6 — Remove dead dependencies** *(whole-tree scope only)*

**Gate:** run this pass only when the scope is the full production tree — an empty/default run, or an explicit `app/` / `app` (or a direct `deps` invocation). For any **narrower subtree scope**, do not attempt a partial dependency analysis: skip the pass and report one line — *"Deps analysis is whole-tree; skipped for this subtree scope — run `/quality deps` to sweep dependencies."*

Goal: remove `build.gradle.kts` dependencies **definitely** unused. This is the highest-risk pass — a dep can be needed at *runtime* with no compile-time import, so a dropped dep may only fail in the test suite, not `compileJava`.

19. **Enumerate** the declared dependencies (per configuration: `implementation`, `testImplementation`, `runtimeOnly`, `compileOnly`, annotation processors, and the deps the `/opt/play1` plugin contributes). For each, search app + test for imports and reflective/string usage of its packages.
20. **A dependency is a removal candidate only if** it has zero compile-time imports **and** is not a known runtime-only kind:
    - JDBC drivers (H2, Postgres), logging backends/bridges, SPI/`ServiceLoader` providers, Play 1.x plugins, Gradle plugins, annotation processors (used at build time, not imported), and anything pulled in a resource/config file (`application.conf`, `META-INF/services`).
    - Framework-provided deps: much of the stack (JPA, Play, JUnit) is transitively provided by the `play1` plugin — don't "remove" something the framework owns.
    If a dep is only *possibly* unused, classify it **"possibly unused — needs human confirmation"** and report it; do not remove it.
21. **Present the candidate list** (dependency, configuration, the zero-usage evidence, why it's not runtime-only) and get confirmation. Remove confirmed-dead deps one at a time.
22. Verify after **each** removal: `./gradlew compileJava compileTestJava` **and a full `./gradlew test --rerun`** (the runtime-only failure mode only surfaces in tests). Any red → the dep was live; restore it. `./gradlew spotlessApply`, then commit:
    ```
    build(deps): drop unused dependencies
    ```

---

**Phase 7 — Retire dead config rows** *(whole-tree scope only)*

**Gate:** whole-tree only, as Phase 6, and only where a live instance has a database: the main checkout's `data/jclaw.mv.db`. Without one, skip the pass with a one-line note.

Goal: a Config DB row no code reads is retired through `services.ConfigKeyCatalog`. Its `RETIRED` keys are deleted by `DefaultConfigJob` at boot, on this install and on every install that upgrades. The operator never manages these rows: a dead one is an internal bug, and this pass is where it is caught. `ConfigKeyCatalogConformanceTest` already makes the commit that removes a key's last reader retire it, so what this pass finds is a row older than the catalog (JF-440), or a catalog gap.

23. **Read the live key names, read-only: names, never values**, since a value can be a credential (AGENTS.md). Run a single-file SELECT with the H2 jar the live JVM loads, and let it exit: an `AUTO_SERVER` client left running takes the database port and blocks the next restart. The script and its output go in a temporary directory, never the repo:
    ```bash
    SCRATCH=$(mktemp -d)
    MAIN=$(dirname "$(/usr/bin/git rev-parse --path-format=absolute --git-common-dir)")
    H2=$(ls /opt/play1/framework/lib/h2-*.jar | head -1)
    cat > "$SCRATCH/ConfigKeys.java" <<'EOF'
    import java.sql.DriverManager;
    public class ConfigKeys {
        public static void main(String[] a) throws Exception {
            var url = "jdbc:h2:" + a[0] + "/data/jclaw;MODE=MYSQL;AUTO_SERVER=TRUE;IFEXISTS=TRUE";
            try (var c = DriverManager.getConnection(url, "", ""); var s = c.createStatement();
                 var r = s.executeQuery("SELECT config_key FROM config ORDER BY config_key")) {
                while (r.next()) System.out.println(r.getString(1));
            }
        }
    }
    EOF
    java -cp "$H2" "$SCRATCH/ConfigKeys.java" "$MAIN" > "$SCRATCH/live-keys.txt"
    ```
24. **Match each name against the catalog**, the way `ConfigKeyCatalog.isRead` does: a line is an exact key, or a pattern whose `*` is any non-empty run. The two known cases at the top fail the run if the matcher is wrong, so a broken match cannot report every row as read:
    ```bash
    python3 -I - "$SCRATCH/live-keys.txt" app/services/ConfigKeyCatalog.java <<'EOF'
    import re, sys
    src = open(sys.argv[2], encoding="utf-8").read()
    def block(name):
        body = re.search(r'static final String %s = """\n(.*?)"""' % name, src, re.S).group(1)
        return [l.strip() for l in body.splitlines() if l.strip()]
    read, retired = block("READ"), set(block("RETIRED"))
    rx = re.compile("|".join(".+".join(re.escape(p) for p in l.split("*")) for l in read))
    is_read = lambda k: rx.fullmatch(k) is not None
    assert is_read("chat.maxToolRounds") and is_read("jtokkit.safetyMultiplier.openrouter.vendor/model-1")
    assert not is_read("chat.compaction.onToolRound")
    for key in (l.strip() for l in open(sys.argv[1]) if l.strip()):
        if key in retired: print("retired, deleted at the next boot:", key)
        elif not is_read(key): print("unread:", key)
    EOF
    ```
    No `unread:` line ends the pass: report "every live config row is read".
25. **Prove each unread key dead before proposing it**:
    - `/usr/bin/git grep -n -F '<key>' -- app test frontend conf sidecar skills`, and the same for its last one or two segments, since a family is built at run time (`"provider." + name + ".paymentModality"`). A hit that reads the key is a **catalog gap**, not a dead row: its fix is a `READ` line, plus an extension of `ConfigKeyCatalogConformanceTest` when its scan missed that way of reading.
    - `/usr/bin/git log -S'<key>' --format='%h %ad %s' --date=short` finds the commit that removed its last reader. That commit is the evidence: name it.
    - A rename source (an old name in a `renameKeyIfPresent` call) is not a dead row: the boot job moves it.
    - If the evidence is thin, classify it **"possibly dead — needs human confirmation"** and leave it.
26. **Present the list** (key, verdict: dead / catalog gap / possibly dead, and the commit or the code site behind it), never a value, and get confirmation.
27. **Apply in the worktree.** A dead key goes on `RETIRED` (exact keys only, sorted), and a gap goes on `READ`. **Never delete a row by SQL or through the config API**: a catalog retirement reaches every install, and a hand delete reaches only this one. Run `./gradlew test --rerun --tests ConfigKeyCatalogConformanceTest --tests ConfigKeyCatalogTest --tests ConfigServiceTest`, then commit:
    ```
    fix(config): retire config keys no code reads
    ```
28. Report the retired keys with their evidence, and that their rows go at the instance's next restart, which needs the operator's yes (AGENTS.md).

---

**Phase 8 — Validate & report**

29. Final gate from the worktree: `cd ../jclaw-quality && ./gradlew spotlessApply && ./gradlew test --rerun`, redirected to a file. Green is exit 0 with no `<failure` or `<error` in `build/test-results/test/TEST-*.xml`, and as many reports as test classes (`ls test/*Test.java | wc -l` at the time of the run).
    - **Env-flake guard:** if a broad batch of *unrelated* controller/functional tests fails (401s, FK violations, `awaitCommitted` timeouts), that's the known live-app / load interference (the primary tree's dev server adds load) — confirm no other suite ran beside it (the pre-run checks in AGENTS.md) and re-run once; don't chase it as a real failure.
30. Summarize per pass: comments trimmed/removed (+ any kept-despite-verbosity), British spellings normalized (per-word counts, identifiers renamed and kept with reasons, and the string-literal hits left for the user), dead-code symbols removed (+ any "possibly dead" left for the human), modernizations by kind, fully-qualified names converted to imports (+ every FQN deliberately left and why), deps dropped (+ any "possibly unused" left) **or the "skipped — subtree scope" note**, and config keys retired or added to `READ` (+ any "possibly dead" left) — plus the worktree path (`../jclaw-quality`), branch (`quality-sweep`), the per-pass commit hashes, and the final test result. Leave the branch for the user to review and merge or `/deploy`. **If no pass produced a commit** (e.g. an already-clean subtree, as `app/utils` is post-audit), say so plainly and remove the empty worktree (`/usr/bin/git worktree remove ../jclaw-quality`) rather than leaving an empty branch to review.

---

**Hard rules**
- **Proof, not guesswork.** Remove code or a dependency only when non-use is *proven* against Play's indirection (routes, reflection, SPI, lifecycle, serialization, frontend). Anything merely-probably-unused is reported as "needs human confirmation," never removed.
- **Confirm before the destructive passes.** Present the dead-code, dead-dep and dead-config-key candidate lists with evidence and get a quick OK before deleting; comments, spelling, and modernization apply directly (they're behavior-preserving and git-revertable) but are still reported.
- **Every pass is behavior-preserving and gated.** `spotlessApply` + `compileJava`/`compileTestJava` after every pass; a full `./gradlew test --rerun` after the dead-code, modernization, and dependency passes. Red means the change wasn't safe — revert it, don't force it.
- **Always `spotlessApply` before each commit** — the pre-push gate rejects import-order drift, and these passes (especially dead-code and modernization) churn imports.
- Work in the `../jclaw-quality` worktree only; never edit the primary working tree. **Never `git push`, and never merge on your own**: the branch lands on the user's word, as AGENTS.md Policy says (rebase onto `main`, then `./jclaw.sh land quality-sweep` from the main checkout); `/deploy` never merges it. Once the user's merge has landed and `main` contains the branch tip, remove the worktree and the branch in the same turn without asking: `/usr/bin/git worktree remove ../jclaw-quality` (never `--force`, so uncommitted work stops it) and `/usr/bin/git branch -d quality-sweep` (never `-D`). Before an unmerged sweep's worktree goes, ask.
- **The spelling pass changes spelling, nothing else.** Comments, Javadoc and identifiers, with every reference renamed — except the `cancelled` family (JDK vocabulary), overrides of JDK or library methods, and names that are a wire or storage contract (`models`, Gson-serialized fields, controller actions and their parameters, reflective lookups). Never string literals (tests assert on them, config keys persist), and never bundled with re-hyphenation, rewrapping, or grammar edits. Match an explicit word list, never an `-ise`/`-our`/`-re` suffix regex.
- **Config rows retire through `ConfigKeyCatalog.RETIRED` only**, never by SQL or the config API, and the live database is read for key names alone: never print a value.
- **Preserve the "why".** Keep threat-model, perf, framework-quirk, and `JCLAW-xxx`-anchored comments even when terse trimming is tempting; only *what*-restating and dead-commented code go.
- **Don't over-modernize.** No virtual-thread introduction, no public-API reshaping, no style-only rewrites of already-idiomatic code, no stream for a for-each loop whose body does more than transform (index loops follow their own rule), and keep the known Java-25 traps in mind (`S1612` method-refs on Play finders stay lambdas).
- One commit per pass, each independently revertable. Never run an interactive `jshell` to "probe" — it blocks on stdin and orphans; use `./gradlew compileJava`.
