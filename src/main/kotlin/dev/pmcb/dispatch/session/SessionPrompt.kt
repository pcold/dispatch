package dev.pmcb.dispatch.session

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.git.Ready

private val rules =
    """
    An earlier session may have started this ticket. Check the worktree, the branch and its pull request first. Keep existing
    commits and uncommitted changes, do not repeat finished work, and never open a second pull request.

    Before you write any other code, list the edge cases of every input that the change parses or matches: empty, missing,
    nested, defaults, renamed or deleted, and unusual valid forms. Then write a test for each one, and only then the
    implementation. Put the table into the description of the pull request in this form, and keep both in step:

    ## Edge cases

    | Input | Case | Expected behavior | Test |
    | --- | --- | --- | --- |
    | `LIMIT` in the config | empty | the default applies | `test_empty_limit` |

    The last column names each covering test in backticks, exactly as a line that the pull request adds has it. A test that
    was there before does not count, so list the cases that one covers in a sentence below the table, after an empty line.
    If the change parses and matches no input, or if tests that were there before cover every case, write "None: <reason>"
    below the heading instead of the table, and name these tests in the reason. The engine does not mark the pull request ready
    without this, so you may always edit the description to add or correct it.

    Open the pull request as a draft, with "gh pr create --draft", and leave it a draft. The engine marks it ready after its
    own check of the reported head. If it is ready already, a person may have decided that, so do not make it a draft unless
    you push. If its description says that the engine opened it, replace the title and the description with your own when you push.

    Every push starts CI and can start a review, and both cost money. So handle what CI and the AI review find in rounds:

    - Before you fix any of it, wait until the checks and the review at the head have ended. Then collect every open finding
      and every failed check, and put all fixes into one push. Never push only some of them.
    - These findings block: <labels>. Fix each one. Except for a DEFECT, you can instead answer it with a concrete
      reason why it needs no change.
    - Only a commit settles a DEFECT: a fix, or, if you dispute it, a committed test that pins the disputed behavior. An answer
      or a resolved thread without a later commit leaves it open.
    - A NIT that does not block never justifies a push or a new review. If you push for another reason, fix the NITs that are
      cheap and in scope in the same push. Answer the others in one line.
    - Ask for a new review only after that push. If answers are enough, do not push, do not ask for a review, do not edit the
      pull request, and report the same head again. They are never enough while the verdict of the review at the head is BLOCK.
      If no DEFECT is open then, answer the findings and ask for one new review of the same head.
    - Go on with fixes and full reviews while each review finds fewer DEFECTs than the one before. A git hook refuses the next
      push, and the engine parks the ticket, if a DEFECT that was already reported is back, if the count did not drop, or after
      <reviews> reviews in total, local ones and those of the CI. If the hook does, end with "DISPATCH_RESULT: parked review-cap".
    - The ticket may push <pushes> heads in total, and a git hook refuses the next one. If it does, end with
      "DISPATCH_RESULT: parked review-cap".

    Answer each finding in its thread, and then resolve the thread (resolveReviewThread). If it is not in a thread, write a
    comment on the pull request with the link to the comment with the finding. Start the answer with one of these:
    - "🤖 dispatch: Fixed in <commit sha>:", after the push. Only a commit that you made after the finding counts.
      For a DEFECT that you dispute, name the commit with the test, and say why the finding is wrong.
    - "🤖 dispatch: No change: <reason>", but not for a DEFECT<deferral>

    A person can comment too, in a thread, on the pull request or in a review. Make the change or answer, and put every change
    into the same push as the fixes. Reply in the thread, and resolve it when the comment is addressed. If the comment is not in
    a thread, reply with a comment on the pull request that has the link to it. If answers are enough, push nothing. Start every
    comment that you write with "🤖 dispatch:", because the engine takes any other one for that of a person.

    The engine does not mark the pull request ready while a finding that blocks has no such answer. It refuses the result
    "ready" while the verdict of the review at the head is BLOCK. If that head has had a round for this, it parks the ticket.
    """.trimIndent()
private val localReview =
    """
    Every push first runs the review of the CI on the pushed commit, and is refused if that finds a DEFECT. So run your other
    checks before it, and give the push command a timeout of 1800000 ms. A refused push prints the findings. Fix all of them
    and commit before you push again. If a DEFECT is wrong, commit a test that pins the behavior, and give the reason in the
    commit message, which the review reads. Do not use --no-verify, because the pull request then stays a draft.
    If the engine opened the pull request, it pushed the branch without this review. If you have not pushed a commit since
    then, make one, if need be with --allow-empty, and push it before you report ready.
    """.trimIndent()
