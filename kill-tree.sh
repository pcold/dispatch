#!/usr/bin/env bash
# kill-tree.sh <pid...>: stops these processes and all their descendants, with SIGTERM and then,
# after 5 seconds, SIGKILL. Fails if one of them is still alive.
set -u
export LC_ALL=C
# shellcheck disable=SC2016
exec perl -e '
  my @tree = @ARGV;
  my %seen = map { $_ => 1 } @tree;
  sub living { # also adds the children that the tree started since the last call
    my %parent = map { /^\s*(\d+)\s+(\d+)\s+[^Z\s]/ ? ($1 => $2) : () } `ps -axo pid=,ppid=,stat=`;
    die "kill-tree: ps failed\n" unless %parent;
    for (my $i = 0; $i < @tree; $i++) {
      push @tree, grep { $parent{$_} == $tree[$i] && !$seen{$_}++ } keys %parent;
    }
    return grep { $parent{$_} } @tree;
  }
  for my $signal ("TERM", "KILL") {
    kill $signal, living();
    for (1 .. 25) {
      exit 0 unless living();
      select(undef, undef, undef, 0.2);
    }
  }
  exit 1;
' "$@"
