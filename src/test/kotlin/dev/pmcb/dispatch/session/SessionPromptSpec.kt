package dev.pmcb.dispatch.session

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.decide.defectThread
import dev.pmcb.dispatch.decide.roundTasks
import dev.pmcb.dispatch.decide.stateOf
import dev.pmcb.dispatch.git.Ready
import dev.pmcb.dispatch.github.Findings
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.comment
import dev.pmcb.dispatch.github.link
import dev.pmcb.dispatch.github.nodes
import dev.pmcb.dispatch.github.pullRequest
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.SystemProcessRunner
import dev.pmcb.dispatch.state.Attempt
import dev.pmcb.dispatch.state.ParkInput
import dev.pmcb.dispatch.state.Parked
import dev.pmcb.dispatch.state.ReportStage
import dev.pmcb.dispatch.state.Reported
import dev.pmcb.dispatch.state.RoundKind
import dev.pmcb.dispatch.state.Unparked
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import java.io.File
import java.nio.file.Path

private const val WRITE_PROMPT = $$"""
    set -u +B
    eval "$(sed -n -e '/^  : "${BASE_BRANCH:=/,/^  : "${MODE=/p' -e '/^sget() {/,/^}/p' \
      -e '/^merge_task() {/,/^}/p' -e '/^write_prompt() {/,/^}/p' dispatch.sh)"
    [ -z "$ROUND" ] || { [ "$ROUND" = FIX ] || merge_task; cat "$STATE/items"; } > "$STATE/ABC-1.round"
    write_prompt ABC-1
"""
private const val NEW_INPUT =
    "This ticket was parked: awaiting-human: Which one?. Since then there is a new input: comments."
private const val ROUND = "This session is a fix round or a conflict round."
private const val OWN_REVIEW = "If you review the diff yourself"
private const val INTERROGATE = "self-review.sh\" interrogate"
private val openItems =
    listOf(
        "- DEFECT at a.sh:5: ${link("discussion_r1")}",
        "- comment of a person (pull request): ${link("issuecomment-8")}",
    )
private val config =
    mapOf<Setting<*>, String>(
        Setting.GH_REPO to "example-owner/example-repo",
        Setting.GATES to """make a && make "b|c" \1""",
        Setting.LOCAL_REVIEW to ".github/workflows/review.yml",
    )
private val inputs =
    PromptInputs(
        ticket = "ABC-1",
        text = "Fix: the Thing #1\n\nIt is broken.\n",
        template = "Do @@TICKET@@ on @@BRANCH@@. Gate: @@GATES@@\n",
        checkout = Ready("dispatch/abc-1-fix-the-thing-1", Path.of("/work/abc-1")),
    )
private val parked = Parked(HEAD, "awaiting-human", "Which one?", inputs = null)
private val unparked = Unparked(HEAD, ParkInput.COMMENTS)

