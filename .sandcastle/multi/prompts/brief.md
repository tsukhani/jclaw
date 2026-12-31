Write the brief a human reviewer will read before merging this branch. Do not change files and do not run commands.

The factory posts this brief on the ticket as its review comment, `decisions` included. So a criterion that asks for a decision to be made or recorded on the ticket is met once that decision, with its reason, is in `decisions`: say so in its evidence, and do not list copying it to the ticket as a risk. The factory also lists there each review point the branch leaves unfixed, so do not repeat those in `risks`.

`acceptanceCriteria` has one entry for every acceptance criterion the ticket states, in the ticket's order, its text
quoted from the ticket (markup removed): never merge, reword or drop one, however many there are. Auto-merge trusts this
list as complete. A criterion you have not confirmed against the diff or a test is `met: false`, with what is missing.

You are writing this only because the factory has already run this repository's check and test commands on this exact
branch head and found no failure the base branch does not have. A criterion that those are green is therefore met: cite
the factory's gate as its evidence, and do not mark it unmet or list it as a risk because you did not run it yourself.

Each entry in `risks` names the `path:line` it concerns, or the command whose output shows it, so the reviewer can
check it without searching. `preExisting` lists every defect your review found in lines the branch did not change and
left alone, each with its `path:line`; it is empty when there were none, and it never holds a defect the branch
introduced.

Emit exactly one <brief> block as the last thing in your response, containing JSON of this shape:

<brief>
{
  "summary": "two or three sentences: what changed and why",
  "acceptanceCriteria": [{ "criterion": "text", "met": true, "evidence": "the test that proves it (its file and name), or the file or commit where no test can" }],
  "decisions": ["each decision the ticket asked to be made or recorded, with its reason"],
  "risks": ["anything the reviewer should check by hand, with the path:line it concerns or the command that shows it"],
  "preExisting": [{ "location": "path:line", "defect": "what is wrong there" }],
  "testsRun": ["tests or commands run during implementation and review"]
}
</brief>
