#!/usr/bin/env bash
# self-review.sh [interrogate]
# Reviews the commits of the ticket's branch in a Claude session of its own, before they are pushed. A dispatched session
# runs it. It allows one review before each push, and a second one only if the first found something that blocks and the
# diff has changed since. "interrogate" is a review by several models, which counts as one and needs a high-risk diff.
# With LOCAL_REVIEW, the reviews of the pushes use up this limit, so it refuses both kinds.
# Exit code 0: reviewed. 1: failed, which does not count as a review. 3: refused.
set -u
kind="${1:-review}" n=0 result="" risky="" globs=()
guard="${DISPATCH_PUSH_GUARD:?self-review.sh runs only in a dispatched session}"
engine="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
[ -n "${DISPATCH_REVIEW_CONTRACT:-}" ] || { echo "dispatch: the engine was updated while it ran. Restart the dispatcher." >&2; exit 1; }
case "$kind" in review | interrogate) ;; *) echo "usage: self-review.sh [interrogate]" >&2; exit 1 ;; esac
# Only one at a time, so that two cannot both be the first. The lock also stops the review when the job ends.
if [ "${DISPATCH_REVIEW_LOCK:-}" != "$guard/self-review.lock" ]; then
  export DISPATCH_REVIEW_LOCK="$guard/self-review.lock" DISPATCH_BUILD_LOCK="${BUILD_LOCK:-}"
  BUILD_LOCK="$DISPATCH_REVIEW_LOCK" exec "$engine/build-lock.sh" "$BASH" "$engine/self-review.sh" "$@"
fi
export BUILD_LOCK="$DISPATCH_BUILD_LOCK" # a build in the review must not wait for the lock of the review

log() { printf '%s %s: %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "${guard##*/}" "$*" >> "${guard%/push-guard/*}/dispatch.log"; }
refuse() { log "refused a self-review ($kind): $*"; echo "dispatch: refused a self-review: $*" >&2; exit 3; }
failed() { log "a self-review ($kind) failed: $*"; echo "dispatch: the self-review failed: $*" >&2; exit 1; }

[ -z "${DISPATCH_LOCAL_REVIEW:-}" ] || refuse "every push runs the local review already"
range="origin/$DISPATCH_BASE_BRANCH...HEAD"
cd "$(git rev-parse --show-toplevel)" || failed "not in the worktree"
[ -z "$(git status --porcelain --untracked-files=no)" ] || failed "commit your changes first"
git diff --quiet "$range"
case "$?" in 0) failed "there is no diff" ;; 1) ;; *) failed "git diff failed" ;; esac
diff="$(git diff "$range" | git hash-object --stdin)"

# Each line of the file is one review: the last push before it, its diff and its result.
pushed="$(tail -n 1 "$guard/pushes" 2> /dev/null)"
pushed="${pushed:-none}"
while read -r push reviewed found; do
  [ "$push" != "$pushed" ] || { n=$((n + 1)); last="$reviewed" result="$found"; }
done < <(cat "$guard/self-reviews" 2> /dev/null)
[ "$n" -lt 2 ] || refuse "there were two before this push already"
if [ "$n" = 1 ]; then
  [ "$result" = blocking ] || refuse "the first one before this push found nothing that blocks"
  [ "$last" != "$diff" ] || refuse "the diff has not changed since the first one"
fi
if [ "$kind" = interrogate ]; then
  read -ra globs <<< "$DISPATCH_HIGH_RISK_PATHS"
  # Without a pathspec, git would list every file.
  [ "${#globs[@]}" = 0 ] || risky="$(git diff --name-only "$range" -- "${globs[@]/#/:(glob)}")"
  [ -n "$risky" ] || refuse "the diff is not high-risk, because it changes nothing in HIGH_RISK_PATHS"
  options=(--permission-mode "$DISPATCH_PERMISSION_MODE") # it proves its findings with runs
else
  options=(--permission-mode default) # without a person to ask, this refuses everything except reading
fi

labels="${DISPATCH_BLOCKING_LABELS:-none}"
prompt() {
  [ "$kind" = review ] || echo /interrogate
  cat << END
Review the whole diff "git diff $range" of this repository, as its CI review does. Follow $DISPATCH_REVIEW_CONTRACT if that
file exists. Read the code around a line before you report it. Do not change the branch or its files, and never push.

Start each finding with its place and its severity, such as "src/a.sh:12 **DEFECT**". These severities block:
${labels//,/, }. A preference that no rule covers is a **NIT**, which does not block.

End your final message with one line, exactly one of:
SELF_REVIEW: blocking
SELF_REVIEW: clean
Use blocking if at least one finding has a severity that blocks. Use clean if there are only NITs or no findings.
END
}
# shellcheck source=/dev/null
. "$engine/subscription-only.sh" || failed "subscription-only.sh is missing"
log "self-review $((n + 1)) before this push ($kind)"
# At the time limit, what the review started must end too.
# shellcheck disable=SC2016
out="$(prompt | perl -e 'my ($limit, $kill_tree) = splice(@ARGV, 0, 2); my $pid = fork // exit 126;
  if (!$pid) { exec @ARGV or exit 127 }
  $SIG{ALRM} = sub { system($kill_tree, $pid); exit 124 };
  alarm $limit; waitpid $pid, 0; exit($? & 127 ? 125 : $? >> 8)' 1500 "$engine/kill-tree.sh" \
  claude -p --model opus "${options[@]}")" ||
  failed "claude ended with exit code $?"
result="$(printf '%s\n' "$out" | sed -nE 's/^[*`]*SELF_REVIEW: *([a-z]+).*/\1/p' | tail -n 1)"
case "$result" in blocking | clean) ;; *) printf '%s\n' "$out"; failed "it reported no result" ;; esac
echo "$pushed $diff $result" >> "$guard/self-reviews" || failed "could not save its result"
printf '%s\n' "$out" # last, because the review must also count if nobody reads all of its output
