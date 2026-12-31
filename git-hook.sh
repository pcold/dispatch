#!/usr/bin/env bash
# Runs as the git hooks of a session in the ticket's repository, under the name of each hook. dispatch.sh and job.sh
# set it up. It refuses a push to the base branch or to the default branch of the remote, every push of a stacked ticket,
# and every push after CI_CAP. Then it runs the project's own hook. After that it reads the reviews of the CI, and refuses
# the push if it cannot, or if reviews.sh says that they make no progress or that REVIEW_CAP is used up. The local review,
# if the project has one, comes last, because it takes the longest.
set -u
name="${0##*/}"
# The hooks directory without the git settings that job.sh added.
hook="$(GIT_CONFIG_COUNT="$DISPATCH_GIT_CONFIG_COUNT" git rev-parse --git-path hooks)/$name"
if [ "$name" != pre-push ]; then
  [ -x "$hook" ] || exit 0
  exec "$hook" "$@"
fi

pushes="$DISPATCH_PUSH_GUARD/pushes" new=""
refuse() { echo "dispatch: refused to push to $*" >&2; exit 1; }
over_cap() { # <remote>
  echo "of CI_CAP=$DISPATCH_CI_CAP" > "$DISPATCH_PUSH_GUARD/refused"
  refuse "$1: the ticket has used its $DISPATCH_CI_CAP pushes (CI_CAP). End with DISPATCH_RESULT: parked review-cap"
}
refs="$(cat)" # <local ref> <local id> <remote ref> <remote id> on each line; the local ref can contain spaces
[ -z "$refs" ] || [ -z "${DISPATCH_STACKED_ON:-}" ] ||
  refuse "$1: the ticket is stacked on $DISPATCH_STACKED_ON, which is not merged yet. End with DISPATCH_RESULT: ready-to-push <full-head-sha>"
[ -z "$refs" ] || head="$(git ls-remote --symref "$2" HEAD)" || refuse "$1: could not read its default branch"
heads=""
while IFS= read -r line; do
  line="${line% *}"
  branch="${line##* }"
  sha="${line% *}"
  sha="${sha##* }"
  case "$branch" in refs/heads/*) ;; *) continue ;; esac
  if [ "$branch" = "refs/heads/$DISPATCH_BASE_BRANCH" ] ||
    printf '%s\n' "$head" | grep -qxF "ref: $branch	HEAD"; then
    refuse "${branch#refs/heads/}. Push to the ticket's own branch."
  fi
  # Only zeros means that the push deletes the branch.
  [[ "$sha" = *[1-9a-f]* ]] || continue
  heads="$heads$sha ${branch#refs/heads/}"$'\n'
  # A new head starts CI, so it counts, but only once if its push fails and is tried again.
  grep -qsxF "$sha" "$pushes" || new="$sha"
done <<< "$refs"
# A dry run starts no CI. Git runs this hook for it all the same, and only its command line tells the two apart.
dry_run='(^| )(--dry[a-z-]*|-[a-zA-Z]*n[a-zA-Z]*)( |$)'
[[ ! "$(ps -ww -o command= -p "$PPID")" =~ $dry_run ]] || new=""
used="$(grep -sc . "$pushes")"
# The dispatch.sh of an older engine, which can still run after an update, sets no cap.
if [ -n "$new" ] && [ -n "${DISPATCH_CI_CAP:-}" ] && [ "${used:-0}" -ge "$DISPATCH_CI_CAP" ]; then
  over_cap "$1"
fi
if [ -x "$hook" ]; then
  if [ -n "$refs" ]; then printf '%s\n' "$refs"; fi | "$hook" "$@" || exit
fi
while read -r sha branch; do
  [ -n "$sha" ] || continue
  # The dispatch.sh of an older engine sets no cap here either.
  if [ -n "$new" ] && [ -n "${DISPATCH_REVIEW_CAP:-}" ]; then
    "$DISPATCH_ENGINE/reviews.sh" "$DISPATCH_REVIEWS" fetch "$DISPATCH_GH_REPO" "$branch" ||
      refuse "$1: could not read the reviews of its pull request. Push again."
    [ -n "${DISPATCH_LOCAL_REVIEW:-}" ] || "$DISPATCH_ENGINE/reviews.sh" "$DISPATCH_REVIEWS" gate || exit 1
  fi
  [ -z "${DISPATCH_LOCAL_REVIEW:-}" ] || "$DISPATCH_ENGINE/local-review.sh" "$sha" "$branch" < /dev/null || exit 1
done <<< "$heads"
[ -n "$new" ] || exit 0
# Another push can have used up the cap while the hooks above ran. So this check and the count are one step under a lock.
# shellcheck disable=SC2016
perl -e 'use Fcntl ":flock"; my ($file, $new, $cap) = @ARGV;
  open(my $pushes, "+>>", $file) or exit 1;
  flock($pushes, LOCK_EX) && seek($pushes, 0, 0) or exit 1;
  chomp(my @heads = <$pushes>);
  exit 0 if grep { $_ eq $new } @heads;
  exit 3 if $cap ne "" && @heads >= $cap;
  print $pushes "$new\n" and close($pushes) or exit 1' "$pushes" "$new" "${DISPATCH_CI_CAP:-}"
case "$?" in 0) ;; 3) over_cap "$1" ;; *) refuse "$1: could not count the push" ;; esac
