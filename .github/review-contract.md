# Review contract

What the automated review checks in a pull request. The [README](../README.md) describes the intended
behavior.

## What to check

1. **Correctness.** The change MUST do what its description says, including on error paths, after a restart,
   and when two processes run at once.
2. **Portability.** Shell code MUST run under bash 3.2 and with both the macOS and the Linux versions of the
   tools it calls.
3. **Safety.** A change MUST NOT lose uncommitted files or unpushed commits, signal a process that the engine
   did not start, or run text from a ticket as code.
4. **Billing.** Sessions and reviews MUST use the Claude subscription. API and cloud billing credentials MUST
   NOT reach them.
5. **Privacy.** This repository is public. It MUST NOT contain secrets, logs, private project names, or
   settings of a specific project. Only the configs in `self/` and `instances/` MAY have settings of a
   project, and that project MUST be public.
6. **Workflows.** Every `uses:` MUST be pinned to a full commit SHA, except the shared review workflows, which
   track `main` on purpose. Each job MUST get only the permissions it needs.
7. **Tests and docs.** A behavior change SHOULD come with a test in `tests/run.sh` that fails without it. The
   README MUST match the behavior.
8. **Scope.** A pull request SHOULD make one logical change.

## Severity

- **DEFECT**: a bug, or a violation of a MUST or MUST NOT.
- **NEEDS JUSTIFICATION**: a violation of a SHOULD.
- **NIT**: a preference that no rule covers.

Read the code around a line before you report it. Report a problem only if you can name the input or state that
causes it. Do not report what shellcheck already enforces.
