package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Run
import dev.pmcb.dispatch.command.UNREADABLE
import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.SystemProcessRunner
import dev.pmcb.dispatch.state.Defect
import dev.pmcb.dispatch.state.Review
import dev.pmcb.dispatch.state.ReviewReset
import dev.pmcb.dispatch.state.ReviewStart
import dev.pmcb.dispatch.state.ciReview
import dev.pmcb.dispatch.state.localReview
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

private const val UNFINISHED =
    "dispatch: refused to push $BRANCH: the local review did not finish. Push again to repeat it.\n"
private const val FIX_IT =
    "dispatch: refused to push $BRANCH: the local review found a DEFECT. Fix the findings, commit and push again.\n"
private const val UNRECORDED =
    "dispatch: this review is not recorded, because ABC-1 has no pull request and LINEAR_API_KEY is missing\n"
private const val RECORDS = "dispatch: refused to push until the reviews of ABC-1 can be read and recorded: "

private fun started(head: String) = "dispatch: reviewing $head before the push. This can take many minutes.\n"

private fun reviewed(head: String, text: String) = "dispatch: local review of $head: $text\n"

private fun withDefect(head: String) = localReview(head, defects = 1).copy(text = "- a.sh:5: DEFECT text")

private fun PushSandbox.recordedReview(): Review = recorded().reviews.single()

