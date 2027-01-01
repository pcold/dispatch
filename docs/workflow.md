# Workflow

How a ticket moves through the engine. If one has stopped, go to [Why it stopped](#why-it-stopped).

## Main path

```mermaid
flowchart TD
  queued["Queued"]
  work["Session writes code and tests"]
  local_review{"Local review of the commit"}
  push["Push and draft pull request"]
  checks{"CI and AI review"}
  fix["Fix round<br/>one session for everything that is open"]
  ready["Ready<br/>a person merges it"]

  queued -->|a slot is free| work
  work --> local_review
  local_review -->|finds a DEFECT| work
  local_review -->|clean| push
  push --> checks
  checks -->|a finding blocks, a person comments, or a merge conflict| fix
  fix --> local_review
  checks -->|all pass| ready
```

This leaves out the cases in which a ticket stops, and a fix round that only answers findings and pushes nothing. The
local review runs only if the project sets `LOCAL_REVIEW`. The [full state machine](#full-state-machine) has every case.

## Why it stopped

The table has each reason for which a session or a ticket stops. `status` shows it. While a ticket is parked, its pull
request shows it too, as the commit status `dispatch/state`. The text in `<>` varies, or can be missing.

- `parked`: another attempt would fail the same way. A new [input](../README.md#parked-tickets), such as a comment of a
  person on the pull request, resumes the ticket whatever the reason is. With `review-cap`, that also sets the counts of
  the [caps](../README.md#caps) to zero. If the branch has commits but never had a pull request, the engine opens a draft,
  where you can comment. Without commits there is none, and only two things resume the ticket: the end of every blocker,
  if it is parked for one, or a pull request that you open from the branch. In any other case, discard the uncommitted
  files in its worktree or commit them, run `cleanup`, and queue the ticket again.
- `stuck`: the engine cannot go on. Each start of `run` tries the ticket again, unless it is held. To retry it without a
  restart, add it to the queue again.
- `waiting`: the engine resumes the ticket when a slot is free and it is not blocked or held.

A merge of its pull request ends each of these.

| Status | Reason | What clears it automatically | When it needs a person |
| --- | --- | --- | --- |
| `parked` | `review-cap` | Nothing. | Always. The session says that it has used up a limit, for example one in your prompt. Read its last message in `logs/`, and comment how to go on. |
| `parked` | `review-cap: a push was refused because of CI_CAP=<CI_CAP>` | Nothing. | Always. Find out why it needed so many pushes. Then comment to allow more, or raise `CI_CAP` first. |
| `parked` | `review-cap: <a push was refused because >a DEFECT that was already reported is back<: findings>` | Nothing. | Always. Decide whether the finding is right, and comment how to settle it. |
| `parked` | `review-cap: <a push was refused because >the DEFECT count did not drop, from <number> to <number><: findings>` | Nothing. | Always. The last fixes did not lower the number of DEFECTs. Comment how to settle the findings, or split the ticket. |
| `parked` | `review-cap: <a push was refused because >all <REVIEW_CAP> reviews are used (REVIEW_CAP)<, and the last one found a DEFECT>` | Nothing. | Always. Look at the findings that are left. Then comment to allow more reviews, or raise `REVIEW_CAP` first. |
| `parked` | `review-cap: the review verdict is BLOCK after a fix round at this head: <detail>` | Nothing. | Always. The round did not settle the findings, and the same head gets no other round. Comment how to settle them, with a push or a new review. |
| `parked` | `review-cap: no fix round is left because <detail>` | Nothing. | Always. `<detail>` lists the findings or the places of the comments that are left and says why, such as `CI_CAP` or one of the three reasons above. Do what the row of that reason says. If the engine could not read its reviews, comment to start a new record. |
| `parked` | `review-cap: PR #<pr> has merge conflicts, and no round is left because <detail>` | Nothing. | Always. Comment to allow another round, or merge the base branch into the branch yourself. |
| `parked` | `size-limit` | Nothing. | Always. Split the ticket, or comment that the size is fine. |
| `parked` | `nit-hold` | Nothing. | Always. Comment which NITs to fix and which can stay. |
| `parked` | `awaiting-human<: what a person must decide>` | Nothing. | Always. Decide or do what the session asks, and comment. If it gave no question, read its last message in `logs/`. |
| `parked` | `blocked-by:<ticket>` | Every blocker of the ticket is finished: its pull request is merged into `BASE_BRANCH`, or its Linear issue is Done. | Only if the other ticket has stopped, or does not block this one. |
| `parked` | `blocker-canceled:<ticket>` | Every blocker of the ticket is finished after all, also the canceled one. | Usually, because a canceled ticket is rarely finished later. Reopen the Linear issue of the blocker, or remove it from the `Blocked by:` line in the ticket file. If the session named it, comment on the pull request instead. [Queue a ticket](../README.md#queue-a-ticket) has the details. |
| `parked` | `awaiting-human: its session reported blocked-by:<ticket> again after it was resumed because that is finished` | Nothing. | Always. Find out what the session still misses from the other ticket, and comment on the pull request. |
| `stuck` | `no ticket file` | Nothing. A restart finds the same. | Always. Write `tickets/<ticket>.md`, and queue the ticket again. |
| `stuck` | `<worktree> exists but was not created by the dispatcher` | Nothing. A restart finds the same. | Always. Move the directory away, and queue the ticket again. |
| `stuck` | `git worktree add failed; see dispatch.log` | A start of `run`, if the cause is gone. | If it fails again. `dispatch.log` has the error of git. |
| `stuck` | `<reason of the session>` | A start of `run`, if the cause is gone. | Usually. The reason is the session's own, so fix what it names, and queue the ticket again. |
| `stuck` | `<reason of the last stop>, after <number> resumes` | A start of `run`, which allows `MAX_RESUMES` resumes again. | If it recurs. The reason of the last stop is one of the `waiting` rows below. |
| `waiting` | `exit code <code> without a valid DISPATCH_RESULT` | A resume, up to `MAX_RESUMES` times. | Only once it is `stuck`. The `.stderr` and `.jsonl` files in `logs/` show how the session ended. |
| `waiting` | `over budget of <JOB_BUDGET> seconds` | A resume, up to `MAX_RESUMES` times. | Only once it is `stuck`. Split the ticket, or raise `JOB_BUDGET`. |
| `waiting` | `no output for <STALL_TIMEOUT> seconds` | A resume, up to `MAX_RESUMES` times. | Only once it is `stuck`. Look for a command that hangs, or raise `STALL_TIMEOUT`. |
| `waiting` | `no commits for <PROGRESS_TIMEOUT> seconds` | A resume, up to `MAX_RESUMES` times. | Only once it is `stuck`. Look at what the session repeats, or raise `PROGRESS_TIMEOUT`. |

A ticket in `in_review` has no row here, because the engine checks it in every pass. But it can also wait for a person,
for example if a check failed, the pull request is closed, or the head has already had its fix round. `status` shows the
reason, and the table in [Ready check](../README.md#ready-check) has all of them. The engine only goes on if the cause is
fixed at the same head, for example if a failed check passes when it runs again. After a push by someone else, the ticket
stays in `in_review`, because the session did not report that head. Then merge the pull request yourself, or run `cleanup`
and queue the ticket again.

A ticket that is held or blocked by a `Blocked by:` line has not stopped either. See **Hold and blockers** below.

## Full state machine

For work on the engine. It shows what is implemented. A box with a thick border is a step and not a ticket status.
[Planned](#planned) lists the rest.

```mermaid
flowchart TD
  %% One node or edge per line. tests/run.sh reads this block and compares it with transitions.txt.
  classDef step stroke-width: 3px

  linear["Linear issue is ready<br/>state, label and Owner line match the config"]:::step
  queued["queued<br/>waits for a free slot, its blockers and the end of a hold"]
  running["running<br/>claude -p session: work, local gate, push, pull request"]
  waiting["waiting<br/>resumes when a slot is free and it is not blocked or held"]
  stuck["stuck<br/>runs NOTIFY_CMD"]
  parked["parked<br/>a rule blocks it until an input changes, runs NOTIFY_CMD"]
  done["done<br/>session reported a ready pull request"]
  removed["removed<br/>worktree and state are gone"]
  in_review["in_review<br/>pull request, CI and review, checked in every pass"]
  findings_gate{"Findings gate<br/>are all findings that block and all comments of a person addressed?"}:::step
  fix_round["Batched fix round<br/>one session for all open findings and comments, one push or only answers"]:::step
  rule_ticket["Ticket for a rule<br/>Urgent, makes the build fail on a category of findings that recurs"]:::step
  conflict_round["Conflict round<br/>one session merges the base branch, one push"]:::step
  local_review{"Local review before each push<br/>does the review of the CI find a DEFECT?"}:::step
  ready_to_merge["ready_to_merge<br/>the ready check passed, sends the ready event"]
  merged["merged<br/>sends the merged event"]

  queued -->|launch| running
  queued -->|pull request already merged| merged
  queued -->|cannot start| stuck
  queued -->|a blocker is canceled| parked
  queued -->|cleanup| removed
  running -->|DISPATCH_RESULT: ready| done
  running -->|DISPATCH_RESULT: ready, but the review verdict at the head is BLOCK or a person has commented| fix_round
  running -->|the same, and there is a merge conflict| conflict_round
  running -->|the review verdict is BLOCK at a head that has had its rounds| parked
  running -->|no result, or the watchdog stopped it, and resumes are left| waiting
  running -->|DISPATCH_RESULT: stuck, or MAX_RESUMES used| stuck
  running -->|DISPATCH_RESULT: parked, or stuck with the name of a rule| parked
  running -->|git push| local_review
  local_review -->|none, the push goes on| running
  local_review -->|DEFECT, the push is refused| running
  local_review -->|DEFECT, and the reviews make no progress or REVIEW_CAP is used up| parked
  waiting -->|resume| running
  waiting -->|merge detected| merged
  waiting -->|cannot start| stuck
  waiting -->|a blocker is canceled| parked
  waiting -->|cleanup| removed
  stuck -->|queued again| running
  stuck -->|queued again, but a blocker is canceled| parked
  stuck -->|restart of run, unless held| waiting
  stuck -->|merge detected| merged
  stuck -->|cleanup| removed
  parked -->|an input changed, or every blocker is finished| waiting
  parked -->|merge detected| merged
  parked -->|cleanup| removed
  done -->|cleanup| removed

  linear -->|auto-pull, unless it is queued, has a status or has an open pull request| queued
  done -->|check the pull request at its head| in_review
  done -->|merged under an older engine| merged
  in_review -->|ready check with the findings gate passed, not a draft| ready_to_merge
  in_review -->|fix round queued| waiting
  in_review -->|review verdict BLOCK at a head that has had its rounds| parked
  in_review -->|merge detected| merged
  in_review -->|cleanup| removed
  ready_to_merge -->|ready check no longer passes| in_review
  ready_to_merge -->|cleanup| removed
  in_review -->|read the review findings in every pass| findings_gate
  findings_gate -->|findings that block, first time at this head, or a new comment of a person, becomes a draft| fix_round
  findings_gate -->|still open after the round at this head and the verdict is not BLOCK, stays a draft| in_review
  findings_gate -->|none that blocks, CI green| ready_to_merge
  findings_gate -->|a category recurs in enough pull requests| rule_ticket
  rule_ticket -->|first line of the queue| queued
  fix_round -->|resumes the session| waiting
  fix_round -->|one push, new CI run and review| in_review
  fix_round -->|only answers, same head| findings_gate
  in_review -->|merge conflicts, first time at this head, becomes a draft| conflict_round
  conflict_round -->|resumes the session| waiting
  conflict_round -->|one push, new CI run| in_review
  in_review -->|needs a round, but the reviews make no progress or REVIEW_CAP or CI_CAP is used up, becomes a draft| parked
  ready_to_merge -->|merge detected| merged
  merged -->|cleanup| removed
```

- **Auto-pull.** If the project sets `PULL_LABEL`, each pass queues the issues of the Linear team that are ready.
  [Pull ready issues from Linear](../README.md#pull-ready-issues-from-linear) says which ones. An issue in Linear only
  moves forward. The engine moves it to In Progress at the first launch, and never back.
- **Watchdog.** It stops a session that has run for `JOB_BUDGET` seconds, whose output has not grown for
  `STALL_TIMEOUT` seconds, or whose branch has had no new commit for `PROGRESS_TIMEOUT` seconds. If the session has
  not reported a result, the ticket then resumes, up to `MAX_RESUMES` times, and after that it is `stuck`.
- **Park.** The engine finds the [reason](#why-it-stopped) `blocker-canceled:<ticket>` itself, when it starts a ticket or
  checks its blockers. It reads the others from the session's result before it considers a resume, except that the hook's
  refusal of a push after a review with a DEFECT counts whatever the result says. The review verdict `BLOCK` at a head
  that has had its rounds also parks the ticket, as `review-cap`. So does a round or a push that the progress of the
  reviews, `REVIEW_CAP` or `CI_CAP` does not allow, unless the session gives another reason after such a push. The engine
  first makes the open pull request a draft, or opens one if the branch has commits and never had one. It sets the reason
  as the commit status `dispatch/state` at the head, until the ticket is no longer parked. The engine
  then reports the reason once and records the ticket's inputs: the base of its pull request and the last decisions of a
  person. These are a change of a label, a comment, a mark as ready, an approval and the resolved review threads. It
  compares them later, for one parked ticket in each pass, and the ticket becomes `waiting` when one is new. A ticket that
  is parked for a blocker also becomes `waiting` once every blocker is finished, which the engine checks for all of these
  tickets in each pass.
  [Parked tickets](../README.md#parked-tickets) says what counts. The queue and a restart of `run` leave the ticket alone.
  `cleanup` and a merge of its pull request also end the status.
- **Ready check.** In every pass the engine checks the pull request that the session reported, at the reported head
  SHA. The table in [Ready check](../README.md#ready-check) shows what it then does to the pull request, also before it
  queues or starts a session. The check also needs the [edge-case table](../README.md#edge-cases) in the description.
- **Draft or ready.** If a person marked the pull request ready, no step makes it a draft until somebody pushes to its
  branch. "Becomes a draft" and "stays a draft" in the diagram do not apply then.
  [Ready check](../README.md#ready-check) has the rules.
- **Findings gate.** This part of the ready check holds back a pull request while a finding of the AI review that blocks
  is not addressed. [Review findings](../README.md#review-findings) says when it is. A NIT blocks only if the project
  wants that. An unanswered [comment of a person](../README.md#comments-of-a-person) holds it back too.
- **Verdict.** Before the engine accepts `ready`, it reads the verdict of the AI review at the head. With `BLOCK` and no
  running check, the ticket gets a round or is parked, and does not become `done`. The ready check does the same with a
  verdict that arrives later. [Review findings](../README.md#review-findings) has the order and the exceptions.
- **Fix round.** The ticket goes through `waiting` and `running` like a resume. [Fix rounds](../README.md#fix-rounds) has
  the rules. A new [comment of a person](../README.md#comments-of-a-person) starts another one at the same head.
- **Progress.** Fix rounds and full reviews go on while each review finds fewer DEFECTs than the one before. The ticket is
  parked if a DEFECT that was already reported is back, if the count did not drop, or after `REVIEW_CAP` reviews in total.
  A new comment of a person starts the counts again.
  [Progress of the reviews](../README.md#progress-of-the-reviews) has the rules.
- **Ticket for a rule.** It is a new ticket, and the one with the finding goes on as before.
  [Rules against recurring findings](../README.md#rules-against-recurring-findings) says when the engine files it.
- **Conflict round.** It takes the same way as a fix round. [Conflict rounds](../README.md#conflict-rounds) has the
  rules.
- **Merged.** Only `cleanup` removes a merged ticket for now. Automatic cleanup is planned.
- **Hold and blockers.** Neither is a status, and an open blocker in a `Blocked by:` line does not park the ticket. They
  only stop the engine from starting or resuming a ticket, until `release` or until each blocker has a pull request that
  is merged into `BASE_BRANCH`, or its Linear issue is Done. A blocker that is only `done`, `in_review` or
  `ready_to_merge` still blocks. One that is canceled in Linear and not merged parks the ticket, because it will never be
  finished. A running session continues.
- **Local gate.** The engine puts `GATES` in the prompt, and the session runs it. The engine does not check it.
- **Self-review.** A session can start `self-review.sh` before a push. It refuses more reviews than
  [the limit](../README.md#self-reviews) allows.
- **Push.** The session pushes the ticket branch to the branch of the same name on `origin`. A git hook refuses a
  push to the base branch or the default branch, every push after `CI_CAP`, and every push after reviews without progress.
- **Local review.** If the project sets `LOCAL_REVIEW`, the same hook runs the review of the CI on the pushed commit, and
  refuses the push if it finds a DEFECT. The status stays `running`. If the reviews make no
  progress, the engine parks the ticket when its session ends. [Local review](../README.md#local-review) has the rules.

## Planned

Not implemented yet, by the ticket that will add it.

- SCA-305: Footprints and streams. Before a launch, the engine compares which files the tickets change. Without an
  overlap, they run in parallel. With one, the later ticket runs on top of the open branch of the other. A new status
  `ready_to_push` holds a ticket whose gate passed but whose base is not merged, so its branch stays local.
  - `running -> ready_to_push`: the gate passed, and the base is not merged.
  - `ready_to_push -> ready_to_push`: the base changed, so merge it and run the gate again.
  - `ready_to_push -> in_review`: the base is merged, the gate passes, and the branch is pushed.
  - `ready_to_push -> running`: the base is merged, and the gate fails.
- SCA-307: CI and model costs. The engine records the model usage of each session, and the CI runs and minutes of each
  pull request. If the spend on CI and runners is over a threshold, it parks tickets.
- SCA-310: Costs of self-hosted runners. The spend per day counts toward that threshold.

## Keep it in sync

`transitions.txt` declares every status change: a status, then each one that can follow it. The `test` check fails if:

- The table and the diagram of the full state machine differ.
- The code sets a status that the table lacks, or a test makes the engine log an undeclared change.
- A planned item names no ticket, or a planned change, such as `` `running -> ready_to_push` ``, is already in the table.
- The section [Planned](#planned) is missing.
- A line of that diagram has another form than these: `a -->|label| b`, `id["label"]` or `id{"label"}`. A box can end in
  `:::step`. Each line and each box needs its own line of text, and every end needs a box.

`STOP_REASONS` in `dispatch.sh` declares why a ticket stops, together with the rows of `PR_ACTIONS` that have the action
`park`. The engine takes a text from there, except for the rules, such as `size-limit`, and the three texts in
`reviews.sh`, which the code has as well. For a new reason, add a row to `STOP_REASONS` or `PR_ACTIONS`, one to the table
in [Why it stopped](#why-it-stopped), and a test that stops a ticket for it. The check fails in these cases:

- [Why it stopped](#why-it-stopped) lacks one of these reasons, has another one, or has an empty cell.
- The code names a reason that has no row, or a row is never used.
- A test makes the engine stop a ticket for a reason without a row. The engine compares the text with the rows each time,
  and logs an undeclared one. Reading the code cannot find every such text, so a stop that no test reaches can be missed.

`PR_ACTIONS` in `dispatch.sh` declares what the engine does to a pull request. `./update-docs.sh` writes it into the
README, and the `test` check fails if the two differ. `test_every_pull_request_action_is_exercised` must reach each
row, so add a case for a new one.

When a planned change lands, add it to `transitions.txt`, draw it in the diagram, and remove it from
[Planned](#planned).

Some boxes are steps of the engine and not a ticket status, for example the local review. When such a step lands, give
its box the class `:::step`. The box and its lines then are not in `transitions.txt`. The check cannot tell that a step
is in the code, so remove it from the planned list in the pull request that adds it.
