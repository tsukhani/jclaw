---
name: quality
description: "Source-quality sweep of app/ in an isolated worktree: comments, American spelling, dead code, Java 25 idiom (test/ too), imports, unused dependencies, dead config keys. Behavior-preserving and tested; confirms before removing code, dependencies or keys."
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

13. **Modernization targets** (apply only where it's a clear, behavior-preserving win). A rule marked JF-1331 is the operator's ruling of 2026-12-24 on a contested idiom, and each idiom tool epic JF-1429 adds is set to follow it:
    - Anonymous inner classes → lambdas or method references, except where an exclusion below keeps a lambda.
    - Old `switch` statements → arrow `switch` expressions; add record-deconstruction patterns where a chain of `instanceof`+cast begs for it.
    - **A switch over an enum or a sealed type of JClaw's own lists every case, with no `default`** (JF-1331). A switch expression or a pattern switch with no `default` fails to compile once a constant or a permitted type is added, so the compiler names every switch to update, and a `default` hides them. An arrow switch statement over an enum compiles with a case missing, so the compiler says nothing there: `SwitchCasesConformanceTest` fails one, as it does a `default` (JF-1435). Constants a statement ignores get a case with an empty body.
    - **A switch over a JDK or library enum or sealed type keeps its `default`** (JF-1435): a bump that adds a constant or a subtype would otherwise fail the compile, or have a statement ignore it silently. `SwitchCasesConformanceTest` passes these over.
    - `instanceof X x` binding to drop explicit casts; unnamed `_` for ignored bindings/catch vars.
    - **Text blocks, in `app/` and `test/` alike** (JF-1331): a multi-line literal built by concatenation or a `StringBuilder` becomes a text block, and Error Prone's `StringConcatToTextBlock` fails either tree's compile on one (JF-1431). Its fix turns `\r\n` into a bare line break, so a literal that needs the carriage return ends each line of the text block in `\r`. That check misses a literal whose source lines are not the string's own lines, which only Sonar's S6126 reports, after the landing: write it as a text block too, with a `\` at the end of each source line that is not a line of the string (JF-1436). A string with no newline stays a plain literal, which is why OpenRewrite's `UseTextBlocks` with its defaults, which converts those too, stays off.
    - **`var` only where the type is obvious** (JF-1331): where the right-hand side names the type, as a constructor call or a cast does. Error Prone's `Varifier` finds that narrow form and fails the compile on it (JF-1431). With `var`, a static factory such as `Map.of` or `List.of()` infers its type arguments without the declaration's target type, so name them on the call (`Map.<String, Object>of(…)`) where the inferred type would differ. `var` everywhere (OpenRewrite's `UseVar`, Sonar S6212) and no `var` with primitives (Error Prone's `VarWithPrimitive`) stay off: they pull in opposite directions, and each would rewrite thousands of lines that read well today (`UseVar` 2,151 sites in `app/`, `VarWithPrimitive` 676).
    - **No rule on `final` for locals** (JF-1331): a sweep neither adds nor removes it. It changes no behavior, and the tools disagree, so OpenRewrite's `FinalizeLocalVariables` (9,788 sites in `app/`) and Error Prone's `UnnecessaryFinal` (135) both stay off.
    - JDK helpers over hand-rolled equivalents: `Math.clamp`, `HashMap.newHashMap`, `List/Map.of`, `String.isBlank`/`strip`, Sequenced-Collection accessors (except on `JsonArray`, below), `StringBuilder.isEmpty()`.
    - **`Optional` only as a return type** (JF-1331): an internal method returns it in place of `null` (the JCLAW-705 convention), and no parameter or field holds one. An `Optional` parameter has three states (null, empty, present) where a nullable one has two. Sonar's S3553 and S9404 (no `Optional` of a collection, where an empty one already says none) stay off, as nothing checks for them before Sonar does, and the 3 parameters and 4 fields already in `app/` stay (JF-1436).
    - Interface constants/utility classes → `record`s / `sealed` where a real closed hierarchy or value carrier is hiding in old class-based code. **Sonar S6206 is the only record rule** (JF-1331): it reports a class whose private final fields, single constructor and getters a record replaces, and `app/` already declares about 1,500 records, so no wider rule is needed.
    - **Interface-typed locals are not adopted** (JF-1331): a local declared `ArrayList` stays `ArrayList`, so OpenRewrite's `UseCollectionInterfaces` stays off. A local is no API, and Sonar S1319 already judges the types in signatures.
    - **Flexible constructor bodies (JEP 513)** (JF-1331): a check on the arguments that follows `super(…)` or `this(…)` moves ahead of it, so a bad argument fails before the superclass constructor runs (Sonar S8433). An argument computed inside `super(…)` stays there: pulling it out into a local first (OpenRewrite's `ExtractExplicitConstructorInvocationArguments`, 35 sites in `app/`) adds lines and changes nothing.
    - **No `Locale` argument for its own sake** (JF-1331): the operator ruled that the JVM's default locale is pinned to `Locale.ROOT` at boot (JF-1434), not passed at each call, so `formatted()` and `toLowerCase()` take none, and Error Prone's `DefaultLocale` and `StringCaseLocaleUsage` stay off (they flag 807 `formatted()` calls and 97 `toLowerCase()` calls in `app/`). A call that already passes `Locale.ROOT` keeps it, since it matches the pin. A date pattern that shows a weekday or month in full (`EEEE`, `MMMM`) or a time zone's short name (`z`) passes `Locale.ENGLISH`: `ROOT` has no full names and few zone names, and writes `Sun`, `Dec` and `GMT-05:00`.
    - **Loops that only transform → streams.** A loop whose whole body adds or puts one value into one collection (with or without an `if`), tests one condition and returns, or folds into one counter or total becomes a stream: `filter`/`map` with `toList()`, `anyMatch`/`allMatch`/`noneMatch`/`findFirst`, `count`, `mapToInt(…).sum()`, `Collectors.joining`, `groupingBy` or `toMap`. Keep what the loop promised: `toList()` is unmodifiable, so use `Collectors.toCollection(ArrayList::new)` when a caller adds to the result; the compile refuses `Collectors.toSet()` and a `toMap` with no map supplier (JF-1432), so write `toUnmodifiableSet()` or `toUnmodifiableMap(…)`, or name the collection a caller changes; `toMap` throws on a duplicate key where `put` kept the last, so pass a merge function; and `toMap` and `groupingBy` build a `HashMap` unless given `LinkedHashMap::new`, so pass it where the order mattered.
    - **Loops that stay loops.** Keep a for-each loop whose body does I/O, logs, saves or has another side effect, updates more than one thing, returns early after a side effect, throws a checked exception, changes the collection it walks, or runs on a hot path a measurement names. A stream there reads worse and allocates more, and style earns no extra memory or CPU. Never turn such a for-each loop over a collection into `forEach`.
    - **Index loops → `IntStream`.** A C-style `for (int i = 0; i < n; i++)` becomes `IntStream.range(0, n)`, with `forEach(i -> …)`, or `forEach(_ -> …)` when the index goes unused, even where its body has side effects (the operator's ruling, 2026-12-21). It stays a loop when it breaks, continues, throws a checked exception or updates several locals. One that walks a list by index only to read each element becomes a for-each loop or a stream instead.
    - **`JavaIdiomConformanceTest` reports both loop rules' shapes** (JF-1424), in `app/` and `test/`: a new one fails, naming the form to write, and main's are listed in `archunit_store/java-idiom-loops`, so the sweep converts that file's lines (JF-1425) and deletes each as it goes rather than searching for them. With no types, the test passes over a for-each loop whose call might do I/O or change state, any loop whose call might throw a checked exception, and a float or double total, so a hand sweep still reads those.
    - **Index loops that step by more than 1 stay loops** (JF-1331): `IntStream.iterate` with a seed, a test and a step says what the loop header says in more words, and `JavaIdiomConformanceTest` does not flag them. The exception is a loop that slices a list into batches with `subList(i, Math.min(i + n, size))`: it becomes `list.stream().gather(Gatherers.windowFixed(n))`, which drops the bounds arithmetic. Its windows are unmodifiable copies where `subList` was a view (checked on JDK 25), so a loop that writes through its slice stays a loop.
    - `if`/`else if` chains that all test one value or type → a `switch` with patterns and `when` guards. **A tool's silence here is a threshold, not a clean tree.** Error Prone's `IfChainToSwitch` fails the compile (JF-1320) only for chains of 4 or more branches, and skips `"a".equals(s)` chains; OpenRewrite's `IfElseIfConstructToSwitch` converts only chains whose branches do not return. So the sweep still looks for shorter chains, `String.equals` chains and chains that return, and converts one where a `switch` reads better.
    - Explicit `Iterator` loops → for-each, or `removeIf` for a loop that removes as it walks.
    - A map's get, check and put → `computeIfAbsent`, `merge` or `getOrDefault`.
    - In `test/`, a modernization changes how a test reads, never what it checks: the same assertions on the same values.

    **OpenRewrite's part is one command** (JF-1433): `bin/openrewrite.sh` names each file its recipes would change, and `--fix` makes the changes ([bin/README.md](../../bin/README.md) § openrewrite.sh). Run it before the hand sweep.

    **Exclusions every idiom tool keeps.** Each idiom tool epic JF-1429 adds keeps these, and so does a hand sweep:
    - **Play `Model` finders, and lambdas passed to `Tx.run`, `SeparateTx.run` or `Tx.inOwnTransaction`, stay lambdas.** A method reference to a finder names `GenericModel`, the class that declares it, not the entity, so it compiles and throws `UnsupportedOperationException` at run time. OpenRewrite's `ReplaceLambdaWithMethodReference` wrote 8 method references into `Tx.run`, 5 of them `GenericModel::findAll` or `GenericModel::deleteAll`, so it stays off, and Sonar S1612 on such a lambda is a false positive.
    - **A collector swap keeps what the caller relied on.** `toList()` is unmodifiable, `toMap` throws on a duplicate key where `put` kept the last, and the `toUnmodifiable*` collectors reject null, as does `contains(null)` or `get(null)` on what they build, and iterate in an order that changes with each start. Error Prone Support's `CollectorMutability` fails the compile and offers `toUnmodifiable*` first, so each of its sites is a choice, made as **Loops that only transform** says.
    - **`String.format` with a `Locale` stays as it is**: `formatted()` takes no `Locale`. OpenRewrite's `StringFormatted` and Refaster's `StringRules.Formatted` already skip that form.
    - **`.get(0)` on Gson's `JsonArray` stays**: `JsonArray` is not a `List` and has no `getFirst()`. The typed tools skip it, but a grep for `.get(0)` finds it too (13 sites in `app/`, 219 in `test/`).
    - **A `ThreadLocal` is no `ScopedValue` sweep item.** A `ScopedValue` binding ends with the call that binds it and reaches no thread an executor or a raw `Thread.start()` runs (`docs/agents/wall-clock.md`), while `DangerousActionGate`'s `InheritableThreadLocal`s cross into forks on purpose, so a conversion changes which threads see the value.
    - **Preview features stay out**, such as primitive patterns (JEP 507) and stable values (JEP 502): as with `StructuredTaskScope`, a preview API would need `java.enablePreview` on the whole application.
    - **Javadoc stays `/** */`**, so Error Prone's `TraditionalJavadocToMarkdown` and OpenRewrite's `JavadocToMarkdownDocComment` stay off (`docs/agents/comments.md`).
    - **No Guava, AssertJ or Spring rewrite**, such as Refaster's `Immutable*Rules`, `PreconditionsRules` and `JUnitToAssertJRules`, or Error Prone's `ImmutableMemberCollection`: neither tree imports those libraries, so step 14 runs only Refaster's JDK-only rules (JF-1432).
    - **Off, with their measured reasons:**
      - Error Prone's `YodaCondition`: it would flip the null-safe `CONSTANT.equals(x)`.
      - Error Prone Support's `IdentityConversion` (JF-1432, the operator's decision): 47 of its 48 hits in `app/` were a `String.valueOf(text)` that makes a null text read "null", and its own fix drops the conversion and lets the null through.
      - `AddNullMarkedToClass`: JClaw marks packages `@NullMarked` in `package-info.java`, not classes (`docs/agents/nullness.md`).
      - `RedundantNullCheck`: nullness is NullAway's ground, and a check it calls redundant is often a live guard against a caller outside NullAway's scope, the reason Sonar S2589 is off too.
      - `MissingBraces`: a brace style is formatting, not idiom.
      - Error Prone Support's Picnic house-style checks, which no JClaw rule asks for: `StaticImport` (Phase 5 keeps the receiver at the call site), `LexicographicalAnnotationListing`, `LexicographicalAnnotationAttributeListing`, `LexicographicalPermitsListing`, `JUnitClassModifiers` (it wants package-private `final` test classes), `ConstantNaming`, `CanonicalAnnotationSyntax`, and `TimeZoneUsage`, which advises an injected `Clock` where `utils.AppClock` and `WallClockDisciplineTest` own the clock.

    Do **not**: introduce virtual threads (opt-in, config-gated — out of scope here), change public API shapes, or "modernize" purely for style where the old form is equally clear.
14. **Run Refaster's JDK-only rules first, on a clean tree** (JF-1432): they find rewrites no compile check looks for, such as `Optional.get()` → `orElseThrow()` and `Deque.add` → `addLast`. This is a sweep and never a gate, since it adds minutes to a compile, so `build.gradle.kts` leaves the rule runner out and this init script adds it for one run. It patches the worktree's files in place, so `/usr/bin/git diff` is its report:
    ```bash
    init=$(mktemp -d)/refaster.init.gradle
    cat > "$init" <<'EOF'
    allprojects { afterEvaluate {
        dependencyLocking.lockMode = LockMode.LENIENT
        def contrib = configurations.errorprone.dependencies.find { it.name == "error-prone-contrib" }
        dependencies.add("errorprone", "${contrib.group}:refaster-runner:${contrib.version}")
        tasks.withType(JavaCompile).configureEach {
            options.compilerArgs.remove("-Werror")
            options.errorprone.errorproneArgs.addAll("-XepPatchChecks:Refaster", "-XepPatchLocation:IN_PLACE",
                '-XepOpt:Refaster:NamePattern=^(BigDecimal|CharSequence|Class|Collection|Comparator|Deque|DoubleStream|' +
                'Equality|File|InputStream|IntStream|LongStream|Map|Null|Optional|Pattern|Primitive|RandomGenerator|' +
                'Stream|String|StringBuilder|Time)Rules.(?!.*(Immutable|Disjoint|CollectionIsEmpty|ComparatorsM|' +
                'Greatest|Least|StreamsStream|StreamsConcat|FlatMapOptional|StringsIs|Utf8|NaturalOrder|ReverseOrder|' +
                'Comparing$|RequireNonNull|Joining|NotStringIsEmpty|StringValueOf|MathClamp|WithCharset|Utc$|' +
                'EmitComment|FlatMapFlatMap)).*')
        }
    } }
    EOF
    ./gradlew -I "$init" compileJava --rerun compileTestJava --rerun --no-build-cache
    ```
    The pattern leaves out the rules that write Guava or a static import, and those whose patches changed behavior or did not compile: `MathClamp` (`Math.clamp` throws where the upper bound falls below the lower), `WithCharset` (`Files.readString` throws on malformed bytes that `new String` replaces), `Utc` (it renames the zone `Z`), `StringValueOf` (it undoes the `Objects.toString` rule above), `EmitComment` and `FlatMapFlatMap`. Read every patch as a suggestion and revert what lies outside the scope or reads worse. Then run `./gradlew spotlessApply` and the compile as two commands, since in one start javac can read a file while Spotless rewrites it; the compile names the few patches left to finish by hand, such as `("%06d").formatted(i)`.

    Then apply the rest per file, `./gradlew compileJava compileTestJava` frequently (catch a bad rewrite early), then across the scope `./gradlew spotlessApply` and `./gradlew test --rerun` — a modernization that changes a test outcome changed behavior and must be reverted. Commit:
    ```
    refactor(app): modernize to Java 25 idiom
    refactor(test): modernize to Java 25 idiom
    ```
    One commit for `app/`, one for `test/`. Report the transformations by kind and count, the loops turned into streams apart from those kept, with the reason for each kept kind.

---

**Phase 5 — Tighten fully-qualified names**

Goal: an inline `java.util.Map` or `@play.mvc.Util` becomes an import plus `Map` / `Util`. Purely source-level — the compiled result must be identical — so the whole risk of this pass is binding a *different* type by accident, which still compiles. Placed before the deps pass deliberately: that pass keys candidacy on imports, so converting real usage into real imports makes its evidence sharper. Since JF-1431, Error Prone's `UnnecessarilyFullyQualified` fails either compile on a qualified type name an import would bind to the same type, so this pass meets only what that check leaves; its fix drops a type-use annotation written inside the name (`java.time.@Nullable Instant`), so keep the annotation by hand.

15. **Convert** an inline fully-qualified **type reference in code**: a parameter or return type (`java.util.Map<String, String>`), an annotation (`@play.mvc.Util`), a cross-package static call (`controllers.ApiAuthController.stamp(...)`), a `new` expression, a catch type. Add the import, use the simple name. `java.lang.*` needs no import at all — just drop the qualifier.
16. **Leave these alone** — each has bitten or would:
    - **String literals — never touch.** `TikaHolder` holds `"org.apache.tika.parser.pkg.RarParser"` for a `Class.forName` lookup, in a file that *also imports* `org.apache.tika.parser.Parser` — so a pattern that matches code will match the literal too. Shortening it makes the lookup fail silently, the parser exclusion is lost, and the warnings it suppresses come back. Same for `META-INF/services` entries, config keys, and logger/MDC names.
    - **Comments and Javadoc** — Phase 1's territory. `{@link java.util.Map}` stays as written.
    - **Any simple-name collision.** Two FQNs sharing a simple name in one file (`java.util.Date` / `java.sql.Date`), or one colliding with an existing import or a type in the same package. There the qualification is load-bearing: converting it changes which type binds and **may still compile**.
    - **Deliberate cross-layer qualification.** `controllers.X` called from `services` announced a layer hop that a bare class name hides; since `UnnecessarilyFullyQualified` fails the compile (JF-1431), such a call is imported like any other.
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

23. **Read the live key names, read-only: names, never values**, since a value can be a credential (AGENTS.md). Run a single-file SELECT with the newest H2 jar in the Gradle cache, since the guard refuses a command that runs the fork's copy, and let it exit: an `AUTO_SERVER` client left running takes the database port and blocks the next restart. The script and its output go in a temporary directory, never the repo:
    ```bash
    SCRATCH=$(mktemp -d)
    MAIN=$(dirname "$(/usr/bin/git rev-parse --path-format=absolute --git-common-dir)")
    H2=$(ls ~/.gradle/caches/modules-2/files-2.1/com.h2database/h2/*/*/h2-*[0-9].jar | sort -V | tail -1)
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
- Work in the `../jclaw-quality` worktree only; never edit the primary working tree. **Never `git push`, and never merge on your own**: the branch lands on the user's word (rebase onto `main`, then `./jclaw.sh land quality-sweep` from the main checkout); `/deploy` never merges it. Once the user's merge has landed and `main` contains the branch tip, remove the worktree and the branch in the same turn without asking: `/usr/bin/git worktree remove ../jclaw-quality` (never `--force`, so uncommitted work stops it) and `/usr/bin/git branch -d quality-sweep` (never `-D`). Before an unmerged sweep's worktree goes, ask.
- **The spelling pass changes spelling, nothing else.** Comments, Javadoc and identifiers, with every reference renamed — except the `cancelled` family (JDK vocabulary), overrides of JDK or library methods, and names that are a wire or storage contract (`models`, Gson-serialized fields, controller actions and their parameters, reflective lookups). Never string literals (tests assert on them, config keys persist), and never bundled with re-hyphenation, rewrapping, or grammar edits. Match an explicit word list, never an `-ise`/`-our`/`-re` suffix regex.
- **Config rows retire through `ConfigKeyCatalog.RETIRED` only**, never by SQL or the config API, and the live database is read for key names alone: never print a value.
- **Preserve the "why".** Keep threat-model, perf, framework-quirk, and `JCLAW-xxx`-anchored comments even when terse trimming is tempting; only *what*-restating and dead-commented code go.
- **Don't over-modernize.** No virtual-thread introduction, no public-API reshaping, no style-only rewrites of already-idiomatic code, no stream for a for-each loop whose body does more than transform (index loops follow their own rule), and keep Phase 4's JF-1331 rulings and its exclusions (Play finders and `Tx.run` lambdas stay lambdas, among others).
- One commit per pass, each independently revertable. Never run an interactive `jshell` to "probe" — it blocks on stdin and orphans; use `./gradlew compileJava`.