class LocalReviewSpec : FunSpec({
    test("a DEFECT refuses the push with all findings") {
        pushSandbox {
            val head = reviewWith()
            pulls += OpenedPull()
            val findings = arrayOf(finding("DEFECT"), finding("DEFECT", place = ""), finding("NIT", place = ""))
            review = { Outcome(0, result(*findings, verdict = "BLOCK", defects = 2)) }

            push(head) shouldBe
                Run(
                    1,
                    started(head) + reviewed(head, "BLOCK, 2 DEFECT") + "- DEFECT at a.sh:5: DEFECT text\n" +
                        "- DEFECT at pull request: DEFECT text\n- NIT at pull request: NIT text\n" + FIX_IT,
                )
            counted().shouldBeEmpty()
            refused.exists() shouldBe false
            recordedReview().at.shouldNotBeNull()
            recordedReview().copy(at = null) shouldBe
                localReview(head, defects = 2).copy(
                    text = "- a.sh:5: DEFECT text\n- pull request: DEFECT text",
                    found = listOf(Defect("a.sh:5"), Defect(place = null)),
                    verdict = "BLOCK",
                    model = "m",
                )
            recorded().reviewStart shouldBe ReviewStart(head)
        }
    }

    test("findings without a DEFECT are printed and pass") {
        pushSandbox {
            val head = reviewWith()
            pulls += OpenedPull()
            val finding = finding("NEEDS JUSTIFICATION", """"path":"a.sh","line":5,"later":[1],""")
            review = { Outcome(0, result(finding, verdict = "BLOCK")) }

            push(head) shouldBe
                Run(
                    0,
                    started(head) + reviewed(head, "BLOCK, 0 DEFECT") +
                        "- NEEDS JUSTIFICATION at a.sh:5: NEEDS JUSTIFICATION text\n",
                )
            counted().shouldContainExactly(head)
            recordedReview().found.shouldBeEmpty()
        }
    }

    test("a repeated DEFECT is recorded as one") {
        listOf(""""repeated":true,""" to true, """"posted":true,""" to true, """"posted":false,""" to false)
            .forEach { (mark, isRepeated) ->
                withClue(mark) {
                    pushSandbox {
                        val head = reviewWith()
                        pulls += OpenedPull()
                        review = { Outcome(0, result(finding("DEFECT", mark), verdict = "BLOCK", defects = 1)) }
                        push(head).exitCode shouldBe 1
                        recordedReview().found.shouldContainExactly(Defect(place = null, isRepeated = isRepeated))
                    }
                }
            }
    }

    test("a recorded result of the same head is reused") {
        pushSandbox {
            val head = reviewWith()
            pulls += OpenedPull()
            review = { Outcome(0, defect()) }
            push(head).errors shouldStartWith started(head)
            push(head) shouldBe Run(1, reviewed(head, "1 DEFECT") + "- a.sh:5: DEFECT text\n" + FIX_IT)
            reviewed.shouldContainExactly(head)
        }
        pushSandbox {
            val head = reviewWith()
            pulls += OpenedPull()
            record(localReview(head, defects = 0), ReviewReset(head), ciReview(7, 1, head, defects = 2))
            push(head) shouldBe Run(0, reviewed(head, "0 DEFECT"))
            reviewed.shouldBeEmpty()
        }
    }

    test("a recorded result is reused after the ticket branch is renamed") {
        listOf("dispatch", "team/work").forEach { prefix ->
            withClue(prefix) {
                pushSandbox {
                    environment["DISPATCH_BRANCH_PREFIX"] = prefix
                    val head = reviewWith()
                    pulls += OpenedPull(branch = "$prefix/abc-1-fix-the-thing", state = "CLOSED")
                    val before = pushRefs(line(head, "refs/heads/$prefix/abc-1-fix-the-thing"))
                    before.errors shouldStartWith started(head)
                    pulls += OpenedPull(number = 8, branch = "$prefix/abc-1-renamed")

                    pushRefs(line(head, "refs/heads/$prefix/abc-1-renamed")) shouldBe
                        Run(0, reviewed(head, "0 DEFECT"))
                    reviewed.shouldContainExactly(head)
                }
            }
        }
    }

    test("a push to a branch with another name uses the records of the ticket") {
        listOf("wip", "wip/abc-1-x", "team/abc-1-x/abc-1-y").forEach { branch ->
            withClue(branch) {
                pushSandbox {
                    environment["DISPATCH_BRANCH_PREFIX"] = "team"
                    val head = reviewWith()
                    pulls += OpenedPull(branch = "team/abc-1-x")
                    record(withDefect(head))
                    pushRefs(line(head, "refs/heads/$branch")) shouldBe
                        Run(1, reviewed(head, "1 DEFECT") + "- a.sh:5: DEFECT text\n" + FIX_IT.replace(BRANCH, branch))
                    var earlier = ""
                    review = { command ->
                        earlier = Path.of(command.words.last()).readText()
                        Outcome(0, result())
                    }
                    val next = commit("next")
                    pushRefs(line(next, "refs/heads/$branch")).exitCode shouldBe 0
                    earlier shouldBe "- a.sh:5: DEFECT text\n"
                    recorded().reviews.map { it.head }.shouldContainExactly(head, next)
                }
            }
        }
    }

    test("no DEFECT of a long result is lost") {
        pushSandbox {
            val head = reviewWith()
            pulls += OpenedPull()
            val findings = List(3) { """{"severity":"DEFECT","path":"$it.sh","body":"${"x".repeat(5_000)}"}""" }
            review = { Outcome(0, result(*findings.toTypedArray(), verdict = "BLOCK", defects = 3)) }
            val kept = List(3) { "- $it.sh: ${"x".repeat(1_657)}\n" }.joinToString("")
            push(head).errors shouldContain "- DEFECT at 2.sh: ${"x".repeat(5_000)}\n"
            push(head) shouldBe Run(1, reviewed(head, "3 DEFECT") + kept + FIX_IT)
            var earlier = ""
            review = { command ->
                earlier = Path.of(command.words.last()).readText()
                Outcome(0, result())
            }
            push(commit("next")).exitCode shouldBe 0
            earlier shouldBe kept
        }
    }

    test("a record of a fork or of another ticket does not count") {
        pushSandbox {
            val head = reviewWith()
            pulls += OpenedPull()
            pulls += OpenedPull(number = 8, isFork = true)
            pulls += OpenedPull(number = 9, branch = "dispatch/abc-10-x")
            listOf(8, 9).forEach { record(withDefect(head), pull = it) }
            push(head).exitCode shouldBe 0
            reviewed.shouldContainExactly(head)
        }
    }

    test("a damaged record does not stop the review") {
        pushSandbox {
            val head = reviewWith()
            pulls += OpenedPull()
            comments[7] = mutableListOf(UNREADABLE)
            push(head).exitCode shouldBe 0
            push(head) shouldBe Run(0, reviewed(head, "0 DEFECT"))
            reviewed.shouldContainExactly(head)
            comments.getValue(7).first() shouldBe UNREADABLE
        }
    }

    test("records that cannot be read or written refuse the push") {
        mapOf("list" to false, "view" to false, "POST" to false, "PATCH" to true).forEach { (call, isReviewed) ->
            withClue(call) {
                pushSandbox {
                    val head = reviewWith()
                    pulls += OpenedPull()
                    refusedCall = { call in it }
                    review = { Outcome(0, defect()) }
                    val run = push(head)
                    run.exitCode shouldBe 1
                    run.errors shouldEndWith RECORDS + "HTTP 502\n"
                    reviewed.size shouldBe (if (isReviewed) 1 else 0)
                    if (isReviewed) run.errors shouldContain "- DEFECT at a.sh:5: DEFECT text\n"
                    counted().shouldBeEmpty()
                }
            }
        }
    }

    test("without a pull request the result is recorded on the issue") {
        pushSandbox {
            val head = reviewWith()
            environment["LINEAR_API_KEY"] = "lin_secret"
            linear.issues["ABC-1"] = "started"
            push(head) shouldBe Run(0, started(head) + reviewed(head, "CLEAN, 0 DEFECT"))
            recordedOnIssue().reviews.single().head shouldBe head
            pulls += OpenedPull()
            push(head) shouldBe Run(0, reviewed(head, "0 DEFECT"))
            reviewed.shouldContainExactly(head)
        }
    }

    test("a review without a place for its record still decides the push") {
        pushSandbox {
            val head = reviewWith()
            push(head) shouldBe Run(0, UNRECORDED + started(head) + reviewed(head, "CLEAN, 0 DEFECT"))
            counted().shouldContainExactly(head)
            review = { Outcome(0, defect()) }
            val next = commit("next")
            push(next).errors shouldEndWith "- DEFECT at a.sh:5: DEFECT text\n$FIX_IT"
            counted().shouldContainExactly(head)
            linear.posts.shouldBeEmpty()
        }
    }

    test("the review gets the DEFECTs of the earlier reviews") {
        pushSandbox {
            pulls += OpenedPull(number = 6, state = "CLOSED")
            pulls += OpenedPull()
            record(localReview("old", defects = 1).copy(text = "- old"), ReviewReset("old"), pull = 6)
            record(withDefect("a"), localReview("b", defects = 0), ciReview(7, 1, "a", 1).copy(text = "- of CI"))
            record(localReview("c", defects = 1).copy(text = "- two\n- lines"))
            var earlier = ""
            review = { command ->
                earlier = Path.of(command.words.last()).readText()
                Outcome(0, result())
            }

            push(reviewWith()).exitCode shouldBe 0

            earlier shouldBe "- a.sh:5: DEFECT text\n- of CI\n- two\n- lines\n"
        }
    }

    test("each head of a push is reviewed") {
        pushSandbox {
            val one = reviewWith()
            val two = commit("two")
            review = { Outcome(0, if (it.words[6] == two) defect() else result()) }
            pushRefs(line(one), line(two, "refs/heads/other"), line(one, "refs/tags/x")).errors shouldEndWith
                FIX_IT.replace(BRANCH, "other")
            reviewed.shouldContainExactly(one, two)
            counted().shouldBeEmpty()
        }
    }

    test("nothing is reviewed for a tag or a deletion or after the hook of the project refuses") {
        pushSandbox {
            val head = reviewWith()
            pushRefs(line(head, "refs/tags/x"), line(GONE)) shouldBe Run(0, "")
            projectHook("exit 3")
            push(head) shouldBe Run(3, "")
            reviewed.shouldBeEmpty()
        }
    }

    test("a dry run is reviewed and the push after it reuses the result") {
        pushSandbox {
            val head = reviewWith()
            pulls += OpenedPull()
            push(head, "git push --dry-run").errors shouldStartWith started(head)
            counted().shouldBeEmpty()
            push(head) shouldBe Run(0, reviewed(head, "0 DEFECT"))
            counted().shouldContainExactly(head)
        }
    }

    test("a local review that does not finish refuses the push") {
        val noResult = listOf("", "null", "[]", "{}", """{"verdict":"CLEAN"}""", result() + "x")
        val unreadable = noResult.map { Outcome(0, it) to "the review printed an unreadable result: " }
        (unreadable + (Outcome(1, result(), "no answer\n") to "no answer\n")).forEach { (answer, reason) ->
            withClue(answer) {
                pushSandbox {
                    val head = reviewWith()
                    pulls += OpenedPull()
                    review = { answer }
                    val run = push(head)
                    run.exitCode shouldBe 1
                    run.errors shouldStartWith started(head) + reason
                    run.errors shouldEndWith UNFINISHED
                    recorded().reviewStart shouldBe ReviewStart(head)
                    recorded().reviews.shouldBeEmpty()
                    counted().shouldBeEmpty()
                }
            }
        }
    }

    test("the review gets the commit and not the worktree") {
        pushSandbox {
            git.repository.git("config", "diff.noprefix", "true")
            git.repository.git("config", "format.pretty", "oneline")
            val head = reviewWith()
            git.write("uncommitted", "x")
            git.write(WORKFLOW, "changed")
            pulls += OpenedPull(body = "## Review")
            var tree = Path.of("")
            var changes = ""
            review = { command ->
                tree = checkNotNull(command.directory)
                tree.listDirectoryEntries().map { it.name }.sorted() shouldBe
                    listOf(".git", ".gitignore", WORKFLOW, "shared")
                val (script, action, workflow, changesFile, base) = command.words.drop(1)
                script shouldBe "${git.root}/engine/local-review.mjs"
                Path.of(action, "claude-review/src/review.ts").readText() shouldBe "published"
                workflow shouldBe WORKFLOW
                base shouldBe git.origin.git("rev-parse", "main")
                command.words[6] shouldBe head
                changes = Path.of(changesFile).readText()
                Outcome(0, result())
            }

            push(head).exitCode shouldBe 0

            changes shouldStartWith "The title\n## Review\ncommit $head\n"
            changes shouldContain "\n    work\n"
            changes shouldContain "\ndiff --git a/$WORKFLOW b/$WORKFLOW\n"
            tree.exists() shouldBe false
        }
    }

    test("only the open pull request of the branch describes the change") {
        listOf(emptyList(), listOf(OpenedPull(state = "CLOSED")), listOf(OpenedPull(isFork = true))).forEach {
            withClue(it) {
                pushSandbox {
                    val head = reviewWith()
                    pulls += it
                    var changes = ""
                    review = { command ->
                        changes = Path.of(command.words[4]).readText()
                        Outcome(0, result())
                    }
                    push(head).exitCode shouldBe 0
                    changes shouldStartWith "commit $head\n"
                }
            }
        }
    }

    test("no billing or git variable reaches the review") {
        pushSandbox {
            val head = reviewWith()
            val cleared =
                listOf(
                    "ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_BASE_URL", "CLAUDE_CODE_USE_BEDROCK",
                    "CLAUDE_CODE_USE_VERTEX", "CLAUDE_CODE_USE_FOUNDRY", "CLAUDE_CODE_USE_ANTHROPIC_AWS",
                    "CLAUDE_CODE_USE_MANTLE", "CLAUDE_CODE_USE_ANTHROPIC_GOOGLE_CLOUD", "CLAUDE_CODE_USE_LATER",
                    "ANTHROPIC_PROFILE", "ANTHROPIC_CUSTOM_HEADERS", "ANTHROPIC_FEDERATION_RULE_ID",
                    "ANTHROPIC_ORGANIZATION_ID", "CLAUDE_CODE_API_KEY_FILE_DESCRIPTOR", "GIT_DIR", "GIT_CONFIG_COUNT",
                )
            val kept = listOf("CLAUDE_CODE_OAUTH_TOKEN", "CLAUDE_CONFIG_DIR", "MY_ANTHROPIC_NOTE")
            environment += (cleared + kept).associateWith { "x" }
            val outer = SystemProcessRunner(environment)
            var inner = ""
            review = { command ->
                inner = outer.run(command.copy(words = listOf("env"))).output
                Outcome(0, result())
            }

            push(head).exitCode shouldBe 0

            inner shouldContain "PATH="
            inner shouldContain "GIT_CONFIG_GLOBAL=/dev/null\n"
            val names = inner.lines().map { it.substringBefore('=') }
            cleared.filter { it in names }.shouldBeEmpty()
            kept.filterNot { it in names }.shouldBeEmpty()
        }
    }

    test("an empty LOCAL_REVIEW turns the local review off") {
        pushSandbox {
            val head = reviewWith()
            environment["DISPATCH_LOCAL_REVIEW"] = ""
            push(head) shouldBe Run(0, "")
            environment -= "DISPATCH_LOCAL_REVIEW"
            push(commit("next")) shouldBe Run(0, "")
            reviewed.shouldBeEmpty()
            calls.shouldBeEmpty()
        }
    }

    test("a wrong or missing setting of the local review refuses the push") {
        listOf(
            "DISPATCH_LOCAL_REVIEW" to "/review.yml", "DISPATCH_GH_REPO" to "", "DISPATCH_GH_REPO" to null,
            "DISPATCH_BRANCH_PREFIX" to "", "DISPATCH_BRANCH_PREFIX" to null,
            "DISPATCH_ENGINE" to "", "DISPATCH_ENGINE" to null,
        ).forEach { (name, value) ->
            withClue("$name=$value") {
                pushSandbox {
                    val head = reviewWith()
                    if (value == null) environment -= name else environment[name] = value
                    val run = push(head)
                    run.exitCode shouldBe 1
                    run.errors shouldContain name.removePrefix("DISPATCH_")
                    reviewed.shouldBeEmpty()
                    counted().shouldBeEmpty()
                }
            }
        }
    }

    test("the workflow names the review that runs") {
        val shared = "pcold/actions/.github/workflows/claude-review.yml"
        val own = "./.github/workflows/claude-review.yml"
        mapOf(
            "    uses: $shared@main" to "published",
            "    uses: $shared@v1 # why" to "first",
            "    uses:   $shared@main\r" to "published",
            "    uses: other/x/.github/workflows/y.yml@v1\n    uses: $shared@v1\n    uses: $own" to "first",
            "    uses: $own" to "own",
            "    uses: $own # local" to "own",
            "    uses: $own\r" to "own",
        ).forEach { (line, expected) ->
            withClue(line) {
                pushSandbox {
                    git.commit("claude-review/src/review.ts", "own")
                    val head = reviewWith(file = "jobs:\n  review:\n$line\n")
                    var used = ""
                    review = { command ->
                        used = Path.of(command.words[2], "claude-review/src/review.ts").readText()
                        Outcome(0, result())
                    }
                    push(head).exitCode shouldBe 0
                    used shouldBe expected
                }
            }
        }
    }

    test("another reference never skips the local review") {
        val message = "$WORKFLOW does not use the review of pcold/actions\n"
        listOf(
            "./.github/workflows/claude-review.yml@main", "./.github/workflows/claude-review.yml.bak",
            "./.github/workflows/other.yml", ".github/workflows/claude-review.yml",
            "other/actions/.github/workflows/claude-review.yml@main",
            "pcold/actions/.github/workflows/claude-review.yml",
            "pcold/actions/.github/workflows/claude-review.yml@--upload-pack=x", "",
        ).forEach { uses ->
            withClue(uses) {
                pushSandbox {
                    push(reviewWith(uses)).let { run ->
                        run.exitCode shouldBe 1
                        run.errors shouldEndWith message + UNFINISHED
                    }
                    reviewed.shouldBeEmpty()
                }
            }
        }
        pushSandbox {
            val head = reviewWith()
            environment["DISPATCH_LOCAL_REVIEW"] = "moved.yml"
            push(head).errors shouldEndWith "moved.yml does not use the review of pcold/actions\n$UNFINISHED"
            reviewed.shouldBeEmpty()
        }
    }
})