class SessionPromptSpec : FunSpec({
    val folder = tempdir()

    fun bashPrompt(of: PromptInputs, settings: Map<Setting<*>, String>, round: RoundKind?): String {
        fun file(name: String, text: String) = File(folder, name).writeText(text)
        folder.listFiles()?.forEach { it.delete() }
        file("prompt.md", of.template)
        file("ABC-1.md", of.text)
        file("items", openItems.joinToString("") { "$it\n" })
        val state = listOf("branch" to of.checkout.branch, "worktree" to of.checkout.folder, "unparked" to of.newInput)
        file("ABC-1.state", state.filter { it.second != null }.joinToString("") { (key, value) -> "$key=$value\n" })
        val variables = mapOf("PROMPT_FILE" to "$folder/prompt.md", "TICKETS" to "$folder", "STATE" to "$folder")
        val environment = settings.mapKeys { it.key.name } + variables + ("ROUND" to "${round ?: ""}")
        val outcome =
            SystemProcessRunner(mapOf("PATH" to System.getenv("PATH")))
                .run(Command(listOf("bash", "-c", WRITE_PROMPT), environment))
        outcome.errors shouldBe ""
        outcome.exitCode shouldBe 0
        return outcome.output
    }

    fun samePrompt(
        of: PromptInputs = inputs,
        vararg texts: Pair<Setting<*>, String>,
        round: RoundKind? = null,
    ): String {
        val all = config + texts
        val settings = Settings(all)
        val pull = pullRequest("reviewThreads" to nodes(defectThread), "comments" to nodes(comment("Rename it.")))
        val findings = Findings(pull, settings[Setting.FINDING_LABELS], defersNits = false)
        val tasks = round?.let { roundTasks(it, findings, settings) }.orEmpty()
        val prompt = sessionPrompt(of.copy(tasks = tasks), settings)
        withClue("$of $all $round") { prompt shouldBe bashPrompt(of, all, round) }
        return prompt
    }

    test("a new session gets the prompt of dispatch.sh") {
        val prompt = samePrompt()

        prompt shouldStartWith
            "Do ABC-1 on dispatch/abc-1-fix-the-thing-1. Gate: make a && make \"b|c\" \\1\n\nTicket ABC-1:\n\nFix: the"
        prompt shouldContain "\n## Edge cases\n"
        prompt shouldContain "gh pr create --draft"
        prompt shouldContain "push, and the engine parks the ticket, if a DEFECT that was already reported is back"
        listOf(NEW_INPUT, ROUND, OWN_REVIEW).forEach { prompt shouldNotContain it }
    }

    test("an unparked ticket names the new input until a session reports a result") {
        val open = stateOf(parked, unparked, Attempt(HEAD, 2, isAskedForEdgeCases = true))
        samePrompt(inputs.copy(newInput = open.newInput)) shouldContain "\n$NEW_INPUT\nLook at it before anything else"

        val resumed = open + Reported(HEAD, 7, ReportStage.IN_REVIEW)
        samePrompt(inputs.copy(newInput = resumed.newInput)) shouldBe samePrompt()
    }

    test("a resumed session gets the prompt with the branch and the worktree that it has") {
        val checkout = Ready("old/abc-1-other", Path.of("/other place/abc-1"))

        samePrompt(inputs.copy(template = "@@BRANCH@@ in @@WORKTREE@@\n", checkout = checkout)) shouldStartWith
            "old/abc-1-other in /other place/abc-1\n\nTicket ABC-1:\n"
    }

    test("a fix round lists what was open") {
        samePrompt(round = RoundKind.FIX) shouldContain
            "$ROUND This was open when it was queued. Handle all of it in this round:\n\n" +
            openItems.joinToString("\n", postfix = "\n\nThis is a headless session")
    }

    test("a conflict round starts with the merge of the base branch") {
        samePrompt(inputs, Setting.BASE_BRANCH to "develop", round = RoundKind.CONFLICT) shouldContain
            "round:\n\n- The pull request has merge conflicts with develop."
    }

    test("the new input comes before the round") {
        samePrompt(inputs.copy(newInput = NEW_INPUT), round = RoundKind.CONFLICT) shouldContain
            "what stopped the ticket.\n\n$ROUND"
    }

    test("the local review and the high-risk paths and deferred nits choose the text about reviews") {
        listOf("", ".github/workflows/review.yml").forEach { review ->
            listOf(null, "", " ", "**/auth/**").forEach { paths ->
                listOf("", "1").forEach { defers ->
                    val texts = listOf(Setting.LOCAL_REVIEW to review, Setting.DEFER_NITS to defers)
                    val risk = listOfNotNull(paths?.let { Setting.HIGH_RISK_PATHS to it })
                    val prompt = samePrompt(inputs, *(texts + risk).toTypedArray())
                    (OWN_REVIEW in prompt) shouldBe review.isEmpty()
                    (INTERROGATE in prompt) shouldBe (review.isEmpty() && paths != "")
                    ("🤖 dispatch: Deferred to <ticket>: <reason>" in prompt) shouldBe (defers == "1")
                }
            }
        }
    }

    test("every form of the finding labels gives the same list") {
        listOf(
            "" to "DEFECT, NEEDS JUSTIFICATION",
            "DEFECT" to "DEFECT",
            "DEFECT\nNEEDS JUSTIFICATION\nNIT" to "DEFECT, NEEDS JUSTIFICATION, NIT",
            "\nDEFECT\n\n\nNIT\n" to "DEFECT, NIT",
            "\n" to "",
            " \nDEFECT" to " , DEFECT",
            "A,B\nC, D" to "A, B, C,  D",
            "A\r\nB" to "A\r, B",
            "<pushes>\n@@TICKET@@\n$1 & \\1" to "<pushes>, @@TICKET@@, $1 & \\1",
        ).forEach { (labels, list) ->
            samePrompt(inputs, Setting.FINDING_LABELS to labels) shouldContain "- These findings block: $list. Fix"
        }
    }

    test("the prompt names the caps of reviews and pushes") {
        samePrompt().run {
            shouldContain("\n  5 reviews in total")
            shouldContain("may push 10 heads in total")
        }
        samePrompt(inputs, Setting.REVIEW_CAP to "1", Setting.CI_CAP to "123").run {
            shouldContain("\n  1 reviews in total")
            shouldContain("may push 123 heads in total")
        }
    }

    test("the marks of the template are filled as in dispatch.sh") {
        listOf(
            "" to "",
            "\n" to "\n",
            "no last newline" to "no last newline\n",
            "ends with more\n\n\n" to "ends with more\n\n\n",
            "no mark\n" to "no mark\n",
            "@@GH_REPO@@ @@BASE_BRANCH@@ @@WORKTREE@@" to "example-owner/example-repo main /work/abc-1\n",
            "@@TICKET@@@@TICKET@@ and\n@@TICKET@@\n" to "ABC-1ABC-1 and\nABC-1\n",
            "@@TICKET@@TICKET@@\n" to "ABC-1TICKET@@\n",
            "@@@TICKET@@@\n" to "@ABC-1@\n",
            "@@ticket@@ @@ TICKET @@ @@OTHER@@ @@TICKET@\n" to "@@ticket@@ @@ TICKET @@ @@OTHER@@ @@TICKET@\n",
            "@@TIC\nKET@@\n" to "@@TIC\nKET@@\n",
            "é @@TICKET@@ 🤖\r\n" to "é ABC-1 🤖\r\n",
            "% \\n $1 `x` $(x)\n" to "% \\n $1 `x` $(x)\n",
        ).forEach { (template, text) ->
            samePrompt(inputs.copy(template = template)) shouldStartWith "$text\nTicket ABC-1:\n"
        }
    }

    test("a value that contains a mark is filled only with the marks that come after it") {
        val marked = Ready("x/@@TICKET@@-@@BRANCH@@-@@BASE_BRANCH@@", Path.of("/work/abc-1"))
        val template = "@@BRANCH@@, @@GATES@@"
        val gates = Setting.GATES to "a & $1 \\1\n@@BRANCH@@ @@GATES@@\n"

        samePrompt(inputs.copy(template = template, checkout = marked), gates) shouldStartWith
            "x/@@TICKET@@-@@BRANCH@@-main, a & $1 \\1\n@@BRANCH@@ @@GATES@@\n\n\nTicket"
    }

    test("the text of the ticket stays as it is") {
        listOf("", "x", "x\n", "\n\nx\n\n", "a\r\nb", "é 🤖", "@@TICKET@@ <labels> % \\n $1 `x` $(x)\nEND\n").forEach {
            samePrompt(inputs.copy(text = it)) shouldContain "\nTicket ABC-1:\n\n$it\nAn earlier session may"
        }
    }
})
