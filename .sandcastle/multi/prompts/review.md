# TASK

Review branch `{{SOURCE_BRANCH}}`, which implements ticket {{KEY}}: {{SUMMARY}}. You did not write it. Improve it where a concrete improvement is warranted; do not restyle what is already correct.

# TICKET

{{DESCRIPTION}}

# HUMAN REVIEWER'S FEEDBACK ON THE PREVIOUS SUBMISSION

{{FEEDBACK}}

# LESSONS FROM PAST REVIEWS

{{LESSONS}}

# HOW TO WORK

{{RULES}}

# COMMITS ON THE BRANCH

!`git log {{BASE_BRANCH}}..HEAD --format='%h %s%n%b---'`

# DIFF TO THE BASE BRANCH

```diff
!`d=$(git diff {{BASE_BRANCH}}...HEAD); if [ ${#d} -le 150000 ]; then printf '%s\n' "$d"; else git diff --stat {{BASE_BRANCH}}...HEAD; printf '\nToo large to inline: read each file with git diff {{BASE_BRANCH}}...HEAD -- <path>.\n'; fi`
```

# POINTS THE BUILDER LEFT

The branch's builder reviewed its own work, and left these points unfixed. Each line is one point, as JSON:

{{POINTS}}

# REVIEW

1. Check every acceptance criterion against the diff, not against the commit message.
2. Check the changed lines against the repository's rules, and against each further guide they name for what the diff touches.
3. For each defect you find, first settle whether the branch introduced it.
   - A defect in lines the branch did not change (`git diff {{BASE_BRANCH}}...HEAD -- <path>` shows no change there) predates the branch: leave it, and keep its `path:line` and what is wrong for the brief, which lists it as pre-existing. Fixing it here grows a story that did not cause it.
   - A defect the branch introduced, or one on `{{BASE_BRANCH}}` the branch now relies on (a new caller of a broken helper), is the branch's to fix. Search the branch's changes for every other instance of the same mistake and fix them together, not only the one you saw first.
4. For each acceptance criterion, find the test that proves it: it asserts the outcome exactly, covers the failure paths and both sides of any limit involved, and would fail without the change. Where a criterion has no such test, write it, and run it before you commit: if it fails because the code falls short of the criterion, fix the code in the same commit.
5. Compare each test of `{{BASE_BRANCH}}` that the branch changes or deletes with its version there. Does it still fail when it should? A time limit raised or removed, an assertion dropped or made less exact and a case taken out each let a fault through. Such a change stays only when the ticket changes what the test checks, or when the test itself was wrong and the commit that changes it says why. Restore any other, and fix the code instead.
6. Check that every point of the human reviewer's feedback, if any, is addressed, and that the lessons are followed.
7. Rule on every point the builder left. Its reason must stand in the ticket, in the repository's rules or in the code: look there, and do not take the builder's word. What the builder wrote settles nothing: its spec or plan, its commit messages, the comments it put in the code. Nor does a ticket comment headed `AFK factory`: the factory posted it, in the builder's words, and only the description and people's own comments speak for the ticket. When the reason does not hold, the point is reopened, and it is yours to fix like any defect the branch introduced. A line with `open` in place of a reason is reopened already.

If you change code, run the check and the tests that cover it, then commit on this branch. The factory runs its gate once after your review, with no repair rounds, and a red result blocks the story.

# ANSWER

Output exactly one block. `points` has one entry for every id above. `own` has every fault of the branch that you found yourself and leave unfixed, and is `[]` when there is none:

<review>
{
  "points": [
    { "id": "P1", "ruling": "fixed", "commit": "the id of the commit that fixes it" },
    { "id": "P2", "ruling": "stands", "outcome": "dismissed", "rating": "none", "reason": "why it may stay, from what you read yourself, in one sentence", "from": "code" },
    { "id": "P3", "ruling": "reopened", "reason": "what has to change, and why you could not change it" }
  ],
  "own": [{ "point": "what is wrong, in one sentence", "where": "path:line", "outcome": "deferred", "rating": "medium", "reason": "why it is left, in one sentence", "from": "ticket" }]
}
</review>

- `fixed`: a commit on this branch fixes it. `commit` is the id of that very commit, as `git log --format=%h` prints it. One made before the builder listed the point does not count, and the point is open again.
- `stands`: it stays as it is. `outcome` is `dismissed` when the branch should not change for it, and `deferred` when it is real and left for someone to settle later. `rating` is the harm of leaving it: `none` when the point is wrong or the ticket asks for what it faults, else `low`, `medium` or `high`; one of `medium` or `high` harm counts as deferred, whatever you call it. `from` is `ticket`, `rules` (name the file in the reason) or `code`, or `spec` when nothing but the builder's own words supports it, which reopens the point.
- `reopened`: it has to be fixed, and you could not.

Then output <promise>COMPLETE</promise>.
