package dev.pmcb.dispatch.decide

import dev.pmcb.dispatch.github.Answer.Known
import dev.pmcb.dispatch.github.Answer.Missing
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

private const val HEADING = """<h2 dir="auto">Edge cases</h2>"""
private const val NO_HEADING = "the description has no heading \"## Edge cases\""
private const val NO_TABLE = "no table with rows and a column \"Test\" under \"## Edge cases\""
private const val NO_TEST = "no test in backticks in the row"
private const val NESTED =
    """<table role="table"><tbody><tr><th>Test</th></tr><tr><td>x</td><td>y</td></tr></tbody></table>"""
private val head =
    """
    $HEADING
    <markdown-accessiblity-table><table role="table">
    <thead>
    <tr>
    <th>Input</th>
    <th>Case</th>
    <th>Expected behavior</th>
    <th>Test</th>
    </tr>
    </thead>
    """.trimIndent()
private val passed = Readiness(PullRequestCheck.PASS)

internal fun edgeCaseTable(vararg tests: String): String {
    val rows = tests.joinToString("") { "<tr>\n<td>a</td>\n<td>empty</td>\n<td>b</td>\n<td>$it</td>\n</tr>\n" }
    val cells = rows.replace(Regex("`([^`]*)`"), """<code class="notranslate">$1</code>""")
    return "$head\n<tbody>\n$cells</tbody>\n</table></markdown-accessiblity-table>\n"
}

private fun oneColumn(heading: String, cell: String) =
    "<table role=\"table\"><thead><tr><th>$heading</th></tr></thead><tbody><tr><td>$cell</td></tr></tbody></table>"

private fun check(html: String, added: String = "test_empty() { :; }") = edgeCaseCheck(html, Known(added))

private fun refused(problem: String) = Readiness(PullRequestCheck.EDGE_CASES, problem)

private fun notAdded(names: String) = refused("the pull request adds no line with $names")

