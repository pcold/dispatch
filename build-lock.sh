#!/usr/bin/env bash
# build-lock.sh <command...>: runs the command while holding $BUILD_LOCK, or directly if it is unset.
# Uses flock(2) through perl because macOS has no flock command. The kernel releases the lock when
# this process exits, and daemons started by the command do not inherit it.
set -u
[ "$#" -gt 0 ] || { echo "usage: build-lock.sh <command...>" >&2; exit 2; }
[ -n "${BUILD_LOCK:-}" ] || exec "$@"
# shellcheck disable=SC2016
exec perl -e '
  use Fcntl ":flock";
  open(my $lock, ">>", shift) or die "build-lock: cannot open lock file: $!\n";
  flock($lock, LOCK_EX) or die "build-lock: cannot lock: $!\n";
  my $rc = system { $ARGV[0] } @ARGV;
  exit($rc == -1 ? 127 : $rc & 127 ? 128 + ($rc & 127) : $rc >> 8);
' "$BUILD_LOCK" "$@"
