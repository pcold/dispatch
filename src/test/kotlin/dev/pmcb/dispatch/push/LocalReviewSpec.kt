package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Run
import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.github.json
import dev.pmcb.dispatch.github.nodes
import dev.pmcb.dispatch.github.review
import dev.pmcb.dispatch.github.thread
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.SystemProcessRunner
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
import kotlin.io.path.readText

private const val UNFINISHED =
    "dispatch: refused to push $BRANCH: the local review did not finish. Push again to repeat it.\n"
private const val FIX_IT =
    "dispatch: refused to push $BRANCH: the local review found a DEFECT. Fix the findings, commit and push again. " +
        "The next review must find fewer than 1.\n"

private fun started(head: String) =
    "dispatch: reviewing $head before the push. This can take many minutes.\n"

private fun reviewed(head: String, text: String) = "dispatch: local review of $head: $text\n"

class LocalReviewSpec : FunSpec({
    test("a DEFECT refuses the push with all findings") {
        pushSandbox {
            val head = reviewWith()
            val findings = arrayOf(finding("DEFECT"), finding("NIT", place = ""))
            review = { Outcome(0, result(*findings, verdict = "BLOCK", defects = 1)) }

            push(head) shouldBe
                Run(
                    1,
                    started(head) + reviewed(head, "BLOCK, 1 DEFECT") +
                        "- DEFECT at a.sh:5: DEFECT text\n- NIT at pull request: NIT text\n" + FIX_IT,
                )
            counted().shouldBeEmpty()
            recorded() shouldStartWith """{"ticket":"ABC-1","time":1000,"head":"$head","verdict":"BLOCK","defects":1,"""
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
        pushSandbox {
            val head = reviewWith()
            review = { Outcome(0, defect()) }
            push(head).errors shouldStartWith started(head)
            push(head).errors shouldStartWith reviewed(head, "BLOCK, 1 DEFECT")
            record(head)
            push(head) shouldBe Run(0, reviewed(head, "CLEAN, 0 DEFECT"))
            reviewed.size shouldBe 1
        }
    }

    test("a dry run is reviewed and the push after it reuses the result") {
        pushSandbox {
            val head = reviewWith()
            push(head, "git push --dry-run").errors shouldStartWith started(head)
            counted().shouldBeEmpty()
            push(head) shouldBe Run(0, reviewed(head, "CLEAN, 0 DEFECT"))
            counted().shouldContainExactly(head)
        }
    }

    test("a local review that does not finish refuses the push") {
        val noObject = listOf("", "null", "[]", "{}", """{"verdict":"CLEAN"}""", result() + "x")
        (noObject.map { Outcome(0, it) } + Outcome(1, result(), "no answer\n")).forEach { answer ->
            pushSandbox {
                val head = reviewWith()
                review = { answer }
                push(head) shouldBe Run(1, started(head) + answer.errors + UNFINISHED)
                recorded() shouldBe ""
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
            openPullRequest(fields = arrayOf("body" to json("## Review")))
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
            record("a", result(finding("DEFECT"), finding("NIT"), defects = 1))
            record("b", defect(), """"old":true""")
            val comments = nodes(review("`b.sh:9` **DEFECT** [docs] On the whole", "issuecomment-2"))
            val threads = nodes(thread(review("**DEFECT** [naming] In a thread")), thread(review("**NIT** [docs] No")))
            openPullRequest(fields = arrayOf("comments" to comments, "reviewThreads" to threads))
            var earlier = ""
            review = { command ->
                earlier = Path.of(command.words.last()).readText()
                Outcome(0, result())
            }

            push(head).exitCode shouldBe 0

            earlier shouldBe
                "- a.sh:5: DEFECT text\n- a.sh:5: **DEFECT** [naming] In a thread\n" +
                "- `b.sh:9` **DEFECT** [docs] On the whole\n"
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
            review = { command: Command ->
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
            reviewed.size shouldBe 1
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
            records.exists() shouldBe false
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
            pushSandbox {
                actions.write("claude-review/src/review.ts", "first")
                actions.commit()
                actions.git("tag", "v1")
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
