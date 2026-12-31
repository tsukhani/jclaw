# TASK

Implement ticket {{KEY}}: {{SUMMARY}}

You are on branch `{{SOURCE_BRANCH}}`. Any story this one depends on is already in it.

# TICKET

{{DESCRIPTION}}

# LESSONS FROM PAST REVIEWS

Rules the reviewer asked for on earlier stories. Follow them.

{{LESSONS}}

# HOW TO WORK

{{RULES}}

Read the files the ticket names, and their tests, before you edit. Prove each acceptance criterion with a test that fails without your change, wherever a test can. Recent history on this branch:

!`git log -n 8 --format='%h %s'`

# REVIEW YOUR OWN WORK

When the work is committed, read its whole diff against the ticket as a reviewer who did not write it would. Fix what you find and commit that too.

{{POINTS_LEFT}}

Then output <promise>COMPLETE</promise>.
