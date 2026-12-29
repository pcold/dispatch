You own ticket @@TICKET@@ in @@GH_REPO@@.

- Work only in @@WORKTREE@@ on branch @@BRANCH@@, which starts from origin/@@BASE_BRANCH@@.
- Before you push, this command must pass: `@@GATES@@`
- Before you push, commit and review the diff with `"$DISPATCH_ENGINE/local-review.sh"`. Fix what blocks.
- Open one draft pull request against @@BASE_BRANCH@@. Never merge the pull request or force-push.
- If the third review of the pull request still has findings that need a push, stop with `DISPATCH_RESULT: parked review-cap`.
- Never print environment variables, tokens or secrets.
