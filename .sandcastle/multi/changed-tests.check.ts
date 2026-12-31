import { test } from "node:test";
import assert from "node:assert/strict";
import { commit, gitIn, newRepo } from "./check-repo.ts";
import { isTest, repairedTests } from "./changed-tests.ts";

test("a test is told by the names test runners look for, in any language, and nothing else is one", () => {
  const tests = [
    "test/SlashCommandsTest.java", "frontend/test/chat.test.ts", "tests/unit/limits.py", "src/test/java/a/B.java", "app/src/androidTest/B.kt", "App.Tests/Limits.cs", "src/__tests__/a.js",
    "frontend/tests/e2e/chat.ts", "spec/models/user.rb", "pkg/limits_test.go", "test_limits.py", "shop/tests.py", "src/a.spec.ts", "a-test.js", "lib/user_spec.rb", "src/LimitsTests.cs", "test/data/expected.json",
  ];
  const others = ["app/services/LoadTestRunner.java", "app/utils/TestJvm.java", "src/latest/a.ts", "src/contest.ts", "openspec/specs/limits.md", "docs/agents/property-tests.md", "src/attestation/a.go", "app/Manifest.java"];
  assert.deepEqual([tests.filter((f) => !isTest(f)), others.filter(isTest)], [[], []]);
});

test("a repair's tests are those the base branch has, that the repair changed or deleted, and that are not back as they were", () => {
  const repo = newRepo("repaired-tests");
  const head = () => gitIn(repo, "rev-parse", "HEAD").trim();
  commit(repo, "main", { "test/a.txt": "1", "test/b.txt": "1", "test/c.txt": "1", "test/d é.txt": "1", "test/e.txt": "1", "app/a.txt": "1" });
  // What the build changes is the reviewer's to judge, so only what a repair touches counts.
  commit(repo, "story", { "test/a.txt": "2", "test/b.txt": "2", "test/new.txt": "1" });
  const built = head();
  assert.deepEqual(repairedTests(repo, "main", built, []), []);
  commit(repo, "story", { "test/b.txt": "3", "test/c.txt": "2", "test/new.txt": "2", "app/a.txt": "2" });
  const first = head();
  commit(repo, "story", { "test/e.txt": "2" });
  gitIn(repo, "rm", "--quiet", "test/d é.txt");
  gitIn(repo, "commit", "--quiet", "-m", "delete one");
  const second = head();
  const repairs = [{ from: built, to: first }, { from: first, to: second }];
  assert.deepEqual(repairedTests(repo, "main", second, repairs), ["test/b.txt", "test/c.txt", "test/d é.txt", "test/e.txt"]);
  assert.deepEqual(repairedTests(repo, "main", second, [{ from: built, to: first }]), ["test/b.txt", "test/c.txt"]);
  // The second reviewer restores one, and the base branch moves on with another.
  commit(repo, "story", { "test/c.txt": "1", "test/a.txt": "3" });
  const reviewed = head();
  commit(repo, "main", { "test/a.txt": "4" });
  assert.deepEqual(repairedTests(repo, "main", reviewed, repairs), ["test/b.txt", "test/d é.txt", "test/e.txt"]);
});
