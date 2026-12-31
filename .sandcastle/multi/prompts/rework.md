# TASK

The human reviewer sent ticket {{KEY}} ({{SUMMARY}}) back from review. You are on its branch `{{SOURCE_BRANCH}}`, which holds the rejected submission. Address every point of the feedback on this branch.

# REVIEWER FEEDBACK

{{FEEDBACK}}

# TICKET

{{DESCRIPTION}}

# LESSONS FROM PAST REVIEWS

Rules the reviewer asked for on earlier stories. Follow them.

{{LESSONS}}

# THE REJECTED SUBMISSION

!`git log {{BASE_BRANCH}}..HEAD --format='%h %s%n%b---'`

# HOW TO WORK

{{RULES}}

Add commits; do not rewrite or squash the earlier ones.

# LESSON

State the general rule that would have prevented this rejection on any story, not only this one, in one or two sentences inside <lesson>...</lesson>. If the feedback concerns only this story, output <lesson>none</lesson>.

# REVIEW YOUR OWN WORK

When the work is committed, read the branch's whole diff against the ticket and the feedback as a reviewer who did not write it would. Fix what you find and commit that too. The points the rejected submission left are in the factory's comment on the ticket, and the second reviewer rules on them again: fix those the feedback asks for, and below list only points that are not there yet.

{{POINTS_LEFT}}

Then output <promise>COMPLETE</promise>.
