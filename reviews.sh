#!/usr/bin/env bash
# reviews.sh <reviews file> <command>: the AI reviews of a ticket, and whether they still make progress.
# state/ABC-12.reviews has one line of JSON for each local review, and state/ABC-12.ci-reviews one for each review of the CI.
#   fetch <repository> <branch>  adds the last review of the open pull request, if it is a new one
#   stop      prints why no other review or fix round may start, or nothing. DISPATCH_REVIEW_CAP is the limit
#   gate      fails if "stop" prints something, and tells the engine that a push was refused for it
#   earlier   prints the DEFECTs so far, for the next local review
#   status    prints the number of reviews and the last DEFECT counts
#   reset <repository> <branch>  a parked ticket goes on, so what is there does not count any more
# shellcheck disable=SC2002,SC2016 # "cat" hides that a file is missing
set -u
umask 077
file="$1" ci="${1%.reviews}.ci-reviews" cap="${DISPATCH_REVIEW_CAP:-5}"

judge() { # <jq filter>; its input has the reviews that count, in their order, and their number
  cat "$ci" "$file" 2> /dev/null | jq -rs --argjson cap "$cap" '
    map(select(.old and .ci)) as $past | map(select(.old | not)) | to_entries | . as $all |
    # The CI can finish the review of a head after the local one of the next head, but it is about the older code.
    # So it comes right after that local one. Two reviews can have the same time, and then their place in the file decides.
    sort_by(.value as $one | [if $one.ci then [$all[] | select(.value.ci == null and .value.head == $one.head) | [.value.time, .key]] |
      max // [$one.time, ($all | length)] else [$one.time, .key] end, $one.pr // 0, $one.ci // 0]) | map(.value) |
    # Two pushes can run at once and record the same review.
    reduce .[] as $new ([]; if any(.[]; .pr == $new.pr and .ci == $new.ci and (.ci or .head == $new.head)) then . else . + [$new] end) |
    # The CI counts its own reviews of each pull request, so one that nobody has seen here counts too.
    {reviews: ., count: ((map(select(.ci == null)) | length) + ([map(select(.ci)) | group_by(.pr)[] | .[0].pr as $pr |
      (map(.ci) | max) - ([$past[] | select(.pr == $pr) | .ci] | max // 0)] | add // 0))} |
    def defects: .findings[]? | select(.severity == "DEFECT");
    def places: map(select(.path) | "\(.path):\(.line)") | join(", ") | if . == "" then . else ": " + . end;
    '"$1"
}
stop() { # finish_job in dispatch.sh parks a ticket whatever its session reported if the reason has the word DEFECT
  judge '.reviews[-1] as $new | .reviews[-2] as $old | ($new.defects // 0) as $now | ($old.defects // 0) as $prior |
    [$new | defects | select(.posted or .repeated)] as $back |
    # The engine also pushes a head that the local review refused, for the draft of a parked ticket. The review of the CI then
    # says again what the local one said, and nobody has had a chance to fix it.
    ($new.ci and any(.reviews[:-1][]; .ci == null and .head == $new.head and .defects > 0)) as $same |
    if $now > 0 and ($new.again or ($back != [] and any(.reviews[:-1][]; .defects > 0))) then
      "a DEFECT that was already reported is back\($back | places)"
    elif $now > 0 and $prior > 0 and $now >= $prior and ($same | not) then
      "the DEFECT count did not drop, from \($prior) to \($now)\([$new | defects] | places)"
    elif .count >= $cap then
      "all \($cap) reviews are used (REVIEW_CAP)" + if $now > 0 then ", and the last one found a DEFECT" else "" end
    else empty end | gsub("[[:cntrl:]]"; " ")'
}
fetch() { # <repository> <branch> [any text: also a review whose verdict is gone, because the next one runs]
  local answer line known
  known="$(cat "$ci" 2> /dev/null | jq -sc '{all: map(del(.findings)), urls: [.[].findings[]?.url]}')" || return 0 # "stop" fails for it too
  answer="$(gh api graphql -f owner="${1%%/*}" -f repo="${1#*/}" -f branch="$2" -f query='
    query($owner: String!, $repo: String!, $branch: String!) { repository(owner: $owner, name: $repo) {
      pullRequests(headRefName: $branch, states: OPEN, first: 30) { nodes {
        number isCrossRepository
        comments(last: 100) { nodes { author { login } url body } }
        reviewThreads(last: 100) { nodes { path line originalLine
          first: comments(first: 1) { nodes { author { login } url body } } } }
      } }
    } }' < /dev/null)" || return
  # The format is that of the shared review in pcold/actions. While a review runs, there is no verdict, but still the number of the one before.
  line="$(printf '%s' "$answer" | jq -c --argjson known "$known" --arg any "${3:-}" '
    def by_review: .author.login == "github-actions";
    [.data.repository.pullRequests.nodes[] | select(.isCrossRepository | not)][0] // empty | . as $pr |
    [.comments.nodes[] | select(by_review and (.body | startswith("<!-- claude-review -->"))) | .body][0] // empty |
    [splits("\r?\n")] as $lines |
    # A new pull request of the same branch starts at review 1 again.
    ([$known.all[] | select(.pr == $pr.number)] | last) as $last |
    def found($regex): [$lines[] | capture($regex) | .x];
    # The two records come before the notes of the review, and the verdict and the count after them.
    found("^<!-- claude-review-head: (?<x>[0-9a-f]{40}) ")[0] as $head |
    found("^\\*\\*Verdict: [A-Z ]+\\*\\* at `(?<x>[0-9a-f]{7,40})`$")[-1] as $at |
    (found("^<!-- claude-review-history: (?<x>[0-9]+) ")[0] // "1" | tonumber) as $number |
    (found("^<!-- claude-review-history: [0-9]+ .*?(?<x>[^ ]+) -->$")[0] == "repeated-defect") as $repeated |
    (found("^- DEFECT: (?<x>[0-9]+)$")[-1] // "0" | tonumber) as $defects |
    select($head and ($any != "" or ($at and ($head | startswith($at)))) and $number > ($last.ci // 0)) |
    # The review writes a comment only for a new finding, but counts every one that still stands. Its time says nothing,
    # because the head can be older than the comments on the one before.
    [($pr.reviewThreads.nodes[] | {path, line: (.line // .originalLine)} + .first.nodes[0]), $pr.comments.nodes[] |
      select(by_review) | . as $comment | select($known.urls | index([$comment.url]) | not) | .body |
      capture("^(`(?<path>.+?):(?<line>[0-9]+)` )?\\*\\*DEFECT\\*\\* ") |
      {severity: "DEFECT", path: ($comment.path // .path), line: ($comment.line // .line), url: $comment.url, body: $comment.body}] as $new |
    {pr: $pr.number, ci: $number, time: now, head: $head, defects: $defects, findings: $new, again: ($defects > 0 and $last != null and ($last.old | not) and
      ($repeated or $defects > ($new | length) or ($last.defects > 0 and $last.head == $head)))}')" || return
  [ -z "$line" ] || printf '%s\n' "$line" >> "$ci"
}

case "$2" in
  fetch) fetch "$3" "$4" ;;
  stop) stop ;;
  gate)
    why="$(stop)" || { echo "dispatch: refused to push, because the record of the reviews is damaged: $file or $ci. End with DISPATCH_RESULT: parked review-cap" >&2; exit 1; }
    [ -n "$why" ] || exit 0
    echo "$why" > "$DISPATCH_PUSH_GUARD/refused"
    echo "dispatch: refused to push, because $why. End with DISPATCH_RESULT: parked review-cap" >&2
    exit 1
    ;;
  earlier) judge '.reviews[] | defects | "- " + (if .path then "\(.path):\(.line): " else "" end) + .body' ;;
  status) judge '"reviews=\(.count) defects=\(.reviews[-5:] | map(.defects) | join(","))"' ;;
  reset)
    for name in "$file" "$ci"; do
      # A damaged one is kept under another name, and the empty file still says that the ticket has had local reviews.
      [ ! -s "$name" ] || jq '.old = true' "$name" > /dev/null || { cat "$name" >> "$name.damaged" && : > "$name"; } || exit 1
    done
    # Nobody has read a review that the CI finished after the ticket was parked, and it is not one of the new ones.
    fetch "$3" "$4" any || exit 1
    for name in "$file" "$ci"; do
      [ -s "$name" ] || continue
      jq -c '.old = true' "$name" > "$name.tmp" && mv -f "$name.tmp" "$name" || exit 1
    done
    ;;
esac
