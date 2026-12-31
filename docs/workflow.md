# Workflow

How a ticket moves through the engine. Solid lines and boxes are implemented. Dashed ones are planned, and each
names the ticket that will add it.

```mermaid
flowchart TD
  %% One node or edge per line. tests/run.sh reads this block and compares it with TRANSITIONS in dispatch.sh.
  classDef planned stroke-dasharray: 5 5
  classDef step stroke-width: 3px

  linear["Linear issue is ready<br/>state, label and Owner line match the config"]:::step
  queued["queued<br/>waits for a free slot, its blockers and the end of a hold"]
  footprint{"Footprint and streams<br/>does it stack on or overlap work that is not merged?"}:::step
  running["running<br/>claude -p session: work, local gate, push, pull request"]
  waiting["waiting<br/>resumes when a slot is free and it is not blocked or held"]
  stuck["stuck<br/>runs NOTIFY_CMD"]
  parked["parked<br/>a rule blocks it until an input changes, runs NOTIFY_CMD"]
  done["done<br/>session reported a ready pull request"]
  removed["removed<br/>worktree and state are gone"]
  ready_to_push["ready_to_push<br/>finished on a local branch, waits for the merge of its base"]
  catch_up{"Catch-up without a session<br/>merge, gate, and after the merge of the base also the push"}:::step
  in_review["in_review<br/>pull request, CI and review, checked in every pass"]
  findings_gate{"Findings gate<br/>are all findings that block addressed?"}:::step
  fix_round["Batched fix round<br/>one session for all open findings, one push or only answers"]:::step
  rule_ticket["Ticket for a rule<br/>Urgent, makes the build fail on a category of findings that recurs"]:::step
  conflict_round["Conflict round<br/>one session merges the base branch, one push"]:::step
  local_review{"Local review before each push<br/>does the review of the CI find a DEFECT?"}:::step
  ready_to_merge["ready_to_merge<br/>the ready check passed, sends the ready event"]
  merged["merged<br/>sends the merged event"]
  costs["CI and model costs<br/>planned SCA-307"]:::planned
  runner_costs["Self-hosted runner costs<br/>planned SCA-310"]:::planned

  queued -->|launch in its existing worktree| running
  queued -->|first launch| footprint
  footprint -->|no overlap, a stream of its own next to the others| running
  footprint -->|overlap or stack, stacked on the open branch| running
  footprint -->|nothing to build on yet, or more than one stream| queued
  queued -->|pull request already merged| merged
  queued -->|cannot start| stuck
  queued -->|a blocker is canceled| parked
  queued -->|cleanup| removed
  running -->|DISPATCH_RESULT: ready| done
  running -->|DISPATCH_RESULT: ready, but the review verdict at the head is BLOCK| fix_round
  running -->|the same, and there is a merge conflict| conflict_round
  running -->|the same at a head that has had its rounds| parked
  running -->|no result, or the watchdog stopped it, and resumes are left| waiting
  running -->|DISPATCH_RESULT: ready-to-push, base not merged| ready_to_push
  running -->|DISPATCH_RESULT: stuck, or MAX_RESUMES used| stuck
  running -->|DISPATCH_RESULT: parked, or stuck with the name of a rule| parked
  running -->|git push| local_review
  local_review -->|none, the push goes on| running
  local_review -->|DEFECT, the push is refused| running
  local_review -->|DEFECT, and the reviews make no progress or REVIEW_CAP is used up| parked
  ready_to_push -->|base changed or merged| running
  running -->|the job of a stacked ticket whose base changed or merged| catch_up
  catch_up -->|base changed, gate passed| ready_to_push
  catch_up -->|base merged, gate passed, pushed a draft pull request| done
  catch_up -->|a step failed, start the session| running
  ready_to_push -->|its own pull request is merged| merged
  ready_to_push -->|base closed without a merge, or cannot start| stuck
  ready_to_push -->|a blocker is canceled| parked
  ready_to_push -->|cleanup| removed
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
  findings_gate -->|findings that block, first time at this head, becomes a draft| fix_round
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
  running -.->|planned SCA-307: model usage| costs
  in_review -.->|planned SCA-307: CI runs and minutes| costs
  runner_costs -.->|planned SCA-310: runner spend per day| costs
  costs -.->|planned SCA-307: CI and runner spend over the threshold| parked
```

