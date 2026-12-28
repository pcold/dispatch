#!/usr/bin/env bash
# build-lock.sh <command...>: runs the command while holding $BUILD_LOCK, or directly if it is unset.
# Uses flock(2) through perl because macOS has no flock command. The kernel releases the lock when
# this process exits, and daemons started by the command do not inherit it.
# In a dispatched job, the end of the job stops the command, so the lock never outlives the job.
set -u
[ "$#" -gt 0 ] || { echo "usage: build-lock.sh <command...>" >&2; exit 2; }
[ -n "${BUILD_LOCK:-}" ] || exec "$@"
# shellcheck disable=SC2016
exec perl -e '
  use Errno;
  use Fcntl ":flock";
  use POSIX ":sys_wait_h";
  my ($kill_tree, $file) = splice(@ARGV, 0, 2);
  my $job = $ENV{DISPATCH_JOB_PID};
  sub job_ended { return $job && !kill(0, $job) }
  sub quit { warn "build-lock: $_[0] because the job has ended\n"; exit 1 }
  sub pause { select(undef, undef, undef, 0.1) }

  open(my $lock, ">>", $file) or die "build-lock: cannot open lock file: $!\n";
  until (flock($lock, LOCK_EX | LOCK_NB)) {
    $!{EWOULDBLOCK} or $!{EINTR} or die "build-lock: cannot lock: $!\n";
    quit("did not run the command") if job_ended();
    pause();
  }
  quit("did not run the command") if job_ended();
  my $pid = fork;
  defined($pid) or die "build-lock: cannot fork: $!\n";
  if (!$pid) {
    exec { $ARGV[0] } @ARGV or warn "build-lock: cannot run $ARGV[0]: $!\n";
    POSIX::_exit(127);
  }
  # Ctrl-C reaches the command too. Keep the lock until the command has exited.
  $SIG{INT} = $SIG{QUIT} = "IGNORE";
  until (waitpid($pid, WNOHANG) == $pid) {
    if (job_ended()) {
      system($kill_tree, $pid);
      quit("stopped the command");
    }
    pause();
  }
  exit($? & 127 ? 128 + ($? & 127) : $? >> 8);
' "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/kill-tree.sh" "$BUILD_LOCK" "$@"
