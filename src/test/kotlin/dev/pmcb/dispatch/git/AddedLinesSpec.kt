package dev.pmcb.dispatch.git

import dev.pmcb.dispatch.github.known
import dev.pmcb.dispatch.github.missing
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

private const val OLD = "kept\nold\ndeleted\nlast\n"

class AddedLinesSpec : FunSpec({
    fun GitSandbox.added(vararg files: Pair<String, String?>): String {
        repository.git("checkout", "-q", "-B", BRANCH)
        files.forEach { (name, text) -> repository.write(name, text) }
        repository.commit()
        return Git(runner, repository.folder).addedLines("origin/main", repository.git("rev-parse", "HEAD")).known()
    }

    fun GitSandbox.onMain(name: String, text: String) {
        commitToMain(name, text)
        repository.git("pull", "-q", "origin", "main")
    }

    test("only the lines that the diff adds are read") {
        gitSandbox {
            onMain("tests", OLD)
            added("tests" to "kept\nnew\n++ plus\n@@ at\ndiff \nlast\n", "b/+++ x" to "other") shouldBe
                "other\nnew\n++ plus\n@@ at\ndiff "
        }
    }

    test("a diff without added lines is empty") {
        gitSandbox {
            onMain("tests", OLD)
            added() shouldBe ""
            added("tests" to null) shouldBe ""
        }
    }

    test("a moved file adds only its new lines") {
        gitSandbox {
            onMain("old", OLD)
            repository.git("config", "diff.renames", "false")
            added("old" to null, "moved" to OLD + "new\n") shouldBe "new"
        }
    }

    test("the lines of a binary file count without their NUL characters") {
        gitSandbox {
            repository.write(".git/info/attributes", "* binary\n")
            added("tests" to "te\u0000st\n") shouldBe "test"
        }
    }

    test("the git config of the host does not change the diff") {
        gitSandbox {
            repository.git("config", "diff.external", "false")
            repository.git("config", "color.ui", "always")
            added("tests" to "new\n") shouldBe "new"
        }
    }

    test("a change of the base branch after the branch started is not in the diff") {
        gitSandbox {
            repository.git("checkout", "-q", "-B", BRANCH)
            onMain("tests", OLD)
            repository.git("reset", "-q", "--hard", "HEAD~1")
            added("tests" to "new\n") shouldBe "new"
        }
    }

    test("a commit that the clone does not have gives no answer") {
        gitSandbox {
            Git(runner, repository.folder).addedLines("origin/main", "f".repeat(40)).missing() shouldContain "diff"
        }
    }
})
