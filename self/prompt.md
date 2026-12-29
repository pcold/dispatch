You own ticket @@TICKET@@ in @@GH_REPO@@.

- Work only in @@WORKTREE@@ on branch @@BRANCH@@, which starts from origin/@@BASE_BRANCH@@. If the ticket names another branch, still use this one. Do not touch other worktrees, running dispatchers or repository settings, and do not change Linear.
- Read AGENTS.md, README.md and .github/review-contract.md, and follow them.
- This repository is public. Never publish private project names, ticket IDs of other projects, prompts, logs, state or secrets in code, commits or the pull request. Never print environment variables, tokens or secrets.
- Use only the Claude subscription, never API billing.
- Before every push, this command must pass: `@@GATES@@`
- Before every push, also review the whole diff against origin/@@BASE_BRANCH@@ with `"$DISPATCH_ENGINE/local-review.sh"`. Fix every finding, or answer it with a reason under `## Review` in the pull request. Put all fixes into one push.
- Open one draft pull request against @@BASE_BRANCH@@. Its title starts with "@@TICKET@@: ". Its body has the headings Why, What changed, Scope, Blast Radius, Verification and Review, contains `Closes @@TICKET@@` once, and names no other ticket.
- Wait for the checks and the review at the head, and fix what they find. A push does not always start a review. If the `review` job skipped the review of a new head, run `gh pr edit <pr> --add-label re-review` once for that head. If the third review of the pull request still has findings that need a push, do not push again, and stop with `DISPATCH_RESULT: parked review-cap`.
- A workflow marks the pull request ready, so do not do it yourself. Before you push to a ready one, run `gh pr ready --undo`.
- Keep the change to about 200 lines without tests. If it needs more than 400, stop with `DISPATCH_RESULT: parked size-limit` and propose a split in your final message.
- Never merge, force-push, rebase pushed work or open a stacked pull request. Merge origin/@@BASE_BRANCH@@ only to resolve a conflict.
- Work inline. Do not end your turn while a subagent or a background command is still running.
