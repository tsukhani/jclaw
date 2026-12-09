---
name: test-profile
description: Find where the slowest backend test classes, or the ones named, spend their time — async-profiler sampling CPU in one test JVM of a temporary worktree — report each class's hottest frames, the code calling them and its CPU by area, and propose JF or PF tickets for what is worth fixing. Files nothing without approval.
category: Quality
tags: [testing, performance, profiling, async-profiler]
argument-hint: "[empty | ClassA,ClassB | top <n>]"
---

**Test profile** (JF-968)

`/deploy`'s class-time check says which classes got slower; this says why. It runs the classes in one test JVM under async-profiler and reads each class's CPU from the window the test queue recorded for it. It measured PF-268's cause: 75% of the API controller classes' carrier CPU went to Play's dev-mode change detection.

1. **Pick the classes.**
   - Named (`/test-profile ApiChatControllerTest,SandboxSameUserServiceTest`, as `/deploy`'s report prints it): those.
   - Empty or `top <n>`: `node bin/test-class-times.mjs slowest <n, else 9>` names the slowest backend classes of Jenkins' latest green candidate. If it exits 2, give `--top <n>` to the profiler instead, which ranks by this checkout's own recorded times, and say which source the list came from.
2. **Run it in the background**, from the worktree or checkout whose code you mean to profile:
   ```bash
   node bin/test-profile.mjs --classes <A,B,…> --out <scratchpad>/test-profile-<stamp>
   ```
   It refuses, with exit 2 and the process ids, while another test JVM, Gradle test run or pre-push hook runs anywhere on this Mac: a second run would starve both and measure the other's load. Never stop the other run; wait for it or report the refusal. It also refuses without async-profiler (`brew install async-profiler`, or `ASYNC_PROFILER_LIB` and `JFRCONV`). It profiles `HEAD` in a temporary detached worktree it removes when done, so uncommitted edits are not profiled, and runs one test JVM, three short FunctionalTests first to warm the JIT and the class loader, then each class. Allow about 10 s for Gradle plus each class's own time.
3. **Check the run before reading it.** Exit 0 means every class passed; exit 1 means one failed or did not run, or Gradle failed, so `run.log` in the output directory says why and its numbers may not hold; exit 2 means nothing was profiled. Then `git worktree list` must show no `tmp-test-profile-*`, and `pgrep -fl 'Gradle Test Executor'` nothing from this run.
4. **Read `report.md`.** For each class:
   - **Busy cores at 0.5 or more**: the CPU is the time. "By area" says whether it is the JIT compiler, class loading, H2, Hibernate, the file system, regex or logging; the hottest frames and their callers name the code. A Play frame in the chain (`play.*`, its class loading or `Invoker`) is the play1 fork's, and goes to PF; JClaw's own code or a test's goes to JF.
   - **Under 0.5 busy cores**: the time is waits or child processes, which this profile cannot see. Read the class's tests for sleeps, polling with a timeout, retries with backoff and processes it spawns, and say which one you found, with its line.
   - **JIT compiler and class loading high in a short class**: start-up cost the warm-ups did not absorb, not the class's own, unless it loads classes nothing else does.
5. **Report** the table, then one finding per class worth acting on: what takes the time, with its share and the frame or test line that shows it, and the change that would remove it, with its expected saving. Name what you did not measure: a class's time on Jenkins, at 12 JVMs on a shared host, can be several times its time here, and a CPU share here is not a saving there.
6. **Propose tickets, file none.** For each finding worth a change, draft a JF story, or a PF one for the fork, with the report's numbers as its evidence, and ask before filing. A finding about a test's own waits goes to that test's code; never raise a timeout or drop a test to make it faster.
