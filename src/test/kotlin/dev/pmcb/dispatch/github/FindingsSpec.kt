package dev.pmcb.dispatch.github

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

private const val FIXED = "Fixed in aaaaaaa: it is right now."
private const val REASON = "No change: the caller checks it."
private const val DEFERRED = "Deferred to ABC-9: it needs a design."
private val onlyEarly = nodes(commit(EARLY, day = 1), commit(MERGE, day = 3, parents = 2))
private val defaultLabels = listOf("DEFECT", "NEEDS JUSTIFICATION")
private val allLabels = defaultLabels + "NIT"

private fun gate(vararg fields: Pair<String, String>, labels: List<String> = allLabels, defers: Boolean = false) =
    Findings(pullRequest(*fields), labels, defersNits = defers)

private fun threads(vararg threads: String) = "reviewThreads" to nodes(*threads)

private fun comments(vararg comments: String) = "comments" to nodes(*comments)

private fun found(severity: String) = review("**$severity** It is wrong.")

private fun answered(severity: String, answer: String) = thread(found(severity), found(severity), answer)

private fun outside(severity: String = "NIT", minimized: String? = null) =
    review("`b c.sh:9` **$severity** [docs] It is unclear.", "issuecomment-12", minimized)

private fun summary(vararg lines: String) =
    review("<!-- claude-review -->\r\n${lines.joinToString("\r\n")}", "issuecomment-1")

private fun Findings.open() = all.filterNot { it.isAddressed }.map { "${it.severity} at ${it.place}" }

private fun asked(first: String, vararg last: String, line: Int? = 5, original: Int? = 4, resolved: Boolean = false) =
    gate(threads(thread(first, *last, line = line, original = original, resolved = resolved)))
        .unanswered.map { it.place }

private fun askedOutside(vararg fields: Pair<String, String>) = gate(*fields).unanswered.map { it.place }

