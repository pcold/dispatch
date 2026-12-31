# Rules for changes

- Every pull request that adds or changes a state or a transition updates [docs/workflow.md](docs/workflow.md) in the
  same pull request. Each pull request of the stack, from SCA-295 on, updates it as it lands: declare the new
  transitions in `TRANSITIONS` in `dispatch.sh`, draw them in the full state machine and remove them from the planned
  list. A step that is not a ticket status is marked as a step instead. The `test` check compares the two.
- A new reason to stop or park a ticket gets a row in `STOP_REASONS` or `PR_ACTIONS` in `dispatch.sh`, and one in the
  table "Why it stopped" in [docs/workflow.md](docs/workflow.md). The `test` check compares these too.
- Set a ticket's status only with `set_status`.
- Shell code must run under bash 3.2 and with both macOS and Linux tools.
- This repository is public. Keep code, docs and commits generic, without project names, settings or secrets.
- Before you push, run the commands under [Tests](README.md#tests).
