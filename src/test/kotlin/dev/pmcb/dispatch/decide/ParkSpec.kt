package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.StateType
import dev.pmcb.dispatch.decide.PullRequestDecision.Read
import dev.pmcb.dispatch.decide.PullRequestPlan.Steps
import dev.pmcb.dispatch.decide.PullRequestStep.OpenDraft
import dev.pmcb.dispatch.decide.PullRequestStep.Queue
import dev.pmcb.dispatch.decide.PullRequestStep.Save
import dev.pmcb.dispatch.decide.SessionAction.MakeDraft
import dev.pmcb.dispatch.decide.SessionAction.Park
import dev.pmcb.dispatch.decide.SessionAction.Resume
import dev.pmcb.dispatch.events.TicketEvent
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.Answer.Known
import dev.pmcb.dispatch.github.FIX
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.comment
import dev.pmcb.dispatch.github.json
import dev.pmcb.dispatch.github.nodes
import dev.pmcb.dispatch.github.thread
import dev.pmcb.dispatch.observed.ObservedPullRequest
import dev.pmcb.dispatch.observed.TicketText
import dev.pmcb.dispatch.observed.blockersOf
import dev.pmcb.dispatch.state.Attempt
import dev.pmcb.dispatch.state.EventType
import dev.pmcb.dispatch.state.ParkInput
import dev.pmcb.dispatch.state.ParkInputs
import dev.pmcb.dispatch.state.Parked
import dev.pmcb.dispatch.state.Unparked
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.time.Instant

private const val DRAFT_TEXT =
    "🤖 dispatch: The engine opened this draft because ABC-1 is parked and its branch had no pull request. " +
        "The commit status `dispatch/state` says why it is parked."
private val silent = Answer.Missing("HTTP 502")
private val nothing = Steps(emptyList(), "")
private val quiet = ParkInputs(FIX, null, null, null, null, resolvedThreads = 0)
private val none = quiet.copy(base = null)
private val attempt = Attempt(HEAD, 4, isAskedForEdgeCases = false)
private val opened = OpenDraft("ABC-1: Add it", DRAFT_TEXT)
private val rules =
    listOf("review-cap", "size-limit", "nit-hold", "awaiting-human", "blocked-by:ABC-9", "blocker-canceled:ABC-9")

private val byPerson = thread(null, resolved = true, resolvedBy = "person")
private val labeled = "labelEvents" to nodes(ready(0).replace("ReadyForReview", "Labeled"))
private val approved = "reviews" to nodes(comment("", "pullrequestreview-5", state = "APPROVED"))
private val resolved = "reviewThreads" to nodes(byPerson)
private val changes =
    listOf(
        labeled to ParkInput.LABELS,
        commented to ParkInput.COMMENTS,
        marks(ready(0)) to ParkInput.READY,
        approved to ParkInput.APPROVAL,
        resolved to ParkInput.THREADS,
    )
private val ownDraft = "body" to json(DRAFT_TEXT)

private val merged = BlockerAnswer(Known(true), linear = null)
private val done = BlockerAnswer(Known(false), StateType.COMPLETED)
private val started = BlockerAnswer(Known(false), StateType.STARTED)
private val canceled = BlockerAnswer(Known(false), StateType.CANCELED)
private val unanswered = BlockerAnswer(silent, linear = null)

private fun parked(rule: String = "size-limit", blocker: String? = null, inputs: ParkInputs? = quiet) =
    Parked(HEAD, rule, detail = "", inputs, blocker)

private fun reading(
    pull: ObservedPullRequest?,
    base: Answer<String> = Known(FIX),
    text: String = "",
    blockers: Map<String, BlockerAnswer> = emptyMap(),
) = ParkReading("ABC-1", Known(pull), base, at(0), TicketText(text, blockersOf(text, "ABC")), blockers)

private fun inputsIn(vararg fields: Pair<String, String>, inputs: ParkInputs? = quiet) =
    decideParked(reading(observed(*fields)), stateOf(parked(inputs = inputs)))

private fun blockersIn(record: Parked, vararg blockers: Pair<String, BlockerAnswer>, text: String = "") =
    decideParked(reading(pull = null, text = text, blockers = blockers.toMap()), stateOf(record))

private fun PullRequestPlan.steps() = shouldBeInstanceOf<Steps>().steps

private fun PullRequestPlan.records() = steps().filterIsInstance<Save>().flatMap { it.records }

private fun PullRequestPlan.input() = records().filterIsInstance<Unparked>().singleOrNull()?.input

private fun PullRequestPlan.rule() = records().filterIsInstance<Parked>().singleOrNull()?.rule

