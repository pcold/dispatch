# dispatch

Shared ticket dispatcher engine. It takes tickets from a queue file and runs each one as a headless
Claude Code session in its own git worktree, up to a fixed number at a time.

The engine contains no project settings. Each project keeps its [config](#config) in its own repository, in
`.dispatch/config.sh` on the default branch.

## Requirements

- bash 3.2 or later (macOS or Linux), `git` 2.31 or later, `jq`, `perl`, and `gh` logged in to the project's repository.
  Its token must be able to write commit statuses.
- The [skill that sessions start in](#mode). The engine does not ship it.
- For the [local review](#local-review) and the [tests](#tests) only: Node.js 22.18 or later, and `git` 2.32 or later.
- `claude` logged in with a Claude subscription. The engine removes `ANTHROPIC_API_KEY` and the other
  API and cloud billing variables before it starts a session. It cannot see an `apiKeyHelper` or an `env`
  block in Claude settings files, so do not set API credentials there.

## Usage

```bash
./dispatch.sh /path/to/machine.sh install   # create the folders and the queue, then exit
./dispatch.sh /path/to/machine.sh run       # loop until stopped
./dispatch.sh /path/to/machine.sh once      # one pass, then exit
./dispatch.sh /path/to/machine.sh status    # loop, queue and ticket states
./dispatch.sh /path/to/machine.sh cleanup ABC-12
./dispatch.sh /path/to/machine.sh hold ABC-12      # do not start or resume it
./dispatch.sh /path/to/machine.sh release ABC-12   # end the hold
```

To set up a project on a machine:

1. Commit `.dispatch/config.sh` to the default branch of the project. Start from [example/config.sh](example/config.sh).
2. Clone the project.
3. Write the [machine file](#machine-file) outside the repository. Start from [example/machine.sh](example/machine.sh).
4. Run `install`. It fetches and checks the config, and creates the folders and an empty queue. It keeps a queue and
   folders that exist.
5. If `PROMPT_FILE` is not in the repository, write the prompt.

Only one dispatcher runs per `DISPATCH_HOME`. Stop it with `kill <loop pid>`, using the pid from `status`. Sessions
keep running, and the next start collects their results. Restart it after you update the engine. To stop one
session for good, run `hold ABC-12` and then `pkill -P <ticket pid>`. Use `nohup` to keep the loop running after
you log out.

## Queue a ticket

1. Write the ticket to `$DISPATCH_HOME/tickets/ABC-12.md`. The first line is the title, which names the branch.
2. Add `ABC-12` or `12` on its own line in `$DISPATCH_HOME/queue.txt`. The first line runs first. Blank
   lines and lines that start with `#` are ignored.

If the ticket has a line such as `Blocked by: ABC-10, ABC-11`, it stays queued until each of these tickets is
finished, and then starts without further action. A blocker is finished in one of these cases:

- A pull request in `GH_REPO` is merged into `BASE_BRANCH`, and its title starts with `ABC-10:` or its branch matches
  `*/abc-10-*`. The case of the letters matters in the title but not in the branch. It does not matter who opened it.
  - A merge into another branch, such as the parent in a stack, does not count, because new tickets start from
    `BASE_BRANCH`.
  - The engine looks at the 200 most recently updated merges. It finds an older one only if the branch starts with
    `<BRANCH_PREFIX>/abc-10-`, or if the title, description or comments contain `ABC-10`.
- The Linear issue is Done, or in another state of that type. This needs a [Linear API key](#linear-api-key). It
  counts even if nothing was merged into `BASE_BRANCH`, so if Linear closes issues on its own, let it do so only for
  merges into that branch.

If the Linear issue of a blocker is Canceled and nothing was merged for it, it will never be finished. The ticket is then
[parked](#parked-tickets) as `blocker-canceled:ABC-10`, so that a person can decide. Reopen the issue of the blocker, or
remove the blocker from the `Blocked by:` line in `tickets/ABC-12.md`. If the line names no other blocker, delete the
whole line, because an empty one blocks the ticket. The ticket then goes on by itself once every blocker that is left is
finished. If the session named the blocker, there is no such line to change, but a comment on the pull request lets the
ticket go on without it. If there is no pull request, run `cleanup` and add the ticket to the queue again.

The statuses `done`, `in_review` and `ready_to_merge` are not enough, because the pull request is still open. A
mention such as `Closes ABC-10` in a description is not enough either.

Text in parentheses is ignored, and `Blocked by: none` blocks nothing. A line that the engine cannot read blocks the
ticket. `status` shows what blocks a ticket after a pass has tried to start it. Tickets that are blocked or held do not
delay the ones after them.

A ticket runs on branch `<BRANCH_PREFIX>/abc-12-<title>` in `$WORKTREE_ROOT/abc-12`. If GitHub or
`git fetch` fails, the ticket stays queued and the next pass retries it. If the branch already exists locally
or on `origin`, the ticket continues from it.

| Status | Meaning |
| --- | --- |
| `running` | The session has started and its result has not been collected. |
| `waiting` | The session ended without a result, a [fix round](#fix-rounds) or [conflict round](#conflict-rounds) is queued, or an [input](#parked-tickets) of a parked ticket changed. It resumes when a slot is free. |
| `done` | The session reported a ready pull request, and the engine saw no [final `BLOCK` verdict](#review-findings) at its head. The next pass checks it. |
| `in_review` | The [ready check](#ready-check) has not passed. `status` shows what is missing. |
| `ready_to_merge` | The ready check passed. A person merges the pull request. |
| `merged` | The pull request is merged. Only `cleanup` is left to do. |
| `parked` | A rule blocks the ticket, so another attempt would fail the same way. The engine starts it again only after [one of its inputs has changed](#parked-tickets). `status` shows the reason. |
| `stuck` | The ticket could not start, the session reported a problem, or it has no resumes left. `status` shows the reason. |

[docs/workflow.md](docs/workflow.md) shows the main path, [why a ticket stopped](docs/workflow.md#why-it-stopped) and what
clears it, and a diagram of every status change.

`hold` works in every status. A running session continues, but the engine does not start or resume the ticket
until `release`.

### Pull ready issues from Linear

If you set `PULL_LABEL`, each pass also queues the issues of `LINEAR_TEAM` that are ready. This needs a
[Linear API key](#linear-api-key) that can change issues, because the move to In Progress ends the ready state. An issue
that stays ready is queued again after `cleanup`. An issue is ready if all of these are true:

- It has the label `PULL_LABEL`.
- Its state has the name `PULL_STATE`. Choose a state before In Progress.
- If you set `PULL_OWNER`, the first line of the description that starts with `Owner:` has this name. Markdown
  emphasis, text in parentheses and the case of the letters A to Z do not matter. The case of other letters, such as É,
  must match.

The names of the label and the state must match exactly. If Linear does not know one of them, no issue is ready.

A session works on the text of the issue with the permissions of `PERMISSION_MODE`. Anyone who can edit an issue with the
label can therefore give it instructions, so only use this in a team that you trust.

The engine writes `tickets/ABC-12.md` from `TICKET_TEMPLATE` and adds a `Blocked by:` line with the issues that block this
one in Linear and are not Done. One that is Canceled and not merged therefore [parks the ticket](#queue-a-ticket). The
engine then adds the ticket to the end of the queue, the most urgent and then the oldest issue first.

- It skips an issue that is in the queue, has a status, or has an open pull request. The title of that pull request must
  start with `ABC-12:`, or its branch must match `*/abc-12-*`. A pull request from a fork does not count.
- It keeps a ticket file that already exists, also one that it wrote for an earlier run, and adds no blockers to it. To
  get the current text and blockers of the issue, `hold` the ticket, delete the file and then the line in the queue, and
  `release` the ticket after the next pass has queued it again.
- To stop a queued ticket, remove the label and then the line in the queue, or use `hold`. If you only remove the line,
  the next pass adds it again.
- An issue of another team that blocks this one and is not Done, also a Canceled one, blocks the ticket until you remove
  it from the ticket file. The same applies to the text `more relations than the engine reads`, which stands for the
  relations after the first 250.
- If Linear or GitHub does not answer one of the requests, the pass queues no issue, and the next pass tries again.

## Pushes

The engine sets the upstream and the push remote of each ticket branch to the branch of the same name on `origin`. In a
session it also sets `push.default` to `simple`. A plain `git push` therefore ignores `branch.autoSetupMerge`,
`push.default` and `remote.pushDefault` of the machine. Do not set `remote.origin.push`, which git uses first.

In a session, a git hook refuses every push to `BASE_BRANCH` or to the default branch of the remote, and prints
`dispatch: refused to push to <branch>`. It also refuses every push after a [cap](#caps), if the reviews make no
[progress](#progress-of-the-reviews), and while it cannot read the reviews of the CI. This applies to the clone in
`REPO_DIR` and its other worktrees too, but only in the session. Other repositories, such as test fixtures and
submodules, are not affected. The project's own git hooks still run. A session without the hook does not start, and its
attempt ends with exit code 98.

The hook prevents mistakes. `git push --no-verify` skips it, so protect the branch on GitHub too. The hook works through
`core.hooksPath`, so install the project's git hooks in the clone and not in a session. An installer that
replaces `pre-push` in a session turns the refusal off for that ticket until its next launch. In a session,
`git rev-parse --git-path hooks` prints the engine's directory, also inside a project hook. The hooks
`post-index-change` and `reference-transaction` run only if the project had them at a launch.

### Local review

If the CI of your project uses the shared review of [pcold/actions](https://github.com/pcold/actions), the engine can
run the same review before each push of a session, so that it opens no pull request with a DEFECT that the review finds. Set
`LOCAL_REVIEW` to the path of the workflow in the repository, such as `.github/workflows/claude-review.yml`.

The same git hook then reviews the pushed commit against `origin/<BASE_BRANCH>`, after the project's own `pre-push` hook. It
takes the inputs, such as the contract and the models, from the workflow in that commit. It fetches the version of
`pcold/actions` that the workflow names and uses its prompt, model choice and verdict. If the workflow names the local path
`./.github/workflows/claude-review.yml`, as in `pcold/actions` itself, the hook uses `claude-review/` in the pushed commit
instead. The review runs through `claude -p` on the subscription, also if the CI pays for its own with API credits.

- With a DEFECT, the push is refused, and the session gets all findings. It fixes them and pushes again. Other findings are
  printed too, but do not stop the push.
- This goes on while each review finds fewer DEFECTs than the one before. Every review covers the whole diff, and gets the
  DEFECTs of the earlier ones, so that it can say which of them still stand or are back.
- Without [progress](#progress-of-the-reviews), the hook refuses every further push, and the engine parks the ticket as
  `review-cap` when the session ends, whatever it reports.
- If a DEFECT is wrong, the session commits a test that pins the behavior and says so in the commit message. The review
  reads the commits, and also the title and the description of the open pull request.
- A review that does not finish refuses the push too, but does not count. This happens if GitHub or Claude
  does not answer, if the contract does not exist, if the workflow names any other review, or if the hook cannot read the
  workflow. As inputs it reads `|` blocks and plain or quoted text on one line. It reads no expressions such as
  `${{ vars.MODEL }}`, and no `\` in double quotes.
- Each commit is reviewed once. If a push fails after its review, for example because an SSH connection was closed
  meanwhile, the next push of the same commit needs no new review.
- A review can take as long as `timeout-minutes` of the workflow, by default 25 minutes and at most 28, without any output
  of the session. Keep `STALL_TIMEOUT` above that. It also counts for `PROGRESS_TIMEOUT` and `JOB_BUDGET`, so raise them
  if a ticket needs more fix attempts. The engine raises the limit for one command of a session to 30 minutes. The whole push
  must fit into that, with the project's own `pre-push` hook, or it is stopped and its review is lost.
- `REPO_DIR` must be a full clone, neither shallow nor partial.
- `git push --no-verify` skips the review. If the session then reports a head that has not passed, the
  [ready check](#ready-check) keeps the pull request a draft. This applies from the first push of the ticket that starts a
  review, also if that review does not finish.
- When the engine opens the draft of a [parked ticket](#parked-tickets), it pushes without this review, so the draft can
  contain a DEFECT that the review found or would find. It stays a draft until the session pushes a commit that passes.

`state/ABC-12.reviews` has one line of JSON for each review, with the fields `ticket`, `time`, `head`, `verdict`, `defects`,
`model` and `findings`, and with `old` if it no longer counts. `cleanup` moves the lines to `local-reviews.jsonl`.
Compare them with [`findings.jsonl`](#review-findings) to see what only the CI found.

## Ready check

The engine tells sessions to open pull requests as drafts. When a session reports one as ready, each pass of the loop
checks it. The check passes if all of this is true:

- The pull request is open, comes from the ticket's branch, and its head is the full SHA that the session reported.
- At least one check ran at the head, and all are green, which includes neutral ones. Skipped runs do not count, so
  your CI must also run on drafts.
- Only the newest run of a check counts. Jobs with the same name in the same workflow, or in two workflows with the
  same name, are one check, as in `gh pr checks`, so an earlier failure of one can be hidden. Give the jobs of a
  matrix different names.
- Each check in `REVIEW_CHECKS` succeeded at the head. Leave it unset if the repository has no AI review.
- No [finding of the AI review](#review-findings) that blocks is open, no other review thread is unresolved, and no
  [comment of a person](#comments-of-a-person) is unanswered.
- If a [local review](#local-review) of the ticket has started, one has found no DEFECT in this head.
- The description has a complete [edge-case table](#edge-cases).
- `FINDINGS_GATE`, if it is set, exits with 0.
- GitHub reports that there is no merge conflict.

The table below shows what the engine does to a pull request in every pass, and before it queues or starts another
session. For a `parked` ticket, it does so [only in some passes](#parked-tickets). [update-docs.sh](update-docs.sh)
writes it from `PR_ACTIONS` in `dispatch.sh`. The first row that matches counts. `dispatch.log` has each change of a
pull request and each failed one, with the reason and the SHA. A failed change is tried again in the next pass.

- **Ticket** is the [status](#queue-a-ticket), or a step of the engine: `resume-queued`, `retry-queued`,
  `session-starting` or `parking`. No session starts while the change to a draft fails. `parking` is the step before a
  ticket that has a branch is parked. The steps except `session-starting` do not look for a
  merge. A later step of the same pass does, or the next pass. The engine looks for the pull request of a `queued` or
  `running` ticket only at these steps, and never for that of a `merged` one.
- **Pull request** is `unreadable` if the engine could not read the reported one, and `other-branch` if that one is from
  another branch or a fork, whatever its state. Otherwise it is `merged`, `closed`, or, if it is open, `draft` or
  `ready`. The values with `branch-` come from a search by the ticket's branch, which leaves out forks. The engine
  searches if no pull request was reported, or if the reported one is `unreadable`, `closed` or `other-branch`. If one
  was reported and the search finds no merge, the row of the reported one counts next.
  - `branch-open`: at least one is open, even if another one is merged. The action `draft` then applies to each open
    one.
  - `branch-merged`: one is merged, and none is open.
  - `branch-none`: none is open or merged.
  - `branch-unknown`: GitHub did not answer. No session starts then.
- **Check** is the first problem at the head, in the order of the table, or `pass` if there is none. It is `unreviewed`
  if a push skipped the [local review](#local-review), unless the verdict of the AI review makes it `blocked` or a
  [comment of a person](#comments-of-a-person) makes it `commented`. It is `unknown` if the engine could not read
  the checks. A merge conflict is not part of it, but of the merge state.
- **Merge state** is `mergeStateStatus/mergeable`, as GitHub reports them. The engine adds `/again` to a conflict if the
  head has had its [conflict round](#conflict-rounds), and `/capped` if the
  [progress of the reviews](#progress-of-the-reviews) or a [cap](#caps) allows none.
- **Reason** is what `status` or `dispatch.log` shows. `<detail>` is what the engine found, such as names of checks.

| Action | Meaning |
| --- | --- |
| `ready` | Mark the draft ready. The ticket becomes `in_review`, and the next pass reads the pull request again. |
| `draft` | Make the pull request a draft, unless it is one already or [a person decided that it is ready](#ready-check). If it is the reported one, the ticket becomes `in_review`. |
| `round` | Like `draft`, and then queue a [fix round](#fix-rounds). The ticket becomes `waiting`. |
| `conflict` | Like `draft`, and then queue a [conflict round](#conflict-rounds). The ticket becomes `waiting`. |
| `park` | Like `draft`, and then [park](#parked-tickets) the ticket as `review-cap`. See [Caps](#caps). |
| `wait` | Leave the pull request as it is. The ticket becomes `in_review`. |
| `confirm` | Leave the pull request as it is. The ticket becomes `ready_to_merge`. |
| `merge` | The pull request is merged already. The ticket becomes `merged`. |
| `leave` | Leave the pull request and the status as they are. |

<!-- PR_ACTIONS start: generated by update-docs.sh, do not edit -->

| Ticket | Pull request | Check | Merge state | Action | Reason |
| --- | --- | --- | --- | --- | --- |
| `done`, `in_review`, `ready_to_merge` | `merged` | any | any | `merge` | `PR #<pr> is merged` |
| `done`, `in_review`, `ready_to_merge` | `unreadable` | any | any | `leave` | `could not read PR #<pr>; see dispatch.log` |
| `done`, `in_review`, `ready_to_merge` | `other-branch` | any | any | `wait` | `PR #<pr> is not from the branch of the ticket` |
| `done`, `in_review`, `ready_to_merge` | `closed` | any | any | `wait` | `PR #<pr> is CLOSED` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `other-head` | any | `draft` | `the head is <detail>, not the reported <sha>` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `unreviewed` | any | `draft` | `the local review has not passed at <sha>` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `unlisted` | any | `wait` | `GitHub does not list the checks of the head yet` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `too-many` | any | `wait` | `more than 100 checks at the head, which the engine cannot read` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `running` | any | `wait` | `checks are still running` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | any | `*/CONFLICTING` | `conflict` | `PR #<pr> has merge conflicts` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | any | `*/CONFLICTING/capped` | `park` | `PR #<pr> has merge conflicts, and no round is left because <detail>` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `commented` | any | `round` | `unanswered comments of a person: <detail>` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `blocked` | any | `round` | `unaddressed review findings: <detail>` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `still-blocked` | any | `park` | `the review verdict is BLOCK after a fix round at this head: <detail>` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `capped` | any | `park` | `no fix round is left because <detail>` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | any | `*/CONFLICTING/again` | `draft` | `PR #<pr> still has merge conflicts after a conflict round at this head` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `no-checks` | any | `draft` | `no check has run at the head` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `unaddressed` | any | `round` | `unaddressed review findings: <detail>` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `still-unaddressed` | any | `draft` | `review findings are still open after a fix round at this head: <detail>` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `failed` | any | `draft` | `failed checks: <detail>` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `review-missing` | any | `draft` | `review checks without a success at the head: <detail>` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `threads` | any | `draft` | `unresolved review threads: <detail>` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `still-commented` | any | `draft` | `comments of a person are unanswered after a fix round at this head: <detail>` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `unread-comments` | any | `wait` | `more than 100 comments or reviews, which the engine cannot read` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `lost-findings` | any | `wait` | `the AI review counts findings, but the engine finds none in its comments` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `edge-cases` | any | `draft` | `the edge-case table is not complete: <detail>` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `edge-cases-unknown` | any | `wait` | `could not read the diff of PR #<pr>; see dispatch.log` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `findings` | any | `draft` | `the findings gate reports open findings` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `findings-unknown` | any | `wait` | `the findings gate gave no answer` |
| `done`, `in_review`, `ready_to_merge` | `draft`, `ready` | `unknown` | any | `wait` | `could not read the checks of PR #<pr>` |
| `done`, `in_review`, `ready_to_merge` | `draft` | `pass` | `*/MERGEABLE` | `ready` | `the ready check passed` |
| `done`, `in_review`, `ready_to_merge` | `draft` | `pass` | any | `wait` | `GitHub has not checked PR #<pr> for merge conflicts yet` |
| `done`, `in_review`, `ready_to_merge` | `ready` | `pass` | `CLEAN/*` | `confirm` | `PR #<pr> is ready to merge at <sha>` |
| `done`, `in_review`, `ready_to_merge` | `ready` | `pass` | any | `wait` | `the merge state of PR #<pr> is <detail>` |
| `done`, `in_review`, `ready_to_merge`, `waiting`, `stuck`, `parked`, `session-starting` | `branch-merged` | any | any | `merge` | `PR #<pr> is merged` |
| `waiting` | `branch-open` | any | any | `draft` | `a resume is queued` |
| `resume-queued` | `branch-open` | any | any | `draft` | `a resume is queued: <detail>` |
| `retry-queued` | `branch-open` | any | any | `draft` | `a retry is queued` |
| `session-starting` | `branch-open` | any | any | `draft` | `a session is about to start` |
| `parking` | `branch-open` | any | any | `draft` | `the ticket is about to be parked: <detail>` |
| `done`, `in_review`, `ready_to_merge`, `stuck`, `parked` | `branch-open` | any | any | `leave` |  |
| `done`, `in_review`, `ready_to_merge`, `waiting`, `stuck`, `parked`, `session-starting` | `branch-none`, `branch-unknown` | any | any | `leave` |  |

<!-- PR_ACTIONS end -->

- If a person marked the pull request ready, the engine does not make it a draft until somebody pushes to its branch. The
  rest of the action still happens, so a ticket can start a fix round while its pull request stays ready. After a push,
  the table applies again, for example if the review finds something at the new head.
  - The mark of a bot or a GitHub app does not count, and neither does a pull request that was opened as ready.
  - The engine recognizes its own mark, although it can have the GitHub account of that person. It cannot tell a session with
    the same account from the person. It also does not recognize its own mark after `cleanup`, if an older engine made it, if
    GitHub changed the pull request but reported an error, or if the engine was killed right after the change. All of these
    count as a person. Only if a person marks it ready within the same second as the engine, that counts as the engine.
  - If GitHub does not say who marked it or when the last push was, the pull request stays as it is, and the next pass
    asks again.
- The table also applies if a person made the pull request a draft, and if the ticket is held or blocked. To keep the
  engine from marking a draft ready, open a review thread and say in it that it must stay unresolved. Your comment starts
  one [round](#comments-of-a-person).
- The limit of 100 checks counts check runs and commit statuses together. The limit of 100 comments does not count those
  in review threads, but the limit of 100 reviews does, because GitHub counts each reply in a thread as a review.
- Branch protection can keep a draft `BLOCKED`, so that does not prevent the action `ready`. If the protection requires
  an approval, the `ready` event goes out only after somebody approves. The event does not ask for that approval.
- The repository must support draft pull requests.
- Only the actions `round` and `conflict` start a session. After `park`, a new [input](#parked-tickets) does. For any other
  problem, run `cleanup` and queue the ticket again.
- The engine never adds a label or edits the description. It pushes only to open the draft of a
  [parked ticket](#parked-tickets), and sets a commit status there. It changes between draft and ready, and it answers and
  resolves the threads of [NITs that do not block](#review-findings). So do not let your CI or review workflow start on
  `ready_for_review`, `converted_to_draft` or an event for review comments.

**Review checks.** `REVIEW_CHECKS` has check names such as `review / AI review`, with `\n` between them. `gh pr checks` lists
the names. The page of the pull request can also show the name of the workflow and the event, which do not belong to
it. Name a check that succeeds only if the review is clean at the head, and that also runs on drafts.

**Findings gate of the project.** For rules of your own, set `FINDINGS_GATE`. The engine runs
`FINDINGS_GATE <ticket> <pr> <sha>` in every pass in which the rest of the check passes, whether or not there is a merge
conflict. Exit code 0 means that all findings are addressed, 1 that some are open, which starts no fix round. Any other
code, or no end within 60 seconds, means that it could not tell, and the next pass asks again. As in a session, the
variables for API billing are removed. `logs/ABC-12.findings` has its last output.

### Edge cases

The engine tells each session to list the edge cases of every input that the change parses or matches, and to write a test
for each one, before it writes the implementation. The table goes into the description of the pull request:

```markdown
## Edge cases

| Input | Case | Expected behavior | Test |
| --- | --- | --- | --- |
| `LIMIT` in the config | empty | the default applies | `test_empty_limit` |
```

The ready check refuses the pull request in these cases:

- The description has no heading `## Edge cases`. Its case does not matter. The engine reads the description as GitHub
  shows it, so a heading or a table in an HTML comment or a code block does not count.
- The section, which ends at the next heading of level 1 or 2, has no table with rows and a column `Test` or `Tests`. For
  a change that parses and matches no input, or whose cases all have tests already, the line `None: <reason>` replaces
  the table.
- A row names no test in backticks in that column. As on GitHub, text directly below the table is a row, so put an empty
  line between them.
- A test is not in the diff between `origin/<BASE_BRANCH>` and the head. Its name must be on a line that the diff adds,
  as a whole word and with the same case. So a test that the change leaves as it is, renames or deletes does not count,
  also if its file moves. A test that moves within a file or to another one is an added line.

Write the table in Markdown. The engine counts the cells of a row, so it can refuse an HTML table with merged cells
(`rowspan` or `colspan`). A table inside a cell is part of that cell.

The engine does not check that the table has every case, that the name is that of a test, or that the test covers the case.
No session starts because of a refusal. A person can correct the description, and the next pass reads it again. If the
engine cannot read the diff in `REPO_DIR`, the pull request stays as it is. Merge conflicts come first, and the table
counts again after the conflict round. A ticket whose last session was started by an engine without this check needs no
table.

### Review findings

The engine reads the findings that the shared review of [pcold/actions](https://github.com/pcold/actions) posts. A
finding is a comment of `github-actions` that starts in bold with `NIT` or one of the `FINDING_LABELS`, such as
`**DEFECT**`. It opens a review thread. If its line is not in the diff, it is an ordinary comment instead and starts with
the place, such as `` `src/a.sh:12` **DEFECT** ``.

A finding blocks the pull request if its label is in `FINDING_LABELS`, also if its thread is outdated. By default these
are `DEFECT` and `NEEDS JUSTIFICATION`. If your project requires zero findings, add `NIT`. A finding is addressed if one
of these is true:

- Its thread is resolved. An ordinary comment has no thread, so hide it as resolved instead. For a `DEFECT`, this counts
  only if one of the last 100 commits of the pull request was made after the finding and is not a merge. This also
  applies if a later review no longer finds the problem.
- A worker has answered it. The answer is the last comment in the thread and comes from the GitHub account of the engine.
  The answer to an ordinary comment is another one with a link to it, and the newest one counts. It has one of these
  forms:
  - `🤖 dispatch: Fixed in 1a2b3c4: ...`. The commit is one of the last 100 of the pull request, is not a merge, and was
    made after the finding.
  - `🤖 dispatch: No change: <reason>`. For a `DEFECT`, it counts only if it also names such a commit.
  - `🤖 dispatch: Deferred to ABC-13: <reason>`, only for a `NIT` and only with `DEFER_NITS=1`. The session creates the
    follow-up ticket, so it needs a tool for that.

So only a commit settles a `DEFECT`: a fix, or a test that pins the disputed behavior.

The engine tells this to the sessions. It does not check that the commit fixes the finding, that the reason is good or that
the follow-up ticket exists. An answer also does not change a check of the review that failed because of the finding. Such a
check stays red until a person asks for a new review.

**Verdict.** The summary of the review ends with a verdict and its commit, such as `**Verdict: BLOCK** at 1a2b3c4`. While
the verdict at the head is `BLOCK`, it counts as an open finding of its own, and the engine does not accept the result
`ready`. Once no check is running at the head, even if none has run there, the first of these that applies happens instead
of the status `done`:

1. If there is a merge conflict and the head has had no [conflict round](#conflict-rounds), the ticket gets one.
2. If the head has had no [fix round](#fix-rounds), the ticket gets one.
3. The ticket becomes `parked` as `review-cap`. This also happens instead of a round that the
   [progress of the reviews](#progress-of-the-reviews) or a [cap](#caps) does not allow.

A new [comment of a person](#comments-of-a-person) has the same effect, but it gets a round even if the head has had one.

If the review blocks on findings other than a `DEFECT`, answers are enough only after a new review. The session answers the
findings and asks for one at the same head.

The ticket still becomes `done` if a check is running when the session ends, if GitHub does not answer or refuses the
change to a draft, or if the engine cannot read the checks or save the findings. The ready check then judges the verdict
in a later pass, if the session reported the head. While it cannot read the checks, for example because there are more
than 100, the ticket waits in `in_review`.

A thread of the review with another label must be resolved, as any other thread. If the summary of the review counts
findings that block, but the engine recognizes none of them, the action is `wait`.

**NITs that do not block.** They never start a session. If a thread of one is still unresolved when the rest of the
ready check passes and there is no merge conflict, the engine resolves it, because branch protection can require that.
If no worker had answered, it first replies that a NIT does not hold back the pull request. A failure to do so blocks
nothing, and the next pass tries again. If anyone except the review or a worker wrote the last comment in the thread,
the engine leaves it alone, and it must be resolved as any other thread.

**Log.** `findings.jsonl` in `DISPATCH_HOME` has one line for each finding that the engine has seen in a pull request that a
session reported as ready, also if it is resolved. The fields are `ticket`, `pr`, `severity`, `category`, `at` and `url`.
`category` is the tag of the review, such as `naming`. It is empty for a finding without one, or with a tag that has
other characters than the letters `a` to `z`, such as `logic-error`.

### Rules against recurring findings

If findings of one category recur, the engine files a ticket to make the build fail on that class of problem, with a
lint, a formatter, a test or a harness rule. This needs a [Linear API key](#linear-api-key) that can create issues.

- The engine counts the pull requests in `findings.jsonl` that have a finding of the category. It files the ticket once
  `RULE_AFTER_NITS` of them have a `NIT`, or `RULE_AFTER_DEFECTS` of them have a finding with another label. Several
  findings in one pull request count once.
- Findings without a category, or with the category `other`, do not count, because they are not one class of problem.
  `dispatch.sh` reads only tags of plain letters, so a finding with a tag such as `logic-error` has no category there. The
  [Kotlin port](#kotlin-port) reads these tags too.
- The ticket is a Linear issue of `LINEAR_TEAM` with the priority Urgent, and links the latest 20 findings and their pull
  requests. The engine writes it to `tickets/` and puts it on the first line of the queue.
- A category has one ticket at a time. While its issue is open, new findings do not count. The same applies for good if
  the issue is Canceled, a duplicate or deleted. Once it is Done, the count starts again with the next finding.
- If Linear refuses a request or does not answer, `dispatch.log` says so, with the reason if Linear gives one, and the
  engine tries again after an hour. It does not file a second issue if only the answer was lost.

### Fix rounds

If a finding that blocks is open once at least one check has run at the head and none is still running, and GitHub
reports no merge conflict, the engine makes the pull request a draft and resumes the session for a fix round. With a
conflict, the rules of [conflict rounds](#conflict-rounds) apply instead, unless the head has had one and the
[verdict](#review-findings) is `BLOCK`. The prompt lists all open findings at the head, also the NITs. It tells the
session to put every fix, including those for failed checks, into one push, and to ask for a new review only after that
push. If answers are enough, the session pushes nothing and reports the same head, and the next pass checks that head
again.

- Each head gets one round for its findings, and another one for each new [comment of a person](#comments-of-a-person). A
  round that has only comments leaves the head its round for findings. If findings are still open after that one, the
  pull request stays as it is and `status` shows them. If the [verdict](#review-findings) at that head is
  `BLOCK`, the engine parks the ticket instead, and `dispatch.log` has the findings.
- A ticket gets rounds as long as its reviews make [progress](#progress-of-the-reviews). `round` in the state file has
  the number of rounds and the head of the last one that had findings.
- A round waits for a slot, a hold and blockers as any other resume, and has its full number of resumes.

### Comments of a person

An unanswered comment of a person starts a fix round too, once no check is running at the head. This does not need a check
that has run. The prompt lists the comment next to the open findings. The session makes the change or answers, starts each
reply with `🤖 dispatch:`, and resolves the thread.

- The author must be the owner, a member or a collaborator of the repository, and not a bot. A comment from the account of
  the engine counts if it does not start with `🤖 dispatch:`.
- In a review thread, a comment is open until a session replies after it or somebody resolves the thread. The engine reads
  the last 20 comments of a thread.
- A comment in a resolved thread does not count, also if it is newer than the resolution. To go on there, unresolve the
  thread, or comment on the pull request.
- A comment on the pull request is open until a comment of a session has the link to it. The same applies to the text of a
  review that comments or requests changes, but the text of an approval does not count. The engine reads the last 100
  reviews, and does not mark a pull request with more of them ready.
- A hidden comment does not count, and neither does one of a review that is not submitted yet.
- Each comment gets one round at a head, which can be a [conflict round](#conflict-rounds). A new comment starts another
  round at the same head, but an edited one does not. `heard` in the state file has the head of the last round and the
  comments that were open then. If one is still open after its round, the pull request stays a draft and `status` says so.
- A new comment sets the counts of the [caps](#caps) to zero, so that they do not stop its round. This needs an answer from
  GitHub, and no round starts until then. If the comment is still open at a later head, it does not set them to zero again.
- For a parked ticket, a comment is an [input](#parked-tickets) instead.

### Conflict rounds

If GitHub reports merge conflicts and no check is running at the head, the engine makes the pull request a draft and
resumes the session for a conflict round. This does not need a check at the head, because GitHub may start none while there
is a conflict. The prompt tells the session to merge `origin/<BASE_BRANCH>` into the branch without a rebase or a
force-push, to resolve the conflicts, to run `GATES` and to push once. It also lists the open findings, so that their
fixes go into the same push.

- The rules of a fix round for slots, holds, blockers and resumes apply here too.
- Each head gets one conflict round, also if it had a fix round. If GitHub still reports conflicts at that head after
  the round, the pull request stays as it is and `status` says so. With the verdict `BLOCK` at that head, [another
  order](#review-findings) applies. `conflict` in the state file has the number of conflict rounds and the head of the
  last one.
- The engine does not decide whether the merge needs a new review. The session asks for one unless the review carried
  its verdict to the new head. The shared review of [pcold/actions](https://github.com/pcold/actions) does not carry
  it across a merge that had a conflict.

### Progress of the reviews

Fixes and full reviews go on without a person while the ticket makes progress. The engine starts no other fix round, and
the hook refuses every further push, if one of these is true. The reason of the parked ticket says which:

- A DEFECT that was already reported is back or still stands.
- The number of DEFECTs did not drop since the review before. After a review without a DEFECT, any number is a new start.
  A review of the CI is not compared with the local one that refused the same head. This happens after the engine has
  pushed that head for the draft of a [parked ticket](#parked-tickets).
- The ticket has used `REVIEW_CAP` reviews, [local ones](#local-review) and those of the CI, whatever the progress.

`status` shows the number of reviews of each ticket and its last five DEFECT counts: `reviews=3 defects=4,2,1`.

- Before each push and when it checks the pull request, the engine reads the last review of the CI from the summary
  comment of [pcold/actions](https://github.com/pcold/actions). It has the number of reviews of its pull request, so one
  that the engine missed counts, but has no DEFECT count. The reviews of another pull request of the ticket count too.
- While GitHub does not answer, no round starts and the hook refuses the push. If the engine cannot read its own record of
  the reviews, it parks the ticket instead of starting a round. A new [input](#parked-tickets) then starts a new record,
  and the damaged one stays in `state/` with the ending `.damaged` until `cleanup`.
- After a new input of a ticket that was parked as `review-cap`, the reviews so far do not count, also one that the CI
  finished since. So the ticket stays parked until GitHub answers. A review that still runs then is the first new one.
- A DEFECT of the CI is back if its review says so, or if it counts more of them than it has new comments. If the CI
  reviews the same head again, every DEFECT that it finds still stands.
- With `LOCAL_REVIEW`, the CI can add one more review after the last local one, because each push starts one by itself.
- [Self-reviews](#self-reviews) do not count, because they have limits of their own.

### Caps

Reviews and CI runs cost money, also on runners of your own. So each ticket has two caps:

- `REVIEW_CAP` is the number of [reviews](#progress-of-the-reviews), local ones and those of the CI.
- `CI_CAP` is the number of pushes from the sessions of the ticket, because a push starts one CI run. This includes the
  pushes of conflict rounds and those before the pull request is open. A git hook counts them. Another try to push the
  same head does not count again. A push that the remote rejects counts, but a dry run or one that a hook refuses does not.
  The engine does not see CI jobs that somebody starts again, or a push with `--no-verify`.

A ticket may use its caps fully. It is parked as `review-cap` when it needs more:

- A finding that blocks, the verdict `BLOCK` or a [comment](#comments-of-a-person) that has had a round at an earlier head
  would start another fix round, and the reviews make no
  [progress](#progress-of-the-reviews), or `REVIEW_CAP` or `CI_CAP` is used up.
- A merge conflict would start another conflict round, and the same applies, because that round needs a push.
- The hook has refused a push because of a cap, and the session then ends without a ready pull request. If it reports
  another [reason](#parked-tickets) to park, that one counts.
- The hook has refused a push because the last review found a DEFECT and no other one may start. This counts whatever the
  session reports.
- The [verdict](#review-findings) at the head is still `BLOCK` after its rounds.
- The session itself reports `parked review-cap`, for example because of a limit in your prompt.

The engine then makes the pull request a draft, unless [a person decided that it is ready](#ready-check), and escalates
once, as for every [parked ticket](#parked-tickets). If the engine or its hook finds a cap used up, the message also says
which one, or why there was no progress. If the engine cannot change the pull request or save the event, the next pass
tries again. To go on, raise the cap if you want, and then give the ticket a new [input](#parked-tickets), such as a
comment on its pull request. That sets both counts to zero if the reason is `review-cap`. `cleanup` also forgets both, but
the CI goes on with its own number of reviews of an open pull request.

A review and a fix within one session is no fix round of the engine. `CI_CAP` limits these, because each needs a push.

### Self-reviews

A session can review its commits before it pushes them, with `"$DISPATCH_ENGINE/self-review.sh"`. This starts a Claude
session on Opus that reviews the diff to `origin/<BASE_BRANCH>` with the rules in `REVIEW_CONTRACT`. That session may
only read, unless your Claude settings allow more. The engine tells sessions to use nothing else for this, and your
prompt says whether they must review.

With [`LOCAL_REVIEW`](#local-review), the script refuses every review, also `interrogate`, because each push already runs
one. Otherwise, it enforces these limits:

- The first review before each push always runs.
- A second one before the same push runs only if the first found something that blocks, and the diff has changed since.
  `FINDING_LABELS` says what blocks, but a `NIT` never counts here, even if it is in the list.
- A third one before the same push never runs.
- `self-review.sh interrogate` runs the skill `/interrogate`, a review by several models. It counts as one review. It runs
  only if the diff changes a file that matches `HIGH_RISK_PATHS`, and it has the `PERMISSION_MODE` of the session. The
  skill is in the same `pstack` plugin as the default [mode](#mode). The engine does not check that it is installed, and
  without it you can get a review by only one model.

`dispatch.log` has each review and each refusal with its reason. A review that fails, reports no result, or takes longer
than 25 minutes does not count. The session has no output while it waits for a review, so keep `STALL_TIMEOUT` above 25
minutes. Reviews also count toward `PROGRESS_TIMEOUT` and `JOB_BUDGET`, so raise these if needed. Uncommitted changes to
tracked files stop a review before it starts. The script cannot stop a session that reviews the diff in another way.

## Webhook

Set `DISPATCH_WEBHOOK_URL` and `DISPATCH_WEBHOOK_SECRET`, in the [machine file](#machine-file) or in the environment of
the dispatcher, to send events to a routine. The machine file has priority. The URL must start with `https://`. This needs
`curl` and the perl module `Digest::SHA`. The engine never logs the two values or passes them on to sessions, `gh`,
`NOTIFY_CMD` or `FINDINGS_GATE`.

| Event | When |
| --- | --- |
| `ready` | The ticket became `ready_to_merge`. Once for each pull request and head. |
| `merged` | The pull request is merged. |
| `stuck` | The ticket became `stuck`. `note` has the reason, which can contain text from the session. |
| `parked` | The ticket became `parked`. `note` has the [reason](#parked-tickets), and for `review-cap` and `awaiting-human` also the details that the engine has. |

The body is JSON with the strings `id`, `event`, `ticket`, `pr`, `sha` and `note`, and the number `time`, the Unix
time of the event. After a failure, events can arrive in another order, so compare `time`. `note` has at most 300
characters, and `[redacted]` for what looks like a token.

The header `X-Dispatch-Signature: t=<unix time>,v1=<signature>` has the hex HMAC-SHA256 of `<unix time>.<body>` with
the secret as the key. Compare it before you trust the body, and refuse an old time.

An event that is refused, or that finds no connection, is sent again in the next pass, except for a `ready` event if
its pull request is merged or not ready any more, or if you ran `cleanup` for its ticket. It counts as sent after a
`2xx` answer, and also if the connection ends without an answer, because it may have arrived. The same applies if
`curl` or the engine is stopped during the delivery, even before there is a connection.

## Resume and retry

- A session that reports a rule block is not resumed or retried until an input changes. See
  [Parked tickets](#parked-tickets).
- A session that exits or crashes without a result is resumed in the same worktree, up to `MAX_RESUMES` times.
  After that the ticket is `stuck`.
- The engine stops a session in these cases, and resumes it in the same way:
  - Its output has not grown for `STALL_TIMEOUT` seconds. Set this above your longest silent build or wait.
  - The ticket's local branch has not changed for `PROGRESS_TIMEOUT` seconds, even if the output grows. Set this above
    the longest time that a session needs without a commit, including its waits for CI and reviews.
  - The attempt has run for `JOB_BUDGET` seconds, even if it makes commits.
- These timers start again with each attempt. Time that the machine sleeps does not count. The loop checks them once
  per pass, also for sessions that ran while the loop was stopped.
- If Claude never started the session or no longer has it, the next attempt starts a new one. A missing worktree is created again
  from the ticket's branch.
- To retry a `stuck` ticket, for example after you fix a CI secret, add it to the queue again or restart `run`.
  Each start of `run` retries every `stuck` ticket that is not held. `once` does not.
- Both ways give the ticket its full number of resumes again. A start of `run` does so for `running` and
  `waiting` tickets too.
- When a ticket becomes `stuck`, the engine runs `NOTIFY_CMD stuck <ticket> <reason>`. For a parked ticket it runs
  `NOTIFY_CMD parked <ticket> <reason>`. `review-cap` and `awaiting-human` can have
  `: <detail>` after it. The reason can contain text from the session
  or a review, so treat it as untrusted.

A ticket that is `running`, `waiting`, `parked`, `done`, `in_review`, `ready_to_merge` or `merged` is not launched
again from the queue. `cleanup` removes its worktree and its state, so you can queue it again. It refuses to remove a
`running` ticket or a worktree with uncommitted files, and it keeps a local branch that has unpushed commits. A hold
stays after `cleanup`, so `release` the ticket before you queue it again.

## Parked tickets

A session that a rule stops ends with `DISPATCH_RESULT: parked <reason>`. The ticket is then `parked`, and `reason` in
its state file is one of these:

| Reason | Meaning |
| --- | --- |
| `review-cap` | The reviews make no [progress](#progress-of-the-reviews), or the ticket has used all the reviews or pushes that it may have. See [Caps](#caps). |
| `size-limit` | The change is larger than the project allows. |
| `nit-hold` | Only minor review findings are left, and the project does not let the session go on. |
| `awaiting-human` | A person must decide or do something first. The session writes the question after it, as `awaiting-human: <question>`. |
| `blocked-by:ABC-10` | Another ticket must be finished first. The reason names the one that the ticket waits for now. |
| `blocker-canceled:ABC-10` | A blocker is [canceled](#queue-a-ticket). Only the engine gives this reason, also to a ticket that never started. |

- Of the reasons that a session can give, the engine checks only `review-cap`, with the [caps](#caps), the
  [progress](#progress-of-the-reviews) of the reviews and the [verdict](#review-findings) `BLOCK` after a round. It tells
  the session about the reasons, and your prompt says when they apply.
- `DISPATCH_RESULT: stuck <reason>` also parks the ticket if the text after `stuck` starts with one of these reasons,
  and a space, `,`, `;`, `:` or the end of the line follows, with or without one `.` before it. With any other text, for
  example `size-limit.txt is missing`, the ticket is `stuck`.
- After `parked`, any other text counts as `awaiting-human`, with that text as the question. `result` in the state file
  keeps what the session reported.
- `blocked-by:` needs the full ID of a ticket of `LINEAR_TEAM`. Without one, it counts as other text.
- The queue and a restart of `run` refuse a parked ticket. A queue line for it is dropped, and `dispatch.log` says why.
- Each time a ticket is parked, the engine runs `NOTIFY_CMD` and sends the event `parked` once. Later passes and
  restarts do not repeat it. A parked ticket whose blocker is canceled is parked again with the new reason, and keeps its
  recorded inputs. If GitHub or Linear does not answer later, the reason stays. `status` lists the parked tickets with
  their reasons, and for `review-cap` and `awaiting-human` also with the details.
- If its pull request is merged, the ticket becomes `merged`.

The pull request of a parked ticket shows that it is parked, and why:

- Before the engine parks a ticket, it makes the open pull request of its branch a draft, unless
  [a person decided that it is ready](#ready-check). If that fails, the next pass tries again.
- If the branch has commits but never had a pull request, the engine pushes it and opens a draft. It pushes without
  force, and without the hooks of the project and the [local review](#local-review), so the draft can contain a DEFECT. The
  push does not count in `CI_CAP`. The engine does not open another draft if a person has closed the pull request.
- The commit status `dispatch/state` at the head is a failure with the reason, such as `size-limit` or
  `awaiting-human: <question>`. GitHub allows 140 characters. Everybody who can read the pull request can read it. The
  engine removes what looks like an Anthropic or GitHub token.
- When the ticket is no longer parked, or after `cleanup`, the status is a success with the text `not parked`. The
  [ready check](#ready-check) ignores this status.
- If GitHub refuses the push, the pull request or the status, the ticket is parked anyway, so that it does not keep its
  slot. The engine tries again when it checks the other inputs of the ticket, and also sets the status at a new head then.
- A branch without commits cannot have a pull request. Only `status`, `NOTIFY_CMD` and the event show such a ticket.
- The engine opens no issue for a parked ticket, on GitHub or in Linear.

When it parks a ticket, the engine records these inputs, and later compares them. If one of them is new, whatever the
reason is, the ticket becomes `waiting` and resumes with its full number of resumes. `dispatch.log` and the prompt of
the session say which one it was: `base`, `labels`, `comments`, `ready`, `approval`, `threads` or `blocker`.

| Input | What is new |
| --- | --- |
| Base | The pull request is based on another commit of `BASE_BRANCH`, because that branch was merged into it or it was rebased. A merge into `BASE_BRANCH` alone does not count, unless it contains commits of the pull request. The first pull request of the branch counts too, unless the engine opened it. |
| Labels | A person added or removed a label of the pull request. |
| Comments | A person commented on the pull request, submitted a review with comments or requested changes, or answered in a review thread. |
| Ready | A person marked the pull request ready. It [stays ready](#ready-check) when the ticket resumes. |
| Approval | A person approved the pull request. |
| Threads | A person resolved a review thread. |
| Blocker | The ticket is parked for a blocker, and every blocker is [finished](#queue-a-ticket): the one that its session named and those in its `Blocked by:` line. |

- A label change, a comment, a mark as ready, an approval or a resolved thread of a bot or a GitHub app is not an input. A
  comment that starts with `🤖 dispatch:` from the account of the engine is none either. A workflow that uses the token of
  a person counts as that person. For the base and the blocker, it does not matter who changed them.
- The author of a comment or an approval must be the owner, a member or a collaborator of the repository, so a stranger
  cannot start sessions.
- Each pass checks the blockers of every ticket that is parked for one, as it does for the tickets in the queue.
- For the other inputs and for a merge, each pass checks one parked ticket, in turn. Their number therefore does not
  change how many requests that takes. With 10 of them and the default `LOOP_SLEEP`, each is checked about every 5 minutes.
- Pushes that do not change the base, edited comments and threads that a person opens again are not inputs. The engine
  compares how many of the last 100 threads of a pull request are resolved. So it sees no change if a person resolves an
  older thread, or opens one thread and resolves another between two checks.
- The engine records the inputs when it parks the ticket, usually when it collects the result of the session. A change
  before that, for example while the loop is stopped, does not count. Add another comment then. A blocker that was
  finished before that does count.
- If a session reports the same `blocked-by:` again after the ticket resumed because that blocker is finished, the ticket is
  parked as `awaiting-human`, so that it does not run again and again.
- If GitHub does not answer, the ticket stays parked. If that happens while the engine parks it, or if an older engine
  parked it, the next check that gets an answer records the inputs.
- Without a pull request, only finished blockers or a new pull request is an input. To start the ticket again in any
  other case, commit or discard the uncommitted files in its worktree, run `cleanup` and add the ticket to the queue. It
  continues from its branch if that has unpushed commits or is on `origin`.

## Config

The config of a project is `.dispatch/config.sh` on the default branch of its repository. The engine reads it from
`origin`, not from the files that are checked out in `REPO_DIR`. A change therefore needs a pull request in the project,
and applies after the loop is stopped and started again. If `origin` does not answer at the start, the engine says so and
uses the config of its last fetch. `status`, `cleanup`, `hold` and `release` use the config that the last `run` or `once`
started with.

Only use a project whose default branch you trust, because its sessions run the code of the project and some keys name
commands. Never put a secret into the config. Settings do not come from the environment, except for the
[Linear API key](#linear-api-key) and the [webhook](#webhook).

### File format

The config and the [machine file](#machine-file) look like bash, but the engine reads them as data and never runs them.
Each line is blank, a comment that starts with `#`, or `KEY=value` without spaces around the `=`. Nothing can follow the
value, also no comment. If a key is there twice, the last line counts. The engine refuses any other line and any key that
is not in the table of the file, and says which file and line it is. A value has one of these forms:

| Form | Meaning |
| --- | --- |
| `KEY=3` | Letters, digits and `_ . / : @ % + , -`. The value can also be empty. |
| `KEY='text'` | The text as it is. It cannot contain a `'`. |
| `KEY="text"` | `$HOME`, `$REPO_DIR` and `$DISPATCH_HOME` stand for their values. In the machine file, a line can only use a key that is set above it. `\n` is a line break. Write `\"`, `\\`, `\$` and `` \` `` for the characters themselves. No other `$` or `\` is allowed. |

### Keys of the project

Paths must be absolute.

| Key | Required or default | Meaning |
| --- | --- | --- |
| `LINEAR_TEAM` | required | Linear team key, the part of a ticket ID before the dash. |
| `GH_REPO` | required | GitHub repository, as `owner/name`. |
| `PROMPT_FILE` | required | Prompt template on the machine. Unlike the config, a prompt in the repository is read from the files that are checked out in `REPO_DIR`, so pull there after it changes. |
| `GATES` | required | Command that must pass before a push. The engine puts it in the prompt and does not run it. |
| `BASE_BRANCH` | `main` | Branch on `origin` that new ticket branches start from. |
| `BRANCH_PREFIX` | `dispatch` | First part of ticket branch names. |
| `MAX_JOBS` | `1` | Maximum number of sessions at a time. |
| `SLOT_DIR` | unset | Directory of the [shared job limit](#shared-job-limit) of the machine. |
| `MACHINE_MAX_JOBS` | required with `SLOT_DIR` | Maximum number of sessions at a time of all projects with the same `SLOT_DIR`. |
| `MODEL` | `opus` | Model for every session. |
| `MODE` | `/poteto-mode` | Slash command of the skill that every session starts in. `MODE=""` turns it off. See [Mode](#mode). |
| `PERMISSION_MODE` | `bypassPermissions` | Claude permission mode. The default runs every tool without asking. |
| `BUILD_LOCK` | unset | Lock file for heavy builds. Projects on one machine can share it. |
| `LOOP_SLEEP` | `30` | Seconds between passes. |
| `STALL_TIMEOUT` | `1800` | Seconds without new session output before the session is stopped and resumed. |
| `PROGRESS_TIMEOUT` | `2400` | Seconds without a new commit on the ticket's branch before the session is stopped and resumed. |
| `JOB_BUDGET` | `3600` | Seconds that one session attempt may run before it is stopped and resumed. |
| `MAX_TURNS` | unset | Passed to `claude` as `--max-turns`. A session that reaches it ends without a result, so it is resumed. |
| `AUTO_COMPACT_WINDOW` | `200000` | Size of the context in tokens near which Claude compacts it, from `100000` to `1000000`. An empty value is an error. It overrides the auto-compact settings of the machine, except managed settings and `DISABLE_COMPACT`. Claude lowers it to the context window of the model if that is smaller. `dispatch.log` has the value of each launch. |
| `MAX_RESUMES` | `2` | How often a ticket is resumed on its own before it is `stuck`. `0` turns this off, but not the retries by a restart or the queue, or the resume of a [parked ticket](#parked-tickets). |
| `REVIEW_CAP` | `5` | How many reviews a ticket gets in total before it is parked, local ones and those of the CI. See [Progress of the reviews](#progress-of-the-reviews). |
| `CI_CAP` | `10` | How many pushes a ticket gets before it is parked. See [Caps](#caps). |
| `REVIEW_CONTRACT` | `.github/review-contract.md` | File in the project with the rules for [self-reviews](#self-reviews). |
| `HIGH_RISK_PATHS` | paths of migrations, authentication, security, Terraform and workflows | Globs, separated by spaces or `\n`. Only a diff that changes a matching file can have an `interrogate` review, and only without `LOCAL_REVIEW`. `""` turns it off. |
| `REVIEW_CHECKS` | unset | Names of the review checks that must succeed, separated by `\n`. See [Ready check](#ready-check). |
| `FINDING_LABELS` | `DEFECT`, `NEEDS JUSTIFICATION` | Labels of the AI review findings that block, separated by `\n`. Add `NIT` to require zero findings. See [Review findings](#review-findings). |
| `DEFER_NITS` | unset | `1` lets a session defer a NIT to a follow-up ticket. See [Review findings](#review-findings). |
| `RULE_AFTER_DEFECTS` | `2` | Number of pull requests with a finding of the same category, not counting NITs, after which the engine files a ticket for a rule. `0` turns this off. See [Rules against recurring findings](#rules-against-recurring-findings). |
| `RULE_AFTER_NITS` | `3` | The same for NITs. |
| `PULL_LABEL` | unset | Label of the Linear issues to queue. Unset turns this off. See [Pull ready issues from Linear](#pull-ready-issues-from-linear). |
| `PULL_STATE` | `Todo` | Name of the state that these issues must be in. |
| `PULL_OWNER` | unset | Name that the `Owner:` line of these issues must have. |
| `TICKET_TEMPLATE` | title, blank line, description | Text of the ticket file for such an issue. It must contain `@@TITLE@@` and `@@DESCRIPTION@@`, and can use `@@TICKET@@`. Start it with the title, because the first line names the branch. |
| `FINDINGS_GATE` | unset | Executable with more rules for review findings. See [Ready check](#ready-check). |
| `LOCAL_REVIEW` | required | Path of the project's review workflow in the repository, to run its review before each push. `""` turns it off. See [Local review](#local-review). |
| `NOTIFY_CMD` | unset | Executable to run when a ticket becomes `stuck` or `parked`. |

The prompt template can use `@@TICKET@@`, `@@BRANCH@@`, `@@WORKTREE@@`, `@@GH_REPO@@`, `@@BASE_BRANCH@@`
and `@@GATES@@`. The engine adds the ticket text and the `DISPATCH_RESULT` instructions after it, and the
[mode](#mode) before it.

Sessions run builds under the lock with `"$DISPATCH_ENGINE/build-lock.sh" <command>`. Without `BUILD_LOCK`
the command runs directly. The lock is `flock(2)`, so it also works with `flock <file>` on Linux. When the
session's job ends for any reason, `build-lock.sh` stops the command and releases the lock.

### Machine file

The file that you pass to `dispatch.sh` has only what differs between machines, in the same [format](#file-format). The
engine refuses it if it sets any other key, so it cannot override the config of the project. The project cannot set these
keys either.

| Key | Required or default | Meaning |
| --- | --- | --- |
| `REPO_DIR` | required | Local clone that the worktrees are created from. |
| `DISPATCH_HOME` | required | Directory for the queue, tickets, state and logs. Keep it out of git. |
| `WORKTREE_ROOT` | required | Directory for the ticket worktrees. |
| `DISPATCH_WEBHOOK_URL`, `DISPATCH_WEBHOOK_SECRET` | unset | Where to send events, and the key that signs them. See [Webhook](#webhook). |

### Shared job limit

Projects on one machine share a job limit if their configs have the same `SLOT_DIR` and `MACHINE_MAX_JOBS`. A session
then starts only if its own project is below `MAX_JOBS`, and if one of the `MACHINE_MAX_JOBS` slots is free. If no slot
is free, the pass starts no more sessions, and the next pass tries again. `status` then shows
`waits for a free slot in SLOT_DIR` for the ticket at which the pass stopped, but not for the tickets behind it, which it
did not try. The slots have no order between projects, so a project can use all of them if its `MAX_JOBS` allows it.

A slot is a `flock(2)` lock on a file in `SLOT_DIR` that the session's job holds. It is free again when the job ends,
also after a crash or a restart of the machine. If a job is killed and its session goes on without it, the slot stays in
use until that session ends. The project's engine stops such a session in its next pass.

- All dispatchers must run as the same user, and `SLOT_DIR` must be on a local disk.
- Do not delete the files in it while a session runs, and do not use a directory that the system cleans, such as `/tmp`.
- A session that started before its project had a `SLOT_DIR` has no slot. After you lower `MACHINE_MAX_JOBS`, sessions in
  the slots above it continue. In both cases, more sessions can run than the limit allows until these have ended.

### Mode

The engine puts `MODE` on the first line of every session prompt, also when it resumes a session. Do not repeat it in
the prompt template. It is one slash command without arguments, such as `/my-mode` or `/my-plugin:my-mode`.

Claude would run a session without a skill that it does not have. `run` and `once` therefore ask `claude` in `REPO_DIR`
for its commands first, and stop with a message if the skill is missing. They also stop if `claude` gives no list of
commands within 60 seconds, and `dispatch.log` then has its error output. The check takes a few seconds and uses no
tokens.

If the skill is missing, the engine first installs the plugins that `.claude/settings.json` in `REPO_DIR` enables. It adds
the marketplace of a plugin from `extraKnownMarketplaces`, installs the plugin and asks `claude` again, one plugin at a
time until the skill is there. If `MODE` names a plugin, it only tries that one. It installs for the project, which
includes the ticket worktrees, and not for the user's other projects. `dispatch.log` has the output. Each plugin
command is stopped after 300 seconds, so a start that installs plugins can take minutes. The sessions run with
the plugin, so only enable plugins that you trust.

The engine adds a marketplace only if its `source` is one of these, without other fields, because `claude` would change
the settings file for others: `github` with `repo`, `git` with a `url` that ends in `.git`, or `directory` or `file` with
an absolute `path`. The first two can also have a `ref`. Add any other marketplace yourself, once per machine.

The default skill is in the `pstack` plugin of [cursor/plugins](https://github.com/cursor/plugins). This repository's
[.claude/settings.json](.claude/settings.json) enables it and is an example for other projects. Without the plugin, set
`MODE` to a skill of your own or to `""`.

A skill or a `.claude/settings.json` of the project must be on `origin/<BASE_BRANCH>`, because new worktrees start from
there. The check sees the files that are checked out in `REPO_DIR`, so it does not notice a file that is only there. A
ticket branch that is older than the file does not have it either.

### Linear API key

To let the engine ask Linear about blockers, [pull ready issues](#pull-ready-issues-from-linear), move issues to In
Progress and file [tickets for rules](#rules-against-recurring-findings), set `LINEAR_API_KEY` in the environment of the
dispatcher to a personal API key. For blockers, a read-only key is enough. If you use one, set `RULE_AFTER_DEFECTS` and
`RULE_AFTER_NITS` to `0`, and do not set `PULL_LABEL`. `LINEAR_API_KEY` comes only from the environment, and a config or
machine file that sets it is refused. The engine then also needs `curl`. It does not log the key or pass it on to the
sessions, `gh`, `NOTIFY_CMD` or `FINDINGS_GATE`. Without the key, or if Linear does not answer, only a merged pull
request finishes a blocker, the engine does not see that one is canceled, and it files no tickets. With `PULL_LABEL`,
`run` and `once` do not start without the key.

When the engine starts a new session for a ticket, it moves the Linear issue to the first state of the type "started" in
the issue's team, which is usually In Progress. It only moves an issue forward, from a state of the type "triage",
"backlog" or "unstarted". An issue that is in progress, in review or closed stays as it is. If the move fails, for
example with a read-only key, `dispatch.log` says so and the session runs anyway. The engine does not move an issue when it
resumes a session, so it does not try a failed move again then. Without the key, it moves no issue.

## Files in `DISPATCH_HOME`

- `state/ABC-12.state` has one `key=value` line each for status, reason, attempt, resumes, pid, log, budget, progress,
  commit, worktree, branch, session, began, exit_code, result, round, conflict, heard, inputs, checked, unparked, marked,
  why, ci_reviews, shown, blocker, unblocked and edge_cases. `shown` is the last commit status that the
  engine set. `blocker` is the one that the session named, or `none`, and `unblocked` has those that were finished when
  the ticket resumed. `edge_cases` says that the prompt of the last session asked for the
  [edge-case table](#edge-cases). `heard` has the [comments of a person](#comments-of-a-person) that had a round.
  `state/ABC-12.exit` is an exit code that the loop has not collected yet. `state/ABC-12.held` marks a held ticket.
  `state/ABC-12.round` has the tasks of a fix round or conflict round that has not ended. `state/ABC-12.reviews` has the
  [local reviews](#local-review), and `state/ABC-12.ci-reviews` the [reviews of the CI](#progress-of-the-reviews).
- `logs/ABC-12-<attempt>.*` has the prompt, stream-json output and stderr of each session.
- `state/merged-prs.json` is the list of recent merges that the last pass used to check blockers.
- `findings.jsonl` is the [log of the review findings](#review-findings), and `local-reviews.jsonl` that of the
  [local reviews](#local-review) of tickets after their `cleanup`.
- `rules/<category>` is the record of the [ticket for a rule](#rules-against-recurring-findings). Keep these files,
  because they prevent a second ticket.
- `events/` has the webhook events, `.json` until they are sent and `.sent` after that. Keep the `.sent` files,
  because they prevent a second delivery.
- `push-guard/ABC-12/` has the git hooks and the git config for the ticket's sessions, which each launch restores. It also
  has `pushes` and `refused` for the [caps](#caps), and `self-reviews` and `self-review.lock` for the
  [self-reviews](#self-reviews). `cleanup` removes all of it.
- `loaded-config.sh` is a copy of the config that the last `run` or `once` started with. Changes to it have no effect on
  the next start.
- `dispatch.log` has launches, results and errors. Each start logs the checksum of `dispatch.sh`.

## Tests

```bash
bash tests/gate.sh
```

This runs `./gradlew check` and `bash tests/kotlin-suite.sh`, and stops at the first failure. If a bash file changed, it
then runs shellcheck and the bash suite, `bash tests/run.sh`. The bash files are `*.sh` in any folder and everything in
`tests/stubs` and `example`, `tests/*.graphql` and `transitions.txt`. One counts if it differs from the merge base with
`origin/main`, in a commit or only in the worktree. If git cannot compare them, the bash suite runs.

The bash suite also checks files that do not start it, such as this README, `docs/workflow.md` and `local-review.mjs`.
Run `bash tests/run.sh` yourself after you change one of these.

After a change to `PR_ACTIONS` in `dispatch.sh`, run `./update-docs.sh`. The tests fail if the README differs from it.

The bash tests replace `claude`, `gh`, `curl` and the clock with stubs. At the end, a real GraphQL parser reads every
request that the stubs got, and checks those to Linear against [tests/linear.graphql](tests/linear.graphql). The first
run installs the parser from npm into `tests/node_modules`.

CI runs the bash suite in two parallel jobs, under the runner's bash and under bash 3.2. Both ask `tests/gate.sh` first,
and succeed without the suite if no bash file changed. After a push to `main`, they compare with the commit before the
push. The check `test` passes only if both jobs do, and the [Kotlin port](#kotlin-port), which CI always tests, passes
too. Each result has its time, and each job lists its 10 slowest tests.

A test starts a loop only with `start_loop`, which stops the loop and all its descendants when the test ends, fails or is
interrupted. The run fails if a process with the temporary directory of the run in its command line is still alive after
the last test. It lists these processes and stops those in its own process group.

The tests load `.dispatch/config.sh` and the examples with the engine, which refuses unknown keys, bash code and a config
without `LOCAL_REVIEW`.

## Kotlin port

`dispatch.sh` is the engine. A Kotlin version with the same commands, messages and files replaces it step by step. Only
`install`, `status`, `hold`, `release` and `cleanup` work so far. Every command fetches and reads the config again, so
this version keeps no copy of it.

It reads some configs differently than `dispatch.sh`:

- It does not send [webhook](#webhook) events yet. It refuses a machine file that sets `DISPATCH_WEBHOOK_URL` or
  `DISPATCH_WEBHOOK_SECRET`, and ignores these variables in the environment.
- It refuses a number that does not fit in 64 bits.
- A value without quotes can have only ASCII letters, and only ASCII spaces make a line blank, in every locale.

`status` shows what GitHub, the worktrees and the records say now. Do not use it, `hold`, `release` or `cleanup` for the
tickets of a running `dispatch.sh`, because they do not see its sessions and state files.

- `status` lists the tickets of `queue.txt`, the session records, the worktrees and the open pull requests of the engine.
  A hold on Linear does not show for any other ticket, and no hold or park on Linear shows without `LINEAR_API_KEY`. A
  ticket is `unknown`, with the reason, while a part that decides its status cannot be read or has a damaged record.
  `status` does not wait for a tick. It does not show yet which ticket blocks a queued one, or which tickets are queued
  by their files only. It shows `done`, `in_review` and `ready_to_merge` from the records, but no command writes those
  yet.
- Its first lines are `tick: registered` or `tick: not registered`, and `last tick:` with a time in UTC or `never`. It
  looks for a schedule of `launchd` or `systemd` with the name of this machine file, and does not see one in a crontab.
- `hold` and `release` are recorded on the newest pull request of the ticket, or on the Linear issue if there is none.
  Without a pull request they and `cleanup` need `LINEAR_API_KEY`. The pull requests of a ticket are all with a branch of
  the engine for it, also if they are closed or the ticket has another title now.
- `hold`, `release` and `cleanup` wait while a tick or another of them runs, and say so.
- `cleanup` keeps the hold. It refuses a ticket while the end of its session is not decided, or while a part of it cannot
  be read or has a damaged record. The records stay in their comments, but those before the cleanup do not count.
- `cleanup` adds the newest local review of each commit to `local-reviews.jsonl`, with the same fields as `dispatch.sh`.
  `findings` is the text of the findings, and `time`, `verdict` and `model` are missing if the record does not have them.
  Without `LINEAR_API_KEY`, the records on the Linear issue end too, but their reviews stay only there.

It can keep the reviews, rounds, resumes, attempts, parks, holds, reported heads, ready marks and sent events of a
ticket on its pull request instead of in state files. Its account posts comments that start with "🤖 dispatch: Record of
the engine" and have one JSON record per line. The newest record of a thing wins. A ticket without a pull request has
them on its Linear issue, if `LINEAR_API_KEY` can create comments. A comment with a record that cannot be read is
damaged until someone repairs or deletes it. The commit status `dispatch/state` shows why a ticket is parked. A lock
file in `DISPATCH_HOME` makes the processes of one machine write in turn, so all of them must use the same one.

It can also read, create, update and remove the worktrees of tickets, but no command creates one yet. This needs `git`
2.38 or later. It keeps no record of a worktree. A worktree of the repository in the folder of the ticket belongs to the
engine if the ticket has a local branch, and any other folder there makes the ticket stuck. So does a deleted worktree
with commits that no branch or tag has. A merge of the base branch stops before it overwrites a file that git ignores.

It can also observe all tickets at one time and derive the status of each. A part that a reader gives no answer for
stays unknown. For this it keeps only a record of the last session of each ticket on the computer, in
`$DISPATCH_HOME/sessions`. The record stays after the session ends, because a resume needs it, until `cleanup` removes
it. With `SLOT_DIR`, a link in `$SLOT_DIR/sessions` shows these records to the other engines.

It can also decide what the end of a session means, when a session must stop and when a stuck ticket is retried, but no
command uses this yet. The record of a session holds its timers and how many resumes came before it. A ticket counts as
running, and takes a slot of its own engine, until the end of its last session is decided. Other engines count the session
only while its process runs. If a session ends without an exit code, its leftover processes are stopped first. Unlike
`dispatch.sh`, it does not give a ticket all its resumes again after a restart, and it retries a stuck ticket only when it
is queued again.

It can also decide whether the reviews of a ticket still make progress, but no command uses this yet. It applies the rules
of `dispatch.sh` to the records on the pull request, with two differences. If the verdict of the review at the head is
still BLOCK after `REVIEW_CAP` reviews, the ticket gets one more fix round and one more review, unless a DEFECT is back or
the count did not drop. And a damaged record of any kind parks the ticket, because nobody can tell whether it was a
review. The caller says when a new comment or another input starts the count again.
It can also decide the [ready check](#ready-check) and the next action of a pull request, but no command uses this yet.
A test compares its table of actions with the one in this file. The caller says whether a local review has started.
For each action it gives the steps in their order: the records to save, the draft or ready mark, the event, and the round
or the park. A step that fails ends them, and the next pass decides again. Only the withdrawal of an outdated ready event
can fail without this. The time of the last push to the branch is asked for only if a person marked the pull request
ready and the action makes it a draft. If that time is unknown, no round starts and no ticket is parked until the next
pass. The record of its own ready mark names the pull request and the time of the ready mark before it. A session that
reports ready while the verdict at the head is BLOCK, or while a comment of a person has no answer, gets its round or
parks in the same way.

It can also decide the [fix and conflict rounds](#fix-rounds), but no command uses this yet. The caller says which
sessions run and which blocker is open or canceled, and only a round asks for this.

- A round that must wait is not recorded, and the caps do not start again for it yet. The pull request becomes a draft
  as for any round. Otherwise the round is recorded before its session starts.
- A round counts as started only when a new attempt is recorded after it, so a round whose start failed is decided
  again. The same is true for the resume of a ticket that is no longer parked.
- A session that reports ready keeps its job until its end is decided. So if that is the only job, a round for a refused
  ready starts in the next pass. The engine keeps the head that it refused, even if the session reported an older
  commit.
- Unlike in `dispatch.sh`, a push by somebody else while a round waits ends the wait without a round. The new head is
  not the reported one, so the pull request stays a draft.
- If a comment of a person starts the caps again, the pushes of the ticket are forgotten before the round is recorded.

It can also decide when a ticket parks and when a [parked ticket](#parked-tickets) resumes, but no command uses this yet.
The record of the park on the pull request holds the reason, the inputs and the blocker that the session named. The caller
reads the pull request, its merge base and the blockers, and must wait for a free slot before a resume.

- The draft and the event come before the record. If the branch has commits but never had a pull request, a draft is
  opened right before the record too. If that fails, the ticket is parked anyway, and the next pass tries again. After
  that draft is opened, the caller must count the [local review](#local-review) of its head as started.
- If GitHub does not say which pull request the branch has, a ticket is not parked, and a parked one stays as it is. If
  only the merge base is unknown, the ticket parks without its inputs, and the next answer records them.
- A finished blocker resumes the ticket once. The record of the end of the park names every blocker that was finished, so
  that a session that reports one of them again is a question for a person.
- The resume makes the pull request a draft by the same rule as a round, so the ready mark of a person stays until a
  later push. Unlike in `dispatch.sh`, a ticket stays parked while the time of that push cannot be read.
- Unlike in `dispatch.sh`, a hidden or empty comment does not count, all resolved threads count and not only the last 100,
  and only the pull request that the caller read is compared. No input of a closed pull request resumes its ticket, but a
  finished blocker does. A resume that is already queued goes on after the pull request was closed, without a draft. Only
  a merge drops it.
- The prompt names the new input until a session reports ready or parks. Unlike in `dispatch.sh`, a session that reports
  `stuck` does not end this.

It can also write the prompt of a session, with the same text as `dispatch.sh` for the same inputs. No command uses this
yet.

It can also run one session in a job wrapper, as `job.sh` does, but no command uses this yet. The wrapper runs detached,
in a process group of its own, so it goes on after the process that started it ends. It writes the same exit codes: 97 if
the worktree is missing, and 98 if the session did not start, with the reason in the `.stderr` file of the session. This
differs from `dispatch.sh`:

- The names of the billing variables are part of the program, so there is no list that can be missing. Every variable
  whose name starts with `ANTHROPIC_`, `CLAUDE_CODE_USE_` or `CLAUDE_CODE_API_KEY` is kept out of the session.
- A session also does not start if `GIT_CONFIG_COUNT` or `DISPATCH_GIT_CONFIG_COUNT` is not a number, if its prompt is
  missing while `MODE` is empty, or if its job comes from a newer version of the engine.
- `build-lock.sh` and `kill-tree.sh` stay bash, because sessions call the first one by its path. The installation has a
  copy of both, so `"$DISPATCH_ENGINE/build-lock.sh"` works there too.

It can also launch a session as a detached job, but no command uses this yet. It writes the prompt of the attempt,
installs the push guard, records the session and starts the job wrapper. It resumes the session of the last record if that
began. A new session moves its issue to In Progress in Linear. This differs from `dispatch.sh`:

- The caller gives the last record of the ticket, and records the attempt on the pull request.
- Whether the last session began is read from its log and its `.stderr` file at the next launch. Its record says whether
  it was a resume, so the session also survives attempts that fail before Claude opens it.
- The record is saved without a process before the start, and with it afterwards. If the start fails, the next pass
  decides it as a session that has ended.
- A job also gets `DISPATCH_BRANCH_PREFIX`, which the [local review](#local-review) of a push needs. It does not get
  `DISPATCH_REVIEWS`, because there is no file of reviews.

It can also read what a detached job has done and stop its processes, but no command uses this yet. It reads the exit file,
the size and the results of the log, whether the session began and why a push was refused. It sends SIGTERM to the whole
process tree and, after 5 seconds, SIGKILL. The stop fails if a process is still alive 5 seconds later. This differs from
`dispatch.sh`:

- A job runs while the process of its record has the same start since the same boot. Only if it does not, and the end of
  the session is not decided, the job is looked up by the session ID in its arguments. So a job whose process was not
  saved does not get a second session.
- On Linux the arguments come from `/proc` and on macOS from the system, not from `ps`.
- An exit file without a number gives no exit code. The session then ends when its processes are gone.
- A file of the session that cannot be read gives no answer about that session, and not an empty result.

It can also check that `claude` has the skill of [`MODE`](#mode) and install it from the project settings, but no command
uses this yet. It keeps out every billing variable that the job wrapper keeps out. `dispatch.log` also says if
`.claude/settings.json` cannot be read, or if a `claude` command was stopped because it took too long.

It can also decide two questions of a session by rule, which `dispatch.sh` parks as `awaiting-human`. No command uses this
yet. The session reports `DISPATCH_RESULT: parked <code>` and is resumed with the answer. As with the other
[reasons](#parked-tickets), `stuck <code>` counts the same, and text can follow the code:

| Code | Question | Rule |
| --- | --- | --- |
| `superseded-pr` | An older pull request of the ticket is open. | Close each open one of the ticket that has the same base branch and a lower number than the open pull request of the ticket's branch. A newer one, for example from a person, stays open. |
| `base-broken` | The gate also fails on the base branch itself. | Merge the base branch into the ticket's branch. If that can overwrite a file that is changed, untracked or ignored in the worktree, the session must merge instead. |

Each answer uses one of `MAX_RESUMES`. After the last one, the ticket is stuck. After a refused push, the ticket is parked
as `review-cap` instead. A code also counts if it is the whole question of `awaiting-human`. Any other question and any
other code still park the ticket for a person.

It can also [pull ready issues](#pull-ready-issues-from-linear), but no command uses this yet. It writes the file of a
ticket only after Linear and GitHub gave every answer. It keeps no queue. A ticket is queued if its file in
`$DISPATCH_HOME/tickets` has text, so to remove it from the queue, remove the label and the file. Ready issues are in the
order of their priority and age, after the other ticket files, which are in the order of their number. While Linear does
not answer, no issue counts as ready, so all ticket files are in the order of their number.

It can also file [rules against recurring findings](#rules-against-recurring-findings), but no command uses this yet. It
keeps no `findings.jsonl` and no `rules/`. Each time, it reads the findings of the latest 50 pull requests whose branch
starts with `BRANCH_PREFIX`, with up to 50 threads and 50 comments of each. After Done, findings that are newer than the
completion count. A failed request is tried again the next time, not after an hour. While an issue waits and is not in
the archive or the trash, its ticket stays queued and the engine writes a missing or empty ticket file again, also if the
category does not recur any more.

It knows each category that the shared review gives a `DEFECT` or a `NIT`, also one with a hyphen such as `logic-error`,
which `dispatch.sh` ignores. Any other tag after the severity of a finding, or in the marker line of a rule issue, counts
for no rule. Each time, `dispatch.log` then has the tag, and the number of its findings with a link to the latest one, or
the rule issue.

The engine finds the issues of a category by a line of their description that has only the marker in backticks, such as
`` `dispatch-rule:<owner>/<repo>:naming` ``. Do not change that line, unless `GH_REPO` changes. Then put the new value
into the line of every rule issue, also of the canceled and completed ones. The rule issues that `dispatch.sh` filed
have no such line, so add it to all of them before you switch a project. For a rule issue that was deleted, create a
canceled issue with the line. Otherwise the engine files these categories again.

An issue with such a line that has not started is a rule ticket, whoever wrote it, and a session works on its text with
the permissions of `PERMISSION_MODE`. Anyone who can create or edit an issue in Linear, also through an integration, can
therefore give it instructions, so only use this in a workspace that you trust.

The id of an issue follows from the category and the last completion, so Linear refuses a second one. To decline a rule,
cancel its issue and do not delete it. Then delete its file in `$DISPATCH_HOME/tickets`, because the engine keeps the
file and the ticket stays queued until it is gone. An issue in the archive or the trash that is not Done also declines
its category, and its file must be deleted too. But Linear keeps a deleted issue for only 30 days, and after that the
engine asks for the same id again.

It can also record, withdraw and send [webhook](#webhook) events, but no command uses this yet. An event waits as a
record on the pull request of its ticket, or on the Linear issue if there is none, so its `note` can be read there.
Without a pull request it needs `LINEAR_API_KEY`. Before the event leaves, a record marks it as sent. This differs from
`dispatch.sh`:

- If the webhook refused an event, or there was no connection, the event waits as long again as it has waited so far
  before the next try, because each try adds two records.
- A failure of GitHub or Linear can lose an event, because it then stays marked as sent. This happens if the webhook
  refused the event or there was no connection, and the record for the retry cannot be written. It also happens if
  writing the mark reports an error although the mark is there, and it cannot be taken back. `dispatch.log` has both.
- While a record of a ticket is damaged, its events are not recorded, sent or withdrawn, because the mark of a sent
  one can be missing.

It can also carry out the decided actions of each ticket in their order, but no command uses this yet. It can save
records, report on the pull request, move the Linear issue, run `NOTIFY_CMD`, and queue, withdraw and send events. Any
other action, such as a draft, a round or a park that is not split into its steps, still fails as not supported.

- An action that is done already changes nothing, so a pass can be repeated. An action that fails is logged. It also
  ends the actions of its ticket until the next pass, but not those of another ticket. Only the withdrawal of a ready
  event, the draft right before a park, the commit status, the Linear issue and `NOTIFY_CMD` can fail without this end.
- After the actions of all tickets, the waiting events of each ticket of the pass are sent. If the withdrawal of a ready
  event was decided but not done, all events of that ticket wait for the next pass.
- While a record is damaged, the failed commit status of a ticket does not end, because the record of its park can be
  the damaged one.
- Before `NOTIFY_CMD` runs, a record marks the notification as done, so a repeated pass does not run it again. Unlike in
  `dispatch.sh`, it does not run while that record cannot be written, for example without a pull request and
  `LINEAR_API_KEY`, or while it is not an executable file. A later pass tries this again. If the background shell does
  not start, the mark is taken back. Once it has started, the notification counts as done, even if the command fails. A
  notification is lost if the engine is killed right after the mark, or if the mark cannot be taken back.

It can also install the [push guard](#files-in-dispatch_home), with its own hook files, and run as its `pre-push` hook.
No command uses this yet, and `dispatch.sh` does not accept these hooks. Do not use them for a session yet, because they
do not read the reviews of the CI and do not apply `REVIEW_CAP`. They keep the count of the pushes in `pushes` and
`refused`, the files of `git-hook.sh`. Unlike that one, this hook refuses a push if a variable that it needs is missing,
and a `CI_CAP` that is not set has its default. If the session's locale is not UTF-8, the project's `pre-push` hook gets
`LC_ALL=C.UTF-8`.

The hook runs the [local review](#local-review) with the `local-review.mjs` of the installation. This differs from
`git-hook.sh`:

- The start of a review and its result are records on the newest pull request of the ticket, or on the Linear issue if
  there is none, and not in `state/ABC-12.reviews`. The findings that do not block are only printed. While these records
  cannot be read or written, each push is refused.
- If the DEFECTs of a review are together longer than 5,000 characters, the record cuts the long ones but keeps each one.
  The push that ran the review prints them in full.
- Without a pull request and `LINEAR_API_KEY`, there is no place for the records. The review then still decides the push,
  but the hook says that it is not recorded, and another push of the same commit repeats it.
- Every variable whose name starts with `ANTHROPIC_`, `CLAUDE_CODE_USE_` or `CLAUDE_CODE_API_KEY` is kept out of the
  review, and not only the six names in `subscription-only.sh`.
- While reviews keep finding a DEFECT, only `CI_CAP` limits the pushes, and nothing limits the reviews.

It can also run [self-reviews](#self-reviews). `build/install/dispatch/self-review.sh` is a short script that starts the
Kotlin code, and a session calls it as `"$DISPATCH_ENGINE/self-review.sh"`, as before. The `self-review.sh` of this
folder still belongs to `dispatch.sh` and has not changed. No command of the Kotlin version starts a session yet, so
nothing uses the new script. It reads and writes the same `self-reviews`, but its lock does not stop a self-review of
the other engine, so do not run both for one ticket. This differs from the bash version:

- It refuses to run if any setting that it needs from the engine is missing, and not only `REVIEW_CONTRACT`.
- As in the local review, every billing variable is kept out of it.
- A self-review that starts another one waits for itself until the time limit, because the lock is held.

Unlike `dispatch.sh`, its Linear client and the webhook ignore proxy variables such as `HTTPS_PROXY`. The Kotlin tests
check each request to Linear against `tests/linear.graphql`.

`./gradlew installDist` writes `build/install/dispatch/bin/dispatch`, which runs Java in a UTF-8 locale.
`./gradlew check` runs the tests, lint and the checks below. It needs `origin/main`, JDK 25, and JDK 21 for
[its plugins](https://github.com/pcold/gradle-conventions).

The categories of findings are in `Category.kt`. `check` fails if they differ from the lists in
[review-categories.ts](src/test/resources/dev/pmcb/dispatch/github/review-categories.ts), a copy of those in
`pcold/actions`. If a list changes there, update both files. `check` does not read `pcold/actions` itself, so until then
only the log shows a new category.

[tests/kotlin-test-map.tsv](tests/kotlin-test-map.tsv) has a line for each ported bash test: its name, a tab, and the
Kotlin tests that replace it, as `<spec class>#<test name>` with commas between them. `check` fails if one of these did
not run and pass, or if a bash test in [tests/kotlin-suite.txt](tests/kotlin-suite.txt) is not mapped. Both files only
grow, so a removed or renamed test also fails. Only a change of the check itself, which a review sees, can allow that.

`tests/kotlin-suite.txt` lists the bash tests that pass on the Kotlin version, one name per line. `tests/kotlin-suite.sh`
builds that version and runs each of them against it. It fails if one fails, is listed twice or does not exist. To run
one yourself, use `DISPATCH_IMPL=kotlin bash tests/run.sh <name>` after `./gradlew installDist`. The default is
`DISPATCH_IMPL=bash`, and any other value fails.

## Tickets of this repository

The engine also runs the tickets of its own repository, with [.dispatch/config.sh](.dispatch/config.sh) and
[.dispatch/prompt.md](.dispatch/prompt.md). Run it from a clone that is only used for this, which is both the engine and
`REPO_DIR` in the machine file:

```bash
./dispatch.sh /path/to/machine.sh run
```

The gate needs `shellcheck` and the JDKs of the [Kotlin port](#kotlin-port), the [local review](#local-review) needs Node.js, and the engine installs the skill of the
default [mode](#mode) if it is missing. To update the engine, stop the loop, pull and start it again.

There is no list of tickets in the repository. A ticket that changes the same files as an earlier one, which is most
often `dispatch.sh`, gets a `Blocked by:` line that names it. It then starts once the earlier one is merged, and other
tickets can run at the same time. The loop reads the queue and the ticket files again in every pass, so a new ticket or
another order needs no restart.

## Automated review

Claude reviews a pull request from this repository against the [review contract](.github/review-contract.md) when it is
opened. The shared workflow decides [which pushes start another
review](https://github.com/pcold/actions#when-it-reviews). To review a head in any other case, add the `re-review`
label, which the review removes when it ends. Other labels do not start a review.

The commit status `review/verdict` shows whether the review lets the head merge. It is pending until the review ends.
The shared workflow also decides [when it succeeds](https://github.com/pcold/actions#mirror-the-verdict-as-a-status). A
pull request from a fork gets no status.

The `head-review / Review at head` check fails until a completed review covers the head of a high-risk pull request,
such as one that changes a workflow. It is not a required check.

## License

MIT, see [LICENSE](LICENSE).

