package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Run
import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.comment
import dev.pmcb.dispatch.github.json
import dev.pmcb.dispatch.github.nodes
import dev.pmcb.dispatch.github.review
import dev.pmcb.dispatch.github.thread
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.SystemProcessRunner
import dev.pmcb.dispatch.state.Review
import dev.pmcb.dispatch.state.ReviewReset
import dev.pmcb.dispatch.state.ReviewStart
import dev.pmcb.dispatch.state.ciReview
import dev.pmcb.dispatch.state.localReview
import dev.pmcb.dispatch.state.recordOf
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readLines
import kotlin.io.path.readText

private const val UNFINISHED =
    "dispatch: refused to push $BRANCH: the local review did not finish. Push again to repeat it.\n"
private const val FIX_IT =
    "dispatch: refused to push $BRANCH: the local review found a DEFECT. Fix the findings, commit and push again.\n"

private fun started(head: String) =
    "dispatch: reviewing $head before the push. This can take many minutes.\n"

private fun reviewed(head: String, text: String) = "dispatch: local review of $head: $text\n"

private fun withDefect(head: String) = localReview(head, defects = 1).copy(text = "- a.sh:5: DEFECT text")

class LocalReviewSpec : FunSpec({
    test("a DEFECT refuses the push with all findings") {
        pushSandbox {
            val head = reviewWith()
            openPullRequest()
            val findings = arrayOf(finding("DEFECT"), finding("NIT", place = ""))
            review = { Outcome(0, result(*findings, verdict = "BLOCK", defects = 1)) }

            push(head) shouldBe
                Run(
                    1,
                    started(head) + reviewed(head, "BLOCK, 1 DEFECT") +
                        "- DEFECT at a.sh:5: DEFECT text\n- NIT at pull request: NIT text\n" + FIX_IT,
                )
            counted().shouldBeEmpty()
            refused.exists() shouldBe false
            recorded().reviews.shouldContainExactly(withDefect(head))
        }
    }

    test("findings without a DEFECT are printed and pass") {
        pushSandbox {
            val head = reviewWith()
            review = { Outcome(0, result(finding("NEEDS JUSTIFICATION"), verdict = "BLOCK")) }

            push(head).let { run ->
                run.exitCode shouldBe 0
                run.errors shouldContain "- NEEDS JUSTIFICATION at a.sh:5: NEEDS JUSTIFICATION text\n"
            }
            counted().shouldContainExactly(head)
        }
    }

    test("a recorded result of the same head is reused") {
        listOf(true, false).forEach { hasPullRequest ->
            pushSandbox {
                val head = reviewWith()
                if (hasPullRequest) openPullRequest()
                review = { Outcome(0, defect()) }
                push(head).errors shouldStartWith started(head)
                push(head) shouldBe Run(1, reviewed(head, "1 DEFECT") + "- a.sh:5: DEFECT text\n" + FIX_IT)
                reviewed.shouldContainExactly(head)
            }
        }
        pushSandbox {
            val head = reviewWith()
            openPullRequest()
            record(localReview(head, defects = 0), ReviewReset(head), ciReview(7, 1, head, defects = 2))
            push(head) shouldBe Run(0, reviewed(head, "0 DEFECT"))
            reviewed.shouldBeEmpty()
        }
    }

    test("reviews wait in a file until there is a pull request") {
        pushSandbox {
            val one = reviewWith()
            review = { Outcome(0, defect()) }
            push(one).exitCode shouldBe 1
            waiting.readLines().map(::recordOf).shouldContainExactly(ReviewStart(one), withDefect(one))

            openPullRequest()
            review = { Outcome(0, result()) }
            val two = commit("two")
            push(two).exitCode shouldBe 0

            recorded().reviews.shouldContainExactly(withDefect(one), localReview(two, defects = 0))
            waiting.readText() shouldBe ""
        }
    }

    test("a result is kept if GitHub does not take it") {
        pushSandbox {
            val head = reviewWith()
            openPullRequest()
            review = {
                gitHubAnswer = Outcome(1, errors = "HTTP 502\n")
                Outcome(0, result())
            }
            push(head).errors shouldEndWith
                "dispatch: refused to push to origin: could not read the reviews of its pull request. Push again.\n"
            gitHubAnswer = null
            push(head) shouldBe Run(0, reviewed(head, "0 DEFECT"))
            reviewed.shouldContainExactly(head)
            recorded().reviews.shouldContainExactly(localReview(head, defects = 0))
        }
    }

    test("the records of a push to another branch stay with the ticket") {
        pushSandbox {
            val head = reviewWith()
            openPullRequest()
            openPullRequest(number = 8, branch = "other")
            pushRefs(line(head, "refs/heads/other")).exitCode shouldBe 0
            recorded().reviews.shouldContainExactly(localReview(head, defects = 0))
            recorded(number = 8).reviews.shouldBeEmpty()
            push(head) shouldBe Run(0, reviewed(head, "0 DEFECT"))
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
            pushSandbox {
                val head = reviewWith()
                openPullRequest()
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

    test("the review gets the commit and not the worktree") {
        pushSandbox {
            git.repository.git("config", "diff.noprefix", "true")
            git.repository.git("config", "format.pretty", "oneline")
            val head = reviewWith()
            git.write("uncommitted", "x")
            git.write(WORKFLOW, "changed")
            openPullRequest("body" to json("## Review"))
            openPullRequest("body" to json("Of a fork"), number = 8, fork = true)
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

    test("the review gets the DEFECTs of the earlier reviews") {
        pushSandbox {
            val head = reviewWith()
            val old = localReview("old", defects = 1).copy(text = "- old")
            val known: Review = ciReview(7, 1, HEAD, defects = 1).copy(text = "- known")
            record(old, ReviewReset(HEAD), number = 6)
            record(withDefect("a"), localReview("b", defects = 0), known)
            openPullRequest("comments" to nodes(review("**DEFECT** Closed")), number = 6, state = "CLOSED")
            openPullRequest(
                "comments" to
                    nodes(
                        review("`b.sh:9` **DEFECT** [docs] On the whole", "issuecomment-2"),
                        comment("**DEFECT** Of a person"),
                        review("**DEFECT**"),
                    ),
                "reviewThreads" to
                    nodes(
                        thread(review("**DEFECT** [naming] In a thread"), resolved = true),
                        thread(review("**NIT** [docs] No")),
                        thread(first = null),
                    ),
            )
            openPullRequest(
                "comments" to
                    nodes(
                        review("<!-- claude-review -->\\n<!-- claude-review-history: 1 1 x -->"),
                        review("**DEFECT** Elsewhere"),
                    ),
                number = 8,
                branch = "other",
            )
            pushRefs(line(head, "refs/heads/other")).exitCode shouldBe 0
            git.write("next", "x")
            val next = commit("next")
            environment["DISPATCH_REVIEW_CAP"] = "9"
            var earlier = ""
            review = { command ->
                earlier = Path.of(command.words.last()).readText()
                Outcome(0, result())
            }

            push(next).exitCode shouldBe 0

            earlier shouldBe
                "- a.sh:5: DEFECT text\n- **DEFECT** Closed\n- a.sh:5: **DEFECT** [naming] In a thread\n" +
                "- `b.sh:9` **DEFECT** [docs] On the whole\n- **DEFECT** Elsewhere\n"
        }
    }

    test("no billing or git variable reaches the review") {
        pushSandbox {
            val head = reviewWith()
            val cleared =
                listOf(
                    "ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_BASE_URL", "CLAUDE_CODE_USE_BEDROCK",
                    "CLAUDE_CODE_USE_VERTEX", "CLAUDE_CODE_USE_FOUNDRY", "GIT_DIR", "GIT_CONFIG_COUNT",
                )
            val outer = SystemProcessRunner(environment + cleared.associateWith { "x" })
            var inner = ""
            review = { command ->
                inner = outer.run(command.copy(words = listOf("env"))).output
                Outcome(0, result())
            }

            push(head).exitCode shouldBe 0

            inner shouldContain "PATH="
            inner shouldContain "GIT_CONFIG_GLOBAL=/dev/null\n"
            cleared.forEach { inner shouldNotContain "$it=" }
        }
    }

    test("a DEFECT of the last possible review tells the engine to stop") {
        pushSandbox {
            val head = reviewWith()
            environment["DISPATCH_REVIEW_CAP"] = "1"
            review = { Outcome(0, defect()) }
            val why = "all 1 reviews are used (REVIEW_CAP), and the last one found a DEFECT"
            push(head).errors shouldEndWith
                "dispatch: refused to push, because $why. End with DISPATCH_RESULT: parked review-cap\n"
            refused.readText() shouldBe "$why\n"
            push(commit("next")).errors shouldStartWith "dispatch: refused to push, because $why."
            reviewed.shouldContainExactly(head)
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
            waiting.readText() shouldBe ""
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
        listOf(
            "./.github/workflows/claude-review.yml@main", "./.github/workflows/claude-review.yml.bak",
            "./.github/workflows/other.yml", ".github/workflows/claude-review.yml",
            "other/actions/.github/workflows/claude-review.yml@main",
            "pcold/actions/.github/workflows/claude-review.yml",
            "pcold/actions/.github/workflows/claude-review.yml@--upload-pack=x", "",
        ).forEach { uses ->
            pushSandbox {
                val head = reviewWith(uses)
                push(head) shouldBe
                    Run(1, started(head) + "$WORKFLOW does not use the review of pcold/actions\n" + UNFINISHED)
            }
        }
        pushSandbox {
            val head = reviewWith()
            environment["DISPATCH_LOCAL_REVIEW"] = "moved.yml"
            push(head).errors shouldContain "moved.yml does not use the review of pcold/actions\n"
            reviewed.shouldBeEmpty()
        }
    }
})
