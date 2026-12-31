package dev.pmcb.dispatch.testmap

import dev.pmcb.dispatch.TestRepository
import dev.pmcb.dispatch.sandbox
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.string.shouldContain

private const val MAP = "tests/kotlin-test-map.tsv"
private const val SUITE = "tests/kotlin-suite.txt"
private const val VALID = "test_a\tx.ASpec#first,x.ASpec#second\ntest_b\tx.BSpec#third\n"
private const val RESULTS = """<testsuite name="x.ASpec">
  <testcase name="first" classname="x.ASpec" time="0.1"/>
  <testcase name="second" classname="x.ASpec" time="0.1"></testcase>
  <testcase name="disabled" classname="x.ASpec"><skipped/></testcase>
  <testcase name="failed" classname="x.ASpec"><failure message="no">trace</failure></testcase>
  <testcase name="broken" classname="x.ASpec"><error message="no">trace</error></testcase>
  <testcase name="twice" classname="x.ASpec"/>
  <testcase name="twice" classname="x.ASpec"><failure message="no">trace</failure></testcase>
</testsuite>"""

private const val OTHER_RESULTS = """<testsuite><testcase name="third" classname="x.BSpec"/></testsuite>"""

private fun check(
    map: String?,
    suite: String? = null,
    baseMap: String? = null,
    baseSuite: String? = null,
    hasBase: Boolean = true,
): List<String> {
    var problems = emptyList<String>()
    sandbox {
        val repository = TestRepository(root.resolve("project"))
        repository.write("tests/run.sh", "test_a() {\n  true\n}\ntest_b() { # a comment\n  test_c\n}\n")
        repository.write(MAP, baseMap)
        repository.write(SUITE, baseSuite)
        repository.commit()
        if (hasBase) repository.git("update-ref", "refs/remotes/origin/main", "HEAD")
        repository.write(MAP, map)
        repository.write(SUITE, suite)
        repository.write("results/TEST-x.ASpec.xml", RESULTS)
        repository.write("results/TEST-x.BSpec.xml", OTHER_RESULTS)
        repository.commit()
        problems = checkTestMap(repository.folder, repository.folder.resolve("results"), repository.runner)
    }
    return problems
}

class TestMapSpec : FunSpec({
    test("a valid mapping passes") {
        check(VALID, suite = "# ported\n\ntest_a\ntest_b\n").shouldBeEmpty()
    }

    test("a mapping that grows passes") {
        val problems =
            check(VALID, suite = "test_a\ntest_b\n", baseMap = "test_a\tx.ASpec#second\n", baseSuite = "test_a\n")

        problems.shouldBeEmpty()
    }

    test("a bash test without a Kotlin test fails") {
        listOf("test_a", "test_a\t", "test_a\t , ").forEach { line ->
            check("$line\n") shouldContainExactly listOf("test_a has no Kotlin test in $MAP")
        }
    }

    test("a bash test of the suite that is not mapped fails") {
        check("test_b\tx.BSpec#third\n", suite = "test_a\ntest_b\n") shouldContainExactly
            listOf("test_a has no Kotlin test in $MAP")
        check(null, suite = "test_a\n") shouldContainExactly listOf("test_a has no Kotlin test in $MAP")
    }

    listOf("missing", "disabled", "failed", "broken", "twice").forEach { name ->
        test("a mapped Kotlin test fails if it is $name") {
            check("test_a\tx.ASpec#first,x.ASpec#$name\n") shouldContainExactly
                listOf("x.ASpec#$name did not run and pass")
        }
    }

    test("a mapped bash test that does not exist fails") {
        check("test_c\tx.ASpec#first\n") shouldContainExactly listOf("test_c is in $MAP but not in tests/run.sh")
    }

    test("a bash test that is mapped twice fails") {
        check("test_a\tx.ASpec#first\ntest_a\tx.ASpec#second\n") shouldContainExactly
            listOf("test_a is mapped twice in $MAP")
    }

    test("a removed entry fails") {
        val base = "test_a\tx.ASpec#first\ntest_b\tx.BSpec#third\n"

        check("test_a\tx.ASpec#first\n", baseMap = base).shouldContainExactly(
            "test_b was removed from $MAP",
            "test_b lost the Kotlin test x.BSpec#third",
        )
    }

    test("an entry that lost a Kotlin test fails") {
        check("test_a\tx.ASpec#first\n", baseMap = "test_a\tx.ASpec#first,x.ASpec#second\n") shouldContainExactly
            listOf("test_a lost the Kotlin test x.ASpec#second")
    }

    test("a renamed Kotlin test fails because the mapping only grows") {
        check("test_a\tx.ASpec#second\n", baseMap = "test_a\tx.ASpec#first\n") shouldContainExactly
            listOf("test_a lost the Kotlin test x.ASpec#first")
    }

    test("a renamed or deleted bash test fails because the mapping only grows") {
        check("test_a\tx.ASpec#first\n", baseMap = "test_old\tx.ASpec#first\n").shouldContainExactly(
            "test_old was removed from $MAP",
            "test_old lost the Kotlin test x.ASpec#first",
        )
        check("test_old\tx.ASpec#first\n", baseMap = "test_old\tx.ASpec#first\n") shouldContainExactly
            listOf("test_old is in $MAP but not in tests/run.sh")
    }

    test("a line that was removed from the suite fails") {
        check(VALID, suite = "test_a\n", baseSuite = "test_a\ntest_b\n") shouldContainExactly
            listOf("test_b was removed from $SUITE")
    }

    test("a check without the base branch fails") {
        shouldThrow<IllegalStateException> { check(VALID, hasBase = false) }.message shouldContain "merge-base"
    }
})