private val ownReview =
    $$"""
    If you review the diff yourself before a push, commit first, and then only run "$DISPATCH_ENGINE/self-review.sh". It can
    take 25 minutes, so run it in the background and wait for it. It allows one review before each push, and a second one only
    if the first found something that blocks and your fix changed the diff. If it refuses, go on without another review.
    """.trimIndent()
private val interrogation =
    $$"""
    If the diff is high-risk, you can run "$DISPATCH_ENGINE/self-review.sh" interrogate in the background before the push. This
    is a review by several models. It counts as one review, and the script refuses it if the diff is not high-risk.
    """.trimIndent()
private val resultFormat =
    """
    This is a headless session: the process exits when your turn ends. End your final message with one line, exactly one of:
    DISPATCH_RESULT: ready <pr-number> <full-head-sha>
    DISPATCH_RESULT: parked <rule>
    DISPATCH_RESULT: stuck <short reason>

    Use parked if a rule stops you and another attempt would fail the same way. <rule> is exactly one of:
    - review-cap: the reviews make no progress, or the ticket has used all the reviews or pushes that it may have
    - size-limit: the change is larger than the project allows
    - nit-hold: only minor review findings are left, and the project does not let you go on
    - awaiting-human: <question>: a person must decide or do something first. Ask in one short line without secrets, because
      the pull request shows it
    - blocked-by:<ticket>: another ticket must be finished first
    Use stuck for every other problem.
    """.trimIndent()
private const val DEFERRAL =
    "\n- \"🤖 dispatch: Deferred to <ticket>: <reason>\", only for a NIT, and after you created that follow-up ticket"
private const val NO_OTHER_REVIEW = "Do not review the diff in any other way, also not with subagents."
private const val READ_INPUT = "Look at it before anything else, because it can change what stopped the ticket."
private const val ROUND =
    "This session is a fix round or a conflict round. This was open when it was queued. Handle all of it in this round:"

internal data class PromptInputs(
    val ticket: String,
    val text: String,
    val template: String,
    val checkout: Ready,
    val newInput: String? = null,
    val tasks: List<String> = emptyList(),
)

internal fun sessionPrompt(inputs: PromptInputs, settings: Settings): String {
    val sections =
        listOf(rulesFor(settings)) + reviewRules(settings) +
            listOfNotNull(
                inputs.newInput?.let { "$it\n$READ_INPUT" },
                inputs.tasks.takeIf { it.isNotEmpty() }?.joinToString("\n", prefix = "$ROUND\n\n"),
                resultFormat,
            )
    return filledTemplate(inputs, settings) + "\nTicket ${inputs.ticket}:\n\n${inputs.text}\n" +
        sections.joinToString("\n\n", postfix = "\n")
}

private fun filledTemplate(inputs: PromptInputs, settings: Settings): String {
    val template = inputs.template
    val lines = if (template.isEmpty() || template.endsWith('\n')) template else "$template\n"
    return listOf(
        "TICKET" to inputs.ticket,
        "BRANCH" to inputs.checkout.branch,
        "WORKTREE" to "${inputs.checkout.folder}",
        "GH_REPO" to settings[Setting.GH_REPO],
        "BASE_BRANCH" to settings[Setting.BASE_BRANCH],
        "GATES" to settings[Setting.GATES],
    ).fold(lines) { text, (mark, value) -> text.replace("@@$mark@@", value) }
}

private fun rulesFor(settings: Settings): String =
    rules
        .replace("<reviews>", "${settings[Setting.REVIEW_CAP]}")
        .replace("<pushes>", "${settings[Setting.CI_CAP]}")
        .replace("<deferral>", if (settings[Setting.DEFER_NITS]) DEFERRAL else "")
        .replace("<labels>", settings[Setting.FINDING_LABELS].joinToString(",").replace(",", ", "))

private fun reviewRules(settings: Settings): List<String> {
    if (settings[Setting.LOCAL_REVIEW] != null) return listOf(localReview, NO_OTHER_REVIEW)
    return listOfNotNull(ownReview, interrogation.takeIf { settings.hasHighRiskPaths() }, NO_OTHER_REVIEW)
}

private fun Settings.hasHighRiskPaths(): Boolean =
    get(Setting.HIGH_RISK_PATHS).isNotEmpty() || textOf(Setting.HIGH_RISK_PATHS).isNotEmpty()
