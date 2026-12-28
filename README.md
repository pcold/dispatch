# dispatch

Shared ticket dispatcher engine. It takes tickets from a queue file and runs each one as a headless
Claude Code session in its own git worktree, up to a fixed number at a time.

The engine contains no project settings. Each project keeps a config file and a prompt in its own repository.

## Requirements

- bash 3.2 or later (macOS or Linux), `git`, `jq`, `perl`, and `gh` logged in to the project's repository.
- `claude` logged in with a Claude subscription. The engine removes `ANTHROPIC_API_KEY` and the other
  API and cloud billing variables before it starts a session. It cannot see an `apiKeyHelper` or an `env`
  block in Claude settings files, so do not set API credentials there.

## Usage

```bash
./dispatch.sh /path/to/config.sh run       # loop until stopped
./dispatch.sh /path/to/config.sh once      # one pass, then exit
./dispatch.sh /path/to/config.sh status    # loop, queue and ticket states
./dispatch.sh /path/to/config.sh cleanup ABC-12
```

Only one dispatcher runs per `DISPATCH_HOME`. Stop it with `kill <loop pid>`, using the pid from `status`.
Sessions keep running, and the next start collects their results. To stop one session, run
`pkill -P <ticket pid>`. Use `nohup` to keep the loop running after you log out.

## Queue a ticket

1. Write the ticket to `$DISPATCH_HOME/tickets/ABC-12.md`. The first line is the title, which names the branch.
2. Add `ABC-12` or `12` on its own line in `$DISPATCH_HOME/queue.txt`. The first line runs first. Blank
   lines and lines that start with `#` are ignored.

A ticket runs on branch `<BRANCH_PREFIX>/abc-12-<title>` in `$WORKTREE_ROOT/abc-12`. If GitHub or
`git fetch` fails, the ticket stays queued and the next pass retries it.

| Status | Meaning |
| --- | --- |
| `running` | The session has started and its result has not been collected. |
| `done` | The session exited 0 and reported a ready pull request. The engine does not check that claim yet. |
| `stuck` | The ticket could not start, or the session ended without a ready result. `status` shows the reason. |

A ticket with a status is not launched again. `cleanup` removes its worktree and its state, so you can queue
it again. It refuses to remove a running ticket or a worktree with uncommitted files, and it keeps a local
branch that has unpushed commits.

## Config

The config is a bash file that the engine sources, so only use one you trust. Settings come only from this
file, not from the environment. `$CONFIG_DIR` is the directory that contains it. Paths must be absolute.
Start from [example/config.sh](example/config.sh).

| Key | Required or default | Meaning |
| --- | --- | --- |
| `LINEAR_TEAM` | required | Linear team key, the part of a ticket ID before the dash. |
| `GH_REPO` | required | GitHub repository, as `owner/name`. |
| `REPO_DIR` | required | Local clone that the worktrees are created from. |
| `DISPATCH_HOME` | required | Directory for the queue, tickets, state and logs. Keep it out of git. |
| `WORKTREE_ROOT` | required | Directory for the ticket worktrees. |
| `PROMPT_FILE` | required | Prompt template. |
| `GATES` | required | Command that must pass before a push. The engine puts it in the prompt and does not run it. |
| `BASE_BRANCH` | `main` | Branch on `origin` that new ticket branches start from. |
| `BRANCH_PREFIX` | `dispatch` | First part of ticket branch names. |
| `MAX_JOBS` | `1` | Maximum number of sessions at a time. |
| `MODEL` | `opus` | Model for every session. |
| `PERMISSION_MODE` | `bypassPermissions` | Claude permission mode. The default runs every tool without asking. |
| `BUILD_LOCK` | unset | Lock file for heavy builds. Projects on one machine can share it. |
| `LOOP_SLEEP` | `30` | Seconds between passes. |

The prompt template can use `@@TICKET@@`, `@@BRANCH@@`, `@@WORKTREE@@`, `@@GH_REPO@@`, `@@BASE_BRANCH@@`
and `@@GATES@@`. The engine adds the ticket text and the `DISPATCH_RESULT` instructions after it.

Sessions run builds under the lock with `"$DISPATCH_ENGINE/build-lock.sh" <command>`. Without `BUILD_LOCK`
the command runs directly. The lock is `flock(2)`, so it also works with `flock <file>` on Linux.

## Files in `DISPATCH_HOME`

- `state/ABC-12.state` has one `key=value` line each for status, reason, attempt, pid, log, worktree, branch,
  session, exit_code and result. `state/ABC-12.exit` is an exit code that the loop has not collected yet.
- `logs/ABC-12-<attempt>.*` has the prompt, stream-json output and stderr of each session.
- `dispatch.log` has launches, results and errors. Each start logs the checksum of `dispatch.sh`.

## Tests

```bash
shellcheck ./*.sh example/*.sh tests/run.sh tests/stubs/*
bash tests/run.sh
```

The tests replace `claude` and `gh` with stubs. CI runs them under the runner's bash and under bash 3.2.

## Automated review

Claude reviews a pull request from this repository when it is opened or reopened, against the [review
contract](.github/review-contract.md). A push does not start a review. To review a new head, add the
`re-review` label, which the review removes when it ends. Other labels do not start a review. The `head-review
/ Review at head` check fails until a completed review covers the head of a high-risk pull request, such as
one that changes a workflow. It is not a required check.
