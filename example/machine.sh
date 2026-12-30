# shellcheck shell=bash disable=SC2034
# Example machine file. Copy it out of the repository and change every value. It has only what differs between machines.
# The engine reads it as data and does not run it.
# Clone of the project, which has .dispatch/config.sh on its default branch.
REPO_DIR="$HOME/code/example-repo"
# Queue, tickets, state and logs.
DISPATCH_HOME="$HOME/example-dispatch"
WORKTREE_ROOT="$DISPATCH_HOME/worktrees"