class FindingsSpec : FunSpec({
    test("a finding is read from a thread and from a comment") {
        val gate = gate(threads(thread(review("**DEFECT** [naming] No."))), comments(outside()), labels = defaultLabels)
        gate.all.shouldContainExactly(
            Finding("DEFECT", NitCategory.NAMING, "a.sh:5", link("discussion_r1"), blocks = true, isAddressed = false),
            Finding("NIT", NitCategory.DOCS, "b c.sh:9", link("issuecomment-12"), blocks = false, isAddressed = false),
        )
    }

    test("a finding keeps the place that its thread still has") {
        gate(threads(thread(found("NIT"), line = null))).open().shouldContainExactly("NIT at a.sh:4")
        gate(threads(thread(found("NIT"), line = null, original = null))).open().shouldContainExactly("NIT at a.sh")
        gate(comments(review("**NIT** No."))).open().shouldContainExactly("NIT at pull request")
    }

    test("a text in another form is no finding") {
        val bodies =
            listOf(
                "", "A **DEFECT** in the text.", "x\n**DEFECT** No.", "**DEFECT**", "**DEFECT**No.", "**DE\nFECT** No.",
                "**Note** No.", "**defect** No.", "`a.sh` **DEFECT** No.", " **DEFECT** No.",
            )
        bodies.forEach { body ->
            withClue(body) {
                gate(threads(thread(review(body))), comments(review(body))).all.shouldBeEmpty()
            }
        }
    }

    test("only the AI review reports findings") {
        val others = listOf(comment("**DEFECT** No."), comment("**DEFECT** No.", login = null))
        others.forEach { gate(threads(thread(it, it)), comments(it)).all.shouldBeEmpty() }
    }

    test("an unusual category or a line break in the text does not hide a finding") {
        gate(comments(review("**DEFECT** [Docs] No."))).all.single().category shouldBe UnknownCategory("Docs")
        gate(comments(review("**DEFECT** No.\r\n**NIT** No."))).open().shouldContainExactly("DEFECT at pull request")
        gate(comments(review("`a\rb.sh:1` **DEFECT** No."))).open().shouldContainExactly("DEFECT at a\rb.sh:1")
    }

    test("the labels decide what blocks and a NIT is always a finding") {
        val labels = listOf("Bug (sure)")
        val gate =
            gate(threads(thread(found("Bug (sure)")), thread(found("DEFECT")), thread(found("NIT"))), labels = labels)
        gate.all.map { it.severity to it.blocks }.shouldContainExactly("Bug (sure)" to true, "NIT" to false)
    }

    test("a resolved thread addresses its finding") {
        listOf("NIT", "NEEDS JUSTIFICATION").forEach {
            gate(threads(thread(found(it), resolved = true)), "fixes" to onlyEarly).open().shouldBeEmpty()
        }
    }

    test("a DEFECT needs a later commit that is no merge") {
        val resolved = threads(thread(found("DEFECT"), resolved = true))
        val hidden = comments(outside("DEFECT", minimized = "resolved"))
        gate(resolved, hidden).open().shouldBeEmpty()
        gate(resolved, hidden, "fixes" to onlyEarly).open()
            .shouldContainExactly("DEFECT at a.sh:5", "DEFECT at b c.sh:9")
        gate(resolved, "fixes" to nodes()).open().shouldContainExactly("DEFECT at a.sh:5")
    }

    test("a worker addresses a finding with a later commit of the pull request") {
        listOf(FIXED, "Fixed in $FIX.", "See ddddddd and aaaaaaa.").forEach {
            gate(threads(answered("DEFECT", engine(it)))).open().shouldBeEmpty()
        }
    }

    test("an answer without a later commit does not address a DEFECT") {
        val answers =
            listOf(
                "Left for a follow-up.", "Fixed in bbbbbbb.", "Fixed in ccccccc.", "Fixed in ddddddd.",
                "Fixed in aaaaaa.", "Fixed in AAAAAAA.", "Fixed in éaaaaaaa.", "Fixed in ${FIX}0.", REASON, DEFERRED,
            )
        answers.forEach { answer ->
            withClue(answer) {
                gate(threads(answered("DEFECT", engine(answer))), defers = true).open()
                    .shouldContainExactly("DEFECT at a.sh:5")
            }
        }
    }

    test("only the last comment of the account of the engine is an answer") {
        val others =
            listOf(
                arrayOf(engine(FIXED, mine = false)),
                arrayOf(comment("Fixed in $FIX.", mine = true)),
                arrayOf(engine(FIXED), comment("No.")),
            )
        others.forEach { gate(threads(thread(found("NIT"), *it))).open().shouldContainExactly("NIT at a.sh:5") }
    }

    test("a reason addresses all but a DEFECT") {
        gate(threads(answered("NEEDS JUSTIFICATION", engine(REASON)))).open().shouldBeEmpty()
        listOf("No change:", "No change:  \n", "no change: x", "So No change: x").forEach {
            gate(threads(answered("NIT", engine(it)))).open().shouldContainExactly("NIT at a.sh:5")
        }
    }

    test("a NIT can be deferred only if the project allows it") {
        val nit = threads(answered("NIT", engine(DEFERRED)))
        gate(nit).open().shouldContainExactly("NIT at a.sh:5")
        gate(nit, defers = true).open().shouldBeEmpty()
        gate(threads(answered("NEEDS JUSTIFICATION", engine(DEFERRED))), defers = true).open()
            .shouldContainExactly("NEEDS JUSTIFICATION at a.sh:5")
        listOf("Deferred to ABC-9:", "Deferred to abc-9: x", "Deferred to ABC: x").forEach {
            gate(threads(answered("NIT", engine(it))), defers = true).open().shouldContainExactly("NIT at a.sh:5")
        }
    }

    test("a comment addresses a finding outside the diff with a link") {
        val link = link("issuecomment-12")
        listOf("$FIXED See $link.", "$REASON See $link").forEach {
            gate(comments(outside(), engine(it))).open().shouldBeEmpty()
        }
        gate(comments(outside(minimized = "resolved"))).open().shouldBeEmpty()
        val others =
            listOf(
                arrayOf(outside(minimized = "outdated")),
                arrayOf(outside(), engine(FIXED)),
                arrayOf(outside(), engine("$FIXED See ${link}3.")),
                arrayOf(outside(), engine("$FIXED See $link.", mine = false)),
                arrayOf(outside(), engine("$FIXED See $link."), engine("Reverted, see $link.")),
            )
        others.forEach { gate(comments(*it)).open().shouldContainExactly("NIT at b c.sh:9") }
    }

    test("threads that are no findings are open until they are resolved") {
        val person = comment("Why?")
        gate(threads(thread(person, person), thread(review("Unclear.")), thread(null))).openThreads shouldBe 3
        gate(threads(thread(person, person, resolved = true))).openThreads shouldBe 0
        gate(threads(thread(found("DEFECT"), person))).openThreads shouldBe 0
    }

    test("a NIT that does not block is for the engine unless somebody else has the last word") {
        val nit = found("NIT")
        val gate =
            gate(
                threads(
                    thread(nit, nit, id = "T0"),
                    thread(nit, engine(REASON), id = "T1"),
                    thread(nit, nit, resolved = true, id = "T2"),
                    thread(nit, comment("Please do."), id = "T3"),
                    thread(nit, comment("I will look.", mine = true), id = "T4"),
                    thread(nit, id = "T5"),
                ),
                comments(outside()),
                labels = defaultLabels,
            )
        gate.nits.shouldContainExactly(NitThread("T0", isAnswered = false), NitThread("T1", isAnswered = true))
        gate.openThreads shouldBe 3
        gate(threads(thread(nit, nit))).nits.shouldBeEmpty()
    }

    test("a comment of a person in a thread asks for an answer") {
        val why = comment("Why?")
        asked(why, why).shouldContainExactly("a.sh:5")
        asked(why, why, line = null).shouldContainExactly("a.sh:4")
        asked(why, why, line = null, original = null).shouldContainExactly("a.sh")
        asked(why, comment("🤖 dispatch: is what I would write.")).shouldContainExactly("a.sh:5")
        asked(why, comment("Why?", association = "OWNER", mine = true)).shouldContainExactly("a.sh:5")
        asked(why, comment("Why?", association = "COLLABORATOR")).shouldContainExactly("a.sh:5")
        asked(why, why, review("It is unclear.")).shouldContainExactly("a.sh:5")
        asked(why, engine(REASON), why, why).shouldContainExactly("a.sh:5", "a.sh:5")
        asked(found("NIT"), found("NIT"), why).shouldContainExactly("a.sh:5")
    }

    test("a thread without an open comment of a person asks for nothing") {
        val why = comment("Why?")
        val silent =
            listOf(
                engine(REASON),
                review("It is unclear."),
                comment("Why?", login = "helper", type = "Bot"),
                comment("Why?", login = null),
                comment("Why?", association = "CONTRIBUTOR"),
                comment("Why?", association = null),
                comment("Why?", minimized = "outdated"),
                comment("Why?", state = "PENDING"),
                comment(" \n"),
            )
        silent.forEach { withClue(it) { asked(why, it).shouldBeEmpty() } }
        asked(why).shouldBeEmpty()
        asked(why, why, engine(REASON)).shouldBeEmpty()
        asked(why, why, resolved = true).shouldBeEmpty()
    }

    test("a comment or a review of a person asks until a worker links to it") {
        val told = comment("Rename it.")
        val pull = "pull request"
        askedOutside(comments(told)).shouldContainExactly(pull)
        askedOutside(comments(told, engine("Done, see ${link("issuecomment-8")}"))).shouldBeEmpty()
        askedOutside(comments(told, engine("Done, see ${link("issuecomment-80")}"))).shouldContainExactly(pull)
        askedOutside(comments(told, comment("See ${link("issuecomment-8")}.", "issuecomment-9")))
            .shouldContainExactly(pull, pull)
        listOf("COMMENTED" to 1, "CHANGES_REQUESTED" to 1, "APPROVED" to 0, "DISMISSED" to 0, "PENDING" to 0)
            .forEach { (state, count) ->
                val review = comment("Split it.", "pullrequestreview-5", state = state)
                askedOutside("reviews" to nodes(review)).size shouldBe count
                askedOutside("reviews" to nodes(review), comments(engine("See ${link("pullrequestreview-5")}.")))
                    .shouldBeEmpty()
            }
        askedOutside("reviews" to "null").shouldBeEmpty()
    }

    test("the last verdict counts if it is BLOCK at the head") {
        fun verdict(vararg lines: String) = gate(comments(summary(*lines))).blockingVerdict
        val block = "**Verdict: BLOCK** at `0123456`"
        val clean = "**Verdict: CLEAN** at `0123456`"
        verdict(clean, block, "text") shouldBe Verdict("BLOCK", "0123456", link("issuecomment-1"))
        verdict("**Verdict: BLOCK** at `$HEAD`")?.commit shouldBe HEAD
        verdict(block, clean) shouldBe null
        verdict("**Verdict: BLOCK** at `1123456`") shouldBe null
        verdict("**Verdict: BLOCK** at `012345`") shouldBe null
        verdict("$block.") shouldBe null
        verdict(" $block") shouldBe null
        verdict() shouldBe null
    }

    test("only a summary of the AI review has a verdict") {
        val block = "**Verdict: BLOCK** at `0123456`"
        gate(comments(review("x\n<!-- claude-review -->\n$block"))).blockingVerdict shouldBe null
        gate(comments(comment("<!-- claude-review -->\n$block"))).blockingVerdict shouldBe null
        gate(comments(summary(block), summary("**Verdict: CLEAN** at `0123456`"))).blockingVerdict shouldBe null
    }

    test("the summary counts the reviews") {
        fun reviews(vararg lines: String) = gate(comments(summary(*lines))).reviews
        reviews("<!-- claude-review-history: 3 x -->", "<!-- claude-review-history: 4 x -->") shouldBe 3
        reviews("<!-- claude-review-head: $HEAD -->") shouldBe 1
        reviews("<!-- claude-review-head: x -->", "<!-- claude-review-history: 0 x -->") shouldBe 0
        reviews("<!-- claude-review-history: x -->") shouldBe 0
        reviews("<!-- claude-review-history: 99999999999999999999 x -->") shouldBe 0
        gate().reviews shouldBe 0
    }

    test("findings are lost if the summary counts a blocking one that no comment has") {
        fun lost(vararg lines: String, fields: Array<Pair<String, String>> = emptyArray()) =
            gate(comments(summary(*lines), outside()), *fields, labels = defaultLabels).hasLostFindings
        lost("- DEFECT: 1") shouldBe true
        lost("- NEEDS JUSTIFICATION: 20") shouldBe true
        lost("- DEFECT:  01 \r") shouldBe true
        listOf("- DEFECT: 0", "- DEFECT: x", "- DEFECT:", "- DEFECT:1", "- NIT: 1").forEach { lost(it) shouldBe false }
        val resolved = threads(thread(found("DEFECT"), resolved = true))
        lost("- DEFECT: 1", fields = arrayOf(resolved)) shouldBe false
    }

    test("more comments or reviews than the query returns are unread") {
        gate("comments" to nodes(total = 101)).hasUnread shouldBe true
        gate("reviews" to nodes(total = 101)).hasUnread shouldBe true
        gate(comments(comment("x"))).hasUnread shouldBe false
    }
})