class EdgeCasesSpec : FunSpec({
    val complete = edgeCaseTable("`test_empty`")

    test("a description without the heading is refused") {
        check("") shouldBe refused(NO_HEADING)
        check("Edge cases") shouldBe refused(NO_HEADING)
        listOf("h1", "h3", "p").forEach { tag ->
            withClue(tag) { check(complete.replace("h2", tag)) shouldBe refused(NO_HEADING) }
        }
        check(complete.replace("Edge cases", "More edge cases")) shouldBe refused(NO_HEADING)
        check(complete.replace("Edge cases", "Edgecases")) shouldBe refused(NO_HEADING)
    }

    test("the heading counts in any case and with more spaces") {
        listOf("EDGE CASES", "Edge  Cases ", "edge\ncases", "<em>Edge</em> cases").forEach { heading ->
            withClue(heading) { check(complete.replace("Edge cases", heading)) shouldBe passed }
        }
    }

    test("a section without rows and a column for tests is refused") {
        check(HEADING) shouldBe refused(NO_TABLE)
        check("$head\n</table></markdown-accessiblity-table>") shouldBe refused(NO_TABLE)
        check(complete.replace("<th>Test<", "<th>Notes<")) shouldBe refused(NO_TABLE)
        check(complete.replace("<th>Test<", "<th>Testing<")) shouldBe refused(NO_TABLE)
    }

    test("a table in another section does not count") {
        listOf("h1", "h2").forEach { tag ->
            withClue(tag) {
                check(complete.replace("</h2>", "</h2>\n<$tag dir=\"auto\">Tests</$tag>")) shouldBe refused(NO_TABLE)
            }
        }
        check(oneColumn("Test", "<code>test_empty</code>") + HEADING) shouldBe refused(NO_TABLE)
        check("$complete<h2>Review</h2>${oneColumn("Test", "none")}") shouldBe passed
    }

    test("a heading of a lower level does not end the section") {
        val more = "<h3 dir=\"auto\">More</h3>${oneColumn("Test", "<code>test_b</code>")}"
        check(complete + more) shouldBe notAdded("test_b")
        check(HEADING + more, "test_b") shouldBe passed
    }

    test("a table in a code block does not count") {
        val block = "<pre class=\"notranslate\"><code class=\"notranslate\">"
        val table = "| Test |\n| --- |\n| `test_empty` |\n"
        check("$block## Edge cases\n\n$table</code></pre>") shouldBe refused(NO_HEADING)
        check("$HEADING\n$block$table\nNone: an example.\n</code></pre>") shouldBe refused(NO_TABLE)
        check("$complete<pre><code>make test\n</code></pre>") shouldBe passed
    }

    test("the column for tests can have another place and name and alignment") {
        listOf("Tests", "TEST", " test ", "<code>Test</code>").forEach { name ->
            val html =
                "$HEADING<table><thead><tr><th align=\"left\">Input</th><th align=\"center\">$name</th>" +
                    "<th>Notes</th></tr></thead><tbody>" +
                    "<tr><td><code>a | b</code></td><td align=\"center\"><code>test_empty</code></td>" +
                    "<td><code>not_a_test</code></td></tr></tbody></table>"
            withClue(name) { check(html) shouldBe passed }
        }
    }

    test("the first column for tests counts") {
        val html =
            "$HEADING<table><tr><th>Test</th><th>Tests</th></tr>" +
                "<tr><td><code>test_empty</code></td><td><code>other</code></td></tr></table>"
        check(html) shouldBe passed
    }

    test("a row without a test is refused") {
        val row = "$NO_TEST | a | empty | b |"
        check(edgeCaseTable("`test_empty`", "")) shouldBe refused("$row |")
        check(edgeCaseTable("`test_empty`", "` `")) shouldBe refused("$row |")
        check(edgeCaseTable("`test_empty`", "a &lt; test_empty")) shouldBe refused("$row a < test_empty |")
        check(edgeCaseTable("", "`test_empty`", "x")) shouldBe refused("$row |")
        val textBelow = "<tr>\n<td>Text with <code>code</code></td>\n<td></td>\n<td></td>\n<td></td>\n</tr>\n</tbody>"
        check(complete.replace("</tbody>", textBelow)) shouldBe refused("$NO_TEST | Text with code | | | |")
    }

    test("a row with fewer cells than the header is refused") {
        check(complete.replace("</tbody>", "<tr><td>a</td></tr></tbody>")) shouldBe refused("$NO_TEST | a |")
    }

    test("a nested table is part of its cell") {
        check(edgeCaseTable("`test_empty`$NESTED", "")) shouldBe refused("$NO_TEST | a | empty | b | |")
        check(edgeCaseTable("`test_empty`$NESTED", "`test_x`")) shouldBe notAdded("test_x")
        check(edgeCaseTable(NESTED)) shouldBe refused("$NO_TEST | a | empty | b | Testxy |")
        val nestedFirst = edgeCaseTable("$NESTED`test_empty`", "`test_empty`")
        check(nestedFirst.replace("<th>Case</th>", "<th>Case$NESTED</th>")) shouldBe passed
        check(nestedFirst.replace("<th>Case</th>", "<th>$NESTED</th>")) shouldBe passed
        check(edgeCaseTable("<table><tr><td>`test_empty`</td></tr></table>")) shouldBe passed
    }

    test("a reason replaces the table") {
        listOf(
            "<p dir=\"auto\">None: it only changes a text.</p>",
            "<p>None:no space</p>",
            "<p dir=\"auto\">A note.<br>\nNone: <code class=\"notranslate\">README.md</code> only.<br>\nMore.</p>",
        ).forEach { withClue(it) { check("$HEADING\n$it") shouldBe passed } }
    }

    test("an empty or misplaced reason is refused") {
        listOf(
            "<p dir=\"auto\">None:</p>",
            "<p>None:<br>\na reason on the next line</p>",
            "<p>none: a reason</p>",
            "<p>The reason is None: a reason</p>",
            "<ul><li>None: a list</li></ul>",
            "<h1>Other</h1><p>None: a reason</p>",
        ).forEach { withClue(it) { check("$HEADING\n$it") shouldBe refused(NO_TABLE) } }
    }

    test("a reason does not replace the tests of a table") {
        check("${edgeCaseTable("`test_x`")}<p>None: a text.</p>") shouldBe notAdded("test_x")
        check("${edgeCaseTable("")}<p>None: a text.</p>") shouldBe refused("$NO_TEST | a | empty | b | |")
    }

    test("a name can have spaces and characters that HTML escapes") {
        val name = "it(&#39;is &lt;b&gt; &amp;amp; \"c\" &quot;| d&#39;)"
        val color = "#ffffff<span class=\"ml-1\" style=\"height: 8px;\"></span>"
        val added = "it('is <b> &amp; \"c\" \"| d')\ncolor '#ffffff'"
        check(edgeCaseTable("`$name`", "`$color`"), added) shouldBe passed
    }

    test("a test that no added line has is refused") {
        val added = "test_new() { :; }\n++ test_plus\ntest_empty_list() { :; }\nxtest_y\ntest_ä"
        listOf("test_nowhere", "test_empty", "TEST_NEW", "test_n.*", "test_y", "list").forEach { name ->
            withClue(name) { check(edgeCaseTable("`test_new`", "`$name`"), added) shouldBe notAdded(name) }
        }
        check(edgeCaseTable("`x y`, `test_new`", "`z`"), added) shouldBe notAdded("x y, z")
        check(edgeCaseTable("`test_new`, `test_plus`", "`test_`"), added) shouldBe passed
        check(complete, "") shouldBe notAdded("test_empty")
        check(complete, "test_empty_list test_empty") shouldBe passed
    }

    test("the diff is asked for only if the table is complete") {
        edgeCaseCheck(complete, added = null).shouldBeNull()
        edgeCaseCheck("", added = null) shouldBe refused(NO_HEADING)
    }

    test("an unreadable diff is no refusal") {
        edgeCaseCheck(complete, Missing("bad object")) shouldBe Readiness(PullRequestCheck.EDGE_CASES_UNKNOWN)
    }
})
