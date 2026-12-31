import "./check-home.ts";
import assert from "node:assert/strict";
import { test } from "node:test";
import { transition } from "../board.ts";
import { splitKey, storyKey } from "./keys.ts";

test("a story's key holds its repository's name and its ticket's key", () => {
  assert.equal(storyKey("leaveflow", "LF-5"), "leaveflow-LF-5");
  assert.equal(storyKey("smolvm", "GH-15"), "smolvm-GH-15");
});

test("a key splits back into the two, dashes and digits in the repository's name included", () => {
  for (const [repository, ticket] of [["leaveflow", "LF-5"], ["a", "GH-15"], ["a-gh-1", "GH-15"], ["r2-d2", "A1_B-300"]]) {
    assert.deepEqual(splitKey(storyKey(repository, ticket)), { repository, ticket });
  }
});

test("what is not a story's key does not split", () => {
  for (const key of ["", "LF-5", "GH-15", "leaveflow", "leaveflow-5", "leaveflow-LF", "leaveflow-LF-", "leaveflow-LF-5a", "leaveflow-lf-5", "Leaveflow-LF-5", "-LF-5", "1a-LF-5"]) {
    assert.equal(splitKey(key), undefined, key);
  }
});

test("the board tells a GitHub issue of a repository from a Jira story", () => {
  const sourceOf = (key: string) => transition(undefined, key, { state: "review" }, new Date())!.source;
  assert.deepEqual(["smolvm-GH-15", "leaveflow-LF-5", "GH-15", "JF-5"].map(sourceOf), ["github", "jira", "github", "jira"]);
});
