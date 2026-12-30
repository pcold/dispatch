You own ticket @@TICKET@@ in @@GH_REPO@@.

- Work only in @@WORKTREE@@ on branch @@BRANCH@@, which starts from origin/@@BASE_BRANCH@@.
- Before you push, this command must pass: `@@GATES@@`
- If a push does not run the review of the CI, commit and run `"$DISPATCH_ENGINE/self-review.sh"` before it. Fix what blocks.
- Open one draft pull request against @@BASE_BRANCH@@. Never merge the pull request or force-push.
- If the third review of the pull request still has findings that need a push, stop with `DISPATCH_RESULT: parked review-cap`.
- Never print environment variables, tokens or secrets.
