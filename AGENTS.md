# Rules for changes

- Every pull request that adds or changes a state or a transition updates [docs/workflow.md](docs/workflow.md) in the
  same pull request. Each pull request of the stack, from SCA-295 on, updates it as it lands: declare the new
  transitions in `TRANSITIONS` in `dispatch.sh`, draw them as implemented and remove their planned mark. A step that is
  not a ticket status is marked as a step instead. The `test` check compares the two.
- Set a ticket's status only with `set_status`.
- Shell code must run under bash 3.2 and with both macOS and Linux tools.
- This repository is public. Keep code, docs and commits generic, without project names, settings or secrets. The
  exception is the configs in `self/` and `instances/` and the docs about them. They may name only public projects.
- Before you push, run the commands under [Tests](README.md#tests).
