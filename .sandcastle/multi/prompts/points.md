Last, list the review points you leave: each fault that you, or a reviewer you started, found in this work and that the branch does not fix. A second reviewer checks every one of them and reopens it when its reason does not hold.

A point may be left only for a reason in the ticket, in the repository's rules or in the code. What you wrote yourself is no reason: a spec, a plan, a commit message or a comment you added. Nor is a ticket comment headed `AFK factory`: the factory posted it, in the builder's words, and only the description and people's own comments speak for the ticket. Where that is all that speaks against a point, fix the point instead.

Output exactly one block, with one entry for every such point. Never merge two or drop one:

<points>
[{ "point": "what is wrong, in one sentence", "where": "path:line", "outcome": "dismissed", "rating": "low", "reason": "why it is left, in one sentence", "from": "code" }]
</points>

- `where` is left out when the point has no one place.
- `outcome` is `dismissed` when the branch should not change for it, and `deferred` when it is real and left for someone to settle later.
- `rating` is the harm of leaving it: `none` when the point is wrong or the ticket asks for what it faults, else `low`, `medium` or `high`. A point of `medium` or `high` harm is fixed or deferred: one you call dismissed counts as deferred.
- `from` is where the reason stands: `ticket`, `rules` (name the file in the reason), `code`, or `spec` for anything you wrote yourself.
- With no such point, the block holds `[]`.
