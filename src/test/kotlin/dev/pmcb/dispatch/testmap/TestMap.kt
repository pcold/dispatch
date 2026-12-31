package dev.pmcb.dispatch.testmap

import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.process.SystemProcessRunner
import org.w3c.dom.Element
import org.w3c.dom.NodeList
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.system.exitProcess

private const val MAP = "tests/kotlin-test-map.tsv"
private const val SUITE = "tests/kotlin-suite.txt"
private val bashTest = Regex("^(test_\\w+)\\(\\)", RegexOption.MULTILINE)
private val notPassed = listOf("skipped", "failure", "error")

private data class Entry(val bash: String, val kotlin: Set<String>)

fun main(arguments: Array<String>) {
    val problems =
        checkTestMap(Path.of("").toAbsolutePath(), Path.of(arguments.single()), SystemProcessRunner(System.getenv()))
    problems.forEach { System.err.println("test-map: $it") }
    if (problems.isNotEmpty()) exitProcess(1)
}

fun checkTestMap(root: Path, results: Path, runner: ProcessRunner): List<String> {
    fun read(file: String) = root.resolve(file).takeIf { it.exists() }?.readText().orEmpty()
    val base = Base(root, runner)
    val entries = entriesOf(read(MAP))
    val suite = linesOf(read(SUITE))
    val bashTests = bashTest.findAll(read("tests/run.sh")).map { it.groupValues[1] }.toSet()
    val passed = passedTests(results)
    val mapped = entries.associate { it.bash to it.kotlin }
    return buildList {
        entries.groupBy { it.bash }.filterValues { it.size > 1 }.keys.forEach { add("$it is mapped twice in $MAP") }
        (mapped.keys - bashTests).forEach { add("$it is in $MAP but not in tests/run.sh") }
        (mapped.keys + suite).filter { mapped[it].isNullOrEmpty() }.forEach { add("$it has no Kotlin test in $MAP") }
        entries.flatMap { it.kotlin }.distinct().filter { it !in passed }.forEach { add("$it did not run and pass") }
        entriesOf(base.read(MAP)).forEach { old ->
            if (old.bash !in mapped) add("${old.bash} was removed from $MAP")
            (old.kotlin - mapped[old.bash].orEmpty()).forEach { add("${old.bash} lost the Kotlin test $it") }
        }
        (linesOf(base.read(SUITE)) - suite.toSet()).forEach { add("$it was removed from $SUITE") }
    }
}

private fun linesOf(text: String) = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }

private fun entriesOf(text: String) =
    text.lines().filter { it.isNotBlank() }.map { line ->
        val kotlin = line.substringAfter('\t', "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
        Entry(line.substringBefore('\t'), kotlin.toSet())
    }

private fun passedTests(results: Path): Set<String> {
    val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
    val cases =
        results.listDirectoryEntries("TEST-*.xml")
            .flatMap { builder.parse(it.toFile()).getElementsByTagName("testcase").elements() }
            .groupBy { "${it.getAttribute("classname")}#${it.getAttribute("name")}" }
    return cases.filterValues { runs ->
        runs.none { run -> notPassed.any { run.getElementsByTagName(it).length > 0 } }
    }.keys
}

private fun NodeList.elements() = (0 until length).map { item(it) }.filterIsInstance<Element>()

private class Base(private val root: Path, private val runner: ProcessRunner) {
    private val commit = git("merge-base", "HEAD", "origin/main").trim()

    fun read(file: String): String =
        if (git("ls-tree", "--name-only", commit, "--", file).isBlank()) "" else git("show", "$commit:$file")

    private fun git(vararg arguments: String): String {
        val outcome = runner.run(Command(listOf("git", *arguments), directory = root))
        check(outcome.succeeded) { "git ${arguments.joinToString(" ")} failed: ${outcome.errors}" }
        return outcome.output
    }
}