private fun finished(vararg tickets: String) =
    listOf(
        Save(listOf(Unparked(null, ParkInput.BLOCKER, tickets.toList()))),
        Resume(0, "no longer parked, because of a change: blocker"),
    )

private fun parkEvent(key: String, note: String) = Queue(TicketEvent(EventType.PARKED, "ABC-1", key, note = note))

class ParkSpec : FunSpec({
    test("each new input unparks a ticket that is parked for any reason") {
        rules.forEach { rule ->
            val answer = if (rule.startsWith(BLOCKER_CANCELED)) canceled else started

            fun inputOf(base: String, vararg fields: Pair<String, String>) =
                decideParked(
                    reading(observed(*fields), Known(base), blockers = mapOf("ABC-9" to answer)),
                    stateOf(parked(rule, "ABC-9")),
                ).input()
            withClue(rule) {
                changes.forEach { (field, input) -> inputOf(FIX, field) shouldBe input }
                inputOf(HEAD) shouldBe ParkInput.BASE
                inputOf(FIX) shouldBe null
            }
        }
    }

    test("of several new inputs the last one in the order of the table is named") {
        val reviews = "reviews" to nodes(comment("", "pullrequestreview-5", state = "APPROVED"))
        val fields = listOf(labeled, commented, marks(ready(0)), reviews, resolved)
        fields.indices.forEach { last ->
            val seen = fields.take(last + 1).toTypedArray()
            decideParked(reading(observed(*seen), Known(HEAD)), stateOf(parked())).input() shouldBe changes[last].second
        }
    }

    test("an input that is not newer than the recorded one changes nothing") {
        val seen = ParkInputs(FIX, at(0), at(0), at(0), at(0), resolvedThreads = 1)
        inputsIn(*changes.map { it.first }.toTypedArray(), inputs = seen) shouldBe nothing
        inputsIn() shouldBe nothing
        inputsIn(inputs = quiet.copy(label = at(1), comment = at(1))) shouldBe nothing
        inputsIn(labeled, commented, inputs = quiet.copy(label = at(1), comment = at(1))) shouldBe nothing
    }

    test("a thread that a person opens and resolves again counts") {
        val two = quiet.copy(resolvedThreads = 2)
        val one = quiet.copy(resolvedThreads = 1)
        inputsIn(resolved, inputs = two) shouldBe Steps(listOf(Save(listOf(parked(inputs = one)))), "")
        inputsIn("reviewThreads" to nodes(byPerson, byPerson), inputs = one).input() shouldBe ParkInput.THREADS
    }

    test("inputs that were not recorded are recorded and do not unpark") {
        val now = ParkInputs(FIX, at(0), at(0), at(0), at(0), resolvedThreads = 1)
        inputsIn(*changes.map { it.first }.toTypedArray(), inputs = null) shouldBe
            Steps(listOf(Save(listOf(parked(inputs = now)))), "")
        decideParked(reading(pull = null), stateOf(parked(inputs = null))) shouldBe
            Steps(listOf(Save(listOf(parked(inputs = none)))), "")
    }

    test("the first pull request unparks unless the engine opened it") {
        inputsIn(inputs = none).input() shouldBe ParkInput.BASE
        inputsIn("body" to json(""), inputs = none).input() shouldBe ParkInput.BASE
        inputsIn("body" to json("Text. $DRAFT_TEXT"), inputs = none).input() shouldBe ParkInput.BASE
        inputsIn(ownDraft, inputs = none) shouldBe Steps(listOf(Save(listOf(parked()))), "")
        inputsIn(ownDraft, commented, inputs = none).input() shouldBe ParkInput.COMMENTS
        decideParked(reading(observed(ownDraft), Known(HEAD)), stateOf(parked())).input() shouldBe ParkInput.BASE
    }

    test("a closed pull request keeps its ticket parked") {
        changes.forEach { (field, _) -> inputsIn(field, "state" to json("CLOSED")) shouldBe nothing }
    }

    test("a parked ticket stays as it is while GitHub does not answer") {
        listOf(parked(), parked(inputs = null), parked("awaiting-human")).forEach { record ->
            withClue(record) {
                decideParked(reading(observed(commented), silent), stateOf(record)) shouldBe
                    Steps(emptyList(), "", "HTTP 502")
                decideParked(reading(null).copy(pull = silent), stateOf(record)) shouldBe
                    Steps(emptyList(), "", "HTTP 502")
            }
        }
        val waiting = stateOf(parked("blocked-by:ABC-9", "ABC-9"))
        decideParked(reading(null, blockers = mapOf("ABC-9" to merged)).copy(pull = silent), waiting).steps() shouldBe
            emptyList()
    }

    test("a finished blocker unparks the ticket once") {
        listOf(merged, done, BlockerAnswer(silent, StateType.COMPLETED), BlockerAnswer(Known(true), StateType.CANCELED))
            .forEach {
                withClue(it) {
                    val record = parked("blocked-by:ABC-9", "ABC-9")
                    blockersIn(record, "ABC-9" to it).steps() shouldBe finished("ABC-9")
                    blockersIn(record.copy(rule = "blocker-canceled:ABC-9"), "ABC-9" to it).steps() shouldBe
                        finished("ABC-9")
                }
            }
        blockersIn(parked("size-limit", "ABC-9"), "ABC-9" to merged) shouldBe nothing
        val unparked = Unparked(null, ParkInput.BLOCKER, listOf("ABC-9"))
        val state = stateOf(parked("blocked-by:ABC-9", "ABC-9"), unparked, attempt)
        decideParked(reading(null, blockers = mapOf("ABC-9" to merged)), state) shouldBe nothing
        state.finishedBlockers shouldBe setOf("ABC-9")
    }

    test("a finished blocker makes the pull request a draft before the resume") {
        val state = stateOf(parked("blocked-by:ABC-9", "ABC-9"))
        val answers = mapOf("ABC-9" to merged)
        decideParked(reading(observed(open), silent, blockers = answers), state).steps().first() shouldBe
            MakeDraft("a resume is queued: a change: blocker")
        decideParked(reading(observed(open, markedByPerson), blockers = answers), state) shouldBe Read.LAST_PUSH
    }

    test("a blocker that is not finished keeps the ticket parked") {
        val others = StateType.entries - StateType.COMPLETED - StateType.CANCELED
        val answers =
            others.map { BlockerAnswer(Known(false), it) } + BlockerAnswer(Known(false), null) +
                BlockerAnswer(silent, StateType.STARTED) + BlockerAnswer(silent, StateType.CANCELED) + unanswered
        answers.forEach {
            withClue(it) { blockersIn(parked("blocked-by:ABC-9", "ABC-9"), "ABC-9" to it) shouldBe nothing }
        }
        blockersIn(parked("blocked-by:ABC-9", "ABC-9")) shouldBe nothing
    }

    test("a parked ticket waits for the blocker that its session named and for those in its file") {
        val text = "Blocked by: 8, ABC-7"
        val record = parked("blocked-by:ABC-9", "ABC-9")

        fun plan(named: BlockerAnswer, first: BlockerAnswer, second: BlockerAnswer) =
            blockersIn(record, "ABC-9" to named, "ABC-8" to first, "ABC-7" to second, text = text)
        plan(started, merged, merged) shouldBe nothing
        plan(merged, started, started) shouldBe
            Steps(listOf(Save(listOf(record.copy(rule = "blocked-by:ABC-8")))), "blocked-by:ABC-8")
        plan(merged, merged, started).rule() shouldBe "blocked-by:ABC-7"
        plan(started, started, canceled).rule() shouldBe "blocker-canceled:ABC-7"
        plan(merged, done, merged).steps() shouldBe finished("ABC-9", "ABC-8", "ABC-7")
    }

    test("an item that is no ticket of the team keeps the ticket parked") {
        val record = parked("blocked-by:ABC-9", "ABC-9")
        listOf("the new key" to "the new key", "XYZ-3" to "xyz-3", "ABC-0" to "abc-0").forEach { (item, shown) ->
            blockersIn(record, "ABC-9" to merged, text = "Blocked by: $item").rule() shouldBe
                "blocked-by:'$shown', which is not a ABC ticket"
        }
        listOf("none", "-", "nothing").forEach {
            blockersIn(record, "ABC-9" to merged, text = "Blocked by: $it").steps() shouldBe finished("ABC-9")
        }
    }

    test("a canceled blocker parks the ticket again with its recorded inputs") {
        val state = stateOf(attempt, parked("blocked-by:ABC-9", "ABC-9"))
        decideParked(reading(observed(open, commented), blockers = mapOf("ABC-9" to canceled)), state).steps() shouldBe
            listOf(
                MakeDraft("the ticket is about to be parked: blocker-canceled:ABC-9"),
                parkEvent("4-${at(0).epochSeconds}", "blocker-canceled:ABC-9"),
                Save(listOf(parked("blocker-canceled:ABC-9", "ABC-9"))),
            )
    }

    test("a canceled blocker is no news until it is open again or finished") {
        val record = parked("blocker-canceled:ABC-9", "ABC-9")
        listOf(canceled, unanswered, BlockerAnswer(silent, StateType.CANCELED), BlockerAnswer(Known(false), null))
            .forEach { withClue(it) { blockersIn(record, "ABC-9" to it) shouldBe nothing } }
        blockersIn(record, "ABC-9" to started) shouldBe
            Steps(listOf(Save(listOf(record.copy(rule = "blocked-by:ABC-9")))), "blocked-by:ABC-9")
        blockersIn(record, "ABC-9" to started, "ABC-8" to canceled, text = "Blocked by: 8").rule() shouldBe
            "blocker-canceled:ABC-8"
    }

    test("a canceled blocker that was removed from the file unparks a ticket whose session did not name it") {
        val record = parked("blocker-canceled:ABC-9")
        blockersIn(record, "ABC-9" to canceled, text = "Blocked by: 9") shouldBe nothing
        blockersIn(record, "ABC-9" to canceled).steps() shouldBe finished()
    }

    test("each reason parks after the draft with its event and the inputs of now") {
        (rules - "blocker-canceled:ABC-9").forEach { rule ->
            withClue(rule) {
                val blocker = "ABC-9".takeIf { rule.startsWith(BLOCKED_BY) }
                planPark(Park(rule, "Which key?"), reading(observed(open, commented)), stateOf(attempt)) shouldBe
                    Steps(
                        listOf(
                            MakeDraft("the ticket is about to be parked: $rule"),
                            parkEvent("4", "$rule: Which key?"),
                            Save(listOf(Parked(HEAD, rule, "Which key?", quiet.copy(comment = at(0)), blocker))),
                        ),
                        "$rule: Which key?",
                    )
            }
        }
    }

    test("a canceled blocker parks a ticket that never started") {
        planPark(Park("blocker-canceled:ABC-9"), reading(pull = null), stateOf()).steps() shouldBe
            listOf(
                parkEvent("0-${at(0).epochSeconds}", "blocker-canceled:ABC-9"),
                Save(listOf(Parked(null, "blocker-canceled:ABC-9", "", none))),
            )
    }

    test("a park keeps the ready mark of a person until a later push") {
        fun planOf(lastPush: Answer<Instant?>?) =
            planPark(Park("nit-hold"), reading(observed(open, markedByPerson)).copy(lastPush = lastPush), stateOf())
        planOf(null) shouldBe Read.LAST_PUSH
        planOf(Known(at(1))).steps().filterIsInstance<MakeDraft>() shouldBe emptyList()
        planOf(Known(at(3))).steps().first() shouldBe MakeDraft("the ticket is about to be parked: nit-hold")
        planOf(silent).steps() shouldBe emptyList()
    }

    test("a ticket is not parked while nobody knows its pull request but it parks without its inputs") {
        planPark(Park("nit-hold"), reading(null).copy(pull = silent), stateOf()) shouldBe
            Steps(emptyList(), "nit-hold", "HTTP 502")
        planPark(Park("nit-hold"), reading(observed(), silent), stateOf()).records() shouldBe
            listOf(parked("nit-hold", inputs = null))
    }

    test("a branch with commits and without a pull request gets a draft") {
        val commits = reading(pull = null, text = "\n## Add it\nText").copy(hasCommits = true)
        planPark(Park("nit-hold"), commits, stateOf(attempt)).steps() shouldBe
            listOf(parkEvent("4", "nit-hold"), opened, Save(listOf(Parked(null, "nit-hold", "", none))))
        opened.mustSucceed shouldBe false
        decideParked(commits, stateOf(parked())) shouldBe Steps(listOf(opened), "")
        decideParked(commits, stateOf(parked(inputs = null))) shouldBe
            Steps(listOf(opened, Save(listOf(parked(inputs = none)))), "")
        val closed = commits.copy(pull = Known(observed("state" to json("CLOSED"))))
        decideParked(closed, stateOf(parked())) shouldBe nothing
        planPark(Park("nit-hold"), closed, stateOf()).steps().filterIsInstance<OpenDraft>() shouldBe emptyList()
    }

    test("the title of the draft names its own ticket") {
        mapOf(
            "# ABC-1: Add it\nText" to "ABC-1: Add it",
            "ABC-1 Add it" to "ABC-1 Add it",
            "ABC-1" to "ABC-1",
            "ABC-10: follow-up" to "ABC-1: ABC-10: follow-up",
            "\r\n  \n###Add it\r\n" to "ABC-1: Add it",
            "" to "ABC-1",
            "##\nText" to "ABC-1",
            "Use ghp_secret1" to "ABC-1: Use [redacted]",
            "x".repeat(300) to "ABC-1: ${"x".repeat(193)}",
        ).forEach { (text, title) ->
            withClue(text) {
                val commits = reading(pull = null, text = text).copy(hasCommits = true)
                decideParked(commits, stateOf(parked())).steps() shouldBe listOf(OpenDraft(title, DRAFT_TEXT))
            }
        }
    }
})