- **Auto-pull.** If the project sets `PULL_LABEL`, each pass queues the issues of the Linear team that are ready.
  [Pull ready issues from Linear](../README.md#pull-ready-issues-from-linear) says which ones. An issue in Linear only
  moves forward. The engine moves it to In Progress at the first launch, and never back.
- **Watchdog.** It stops a session that has run for `JOB_BUDGET` seconds, whose output has not grown for
  `STALL_TIMEOUT` seconds, or whose branch has had no new commit for `PROGRESS_TIMEOUT` seconds. If the session has
  not reported a result, the ticket then resumes, up to `MAX_RESUMES` times, and after that it is `stuck`.
- **Park.** A `parked` ticket has one of these reasons: `review-cap`, `size-limit`, `nit-hold`, `awaiting-human`,
  `blocked-by:<ticket>` or `blocker-canceled:<ticket>`. The engine finds the last one itself, when it starts a ticket or
  checks its blockers. It reads the others from the session's result before it considers a resume, except that the hook's
  refusal of a push after a review with a DEFECT counts whatever the result says. The review verdict `BLOCK` at a head
  that has had its rounds also parks the ticket, as `review-cap`. So does a round or a push that the progress of the
  reviews, `REVIEW_CAP` or `CI_CAP` does not allow, unless the session gives another reason after such a push. The engine
  then reports the reason once and records the ticket's inputs: the base of its pull request and the last decisions of a
  person. These are a change of a label, a comment, a mark as ready, an approval and the resolved review threads. It
  compares them later, for one parked ticket in each pass, and the ticket becomes `waiting` when one is new. A ticket that
  is parked for a blocker also becomes `waiting` once every blocker is finished, which the engine checks for all of these
  tickets in each pass.
  [Parked tickets](../README.md#parked-tickets) says what counts. The queue and a restart of `run` leave the ticket alone.
  `cleanup` and a merge of its pull request also end the status.
- **Ready check.** In every pass the engine checks the pull request that the session reported, at the reported head
  SHA. The table in [Ready check](../README.md#ready-check) shows what it then does to the pull request, also before it
  queues or starts a session.
- **Draft or ready.** If a person marked the pull request ready, no step makes it a draft until somebody pushes to its
  branch. "Becomes a draft" and "stays a draft" in the diagram do not apply then.
  [Ready check](../README.md#ready-check) has the rules.
- **Findings gate.** This part of the ready check holds back a pull request while a finding of the AI review that blocks
  is not addressed. [Review findings](../README.md#review-findings) says when it is. A NIT blocks only if the project
  wants that.
- **Verdict.** Before the engine accepts `ready`, it reads the verdict of the AI review at the head. With `BLOCK` and no
  running check, the ticket gets a round or is parked, and does not become `done`. The ready check does the same with a
  verdict that arrives later. [Review findings](../README.md#review-findings) has the order and the exceptions.
- **Fix round.** The ticket goes through `waiting` and `running` like a resume. [Fix rounds](../README.md#fix-rounds) has
  the rules.
- **Progress.** Fix rounds and full reviews go on while each review finds fewer DEFECTs than the one before. The ticket is
  parked if a DEFECT that was already reported is back, if the count did not drop, or after `REVIEW_CAP` reviews in total.
  [Progress of the reviews](../README.md#progress-of-the-reviews) has the rules.
- **Ticket for a rule.** It is a new ticket, and the one with the finding goes on as before.
  [Rules against recurring findings](../README.md#rules-against-recurring-findings) says when the engine files it.
- **Conflict round.** It takes the same way as a fix round. [Conflict rounds](../README.md#conflict-rounds) has the
  rules.
- **Merged.** Only `cleanup` removes a merged ticket for now. Automatic cleanup is planned.
- **Hold and blockers.** Neither is a status, and an open blocker in a `Blocked by:` line does not park the ticket. They
  only stop the engine from starting or resuming a ticket, until `release` or until each blocker has a pull request that
  is merged into `BASE_BRANCH`, or its Linear issue is Done. One that is canceled in Linear and not merged
  parks the ticket, because it will never be finished. A running session continues.
- **Footprint and streams.** A blocker with an open pull request or a `ready_to_push` branch does not stop the first
  start. The ticket then builds on that branch, and only its push waits. The same applies if its `Touches:` line overlaps
  other work. [Streams](../README.md#streams) has the rules.
- **Catch-up.** The job of a stacked ticket first merges what is new without a session. It starts the session if the merge,
  the gate or the push fails, or if the session had not finished the ticket before.
- **Local gate.** The engine puts `GATES` in the prompt, and the session runs it. The engine does not check it, but it
  runs the command itself in a catch-up.
- **Self-review.** A session can start `self-review.sh` before a push. It refuses more reviews than
  [the limit](../README.md#self-reviews) allows.
- **Push.** The session, or the catch-up that releases a stacked ticket, pushes the ticket branch to the branch of the
  same name on `origin`. A git hook refuses a push to the base branch or the default branch, every push of a stacked
  ticket, every push after `CI_CAP`, and every push after reviews without progress.
- **Local review.** If the project sets `LOCAL_REVIEW`, the same hook runs the review of the CI on the pushed commit, and
  refuses the push if it finds a DEFECT. The status stays `running`. If the reviews make no
  progress, the engine parks the ticket when its session ends. [Local review](../README.md#local-review) has the rules.

## Keep it in sync

`TRANSITIONS` in `dispatch.sh` declares every status change. The `test` check fails in these cases:

- The table and the solid lines or boxes differ.
- The code sets a status that the table lacks, or a test makes the engine log an undeclared change.
- A planned entry names no ticket, or is already in the table.
- A line has another form than these: `a -->|label| b`, `a -.->|label| b`, `id["label"]` or `id{"label"}`. A box can
  end in `:::planned` or `:::step`. Each line and each box needs its own line of text, and every end needs a box.

`PR_ACTIONS` in `dispatch.sh` declares what the engine does to a pull request. `./update-docs.sh` writes it into the
README, and the `test` check fails if the two differ. `test_every_pull_request_action_is_exercised` must reach each
row, so add a case for a new one.

When a planned change lands, add its rows to `TRANSITIONS`, draw them solid (`-->`, without `:::planned`) and
remove the `planned SCA-n` text.

Some boxes are steps of the engine and not a ticket status, for example cost tracking. When such a step lands, give
its box the class `:::step` instead. The box and its solid lines then need no rows in `TRANSITIONS`. The check cannot
tell that a step is in the code, so remove its planned mark in the pull request that adds it.
