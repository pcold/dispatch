package dev.pmcb.dispatch.build

import dev.pmcb.dispatch.TestRepository
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.SystemProcessRunner
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import java.nio.file.Path
import java.util.Properties
import kotlin.io.path.createDirectories
import kotlin.io.path.reader
import kotlin.io.path.writeText

private val version = Properties().apply { Path.of("gradle.properties").reader().use(::load) }["conventions.version"]
private val plugins =
    Path.of(".gradle/gradle-conventions/build/libs/gradle-conventions-$version.jar").toAbsolutePath()

private fun linesOf(letters: String) = letters.map { "$it\n" }.joinToString("")

class DiffSizeSpec : FunSpec({
    test("the diff algorithm of the git config does not change the size") {
        val algorithms = listOf(null, "myers", "patience", "minimal", "histogram")
        val root = tempdir().toPath().toRealPath()
        val projects = algorithms.associateBy { "${it ?: "missing"}-project" }
        val ownCounts =
            projects.map { (project, algorithm) ->
                val repository = TestRepository(root.resolve(project))
                if (algorithm != null) repository.git("config", "diff.algorithm", algorithm)
                repository.write("file", linesOf("bedbeead"))
                repository.commit()
                repository.git("update-ref", "refs/remotes/origin/main", "HEAD")
                repository.write("file", linesOf("bcabedeb"))
                repository.commit()
                repository.git("diff", "--numstat", "origin/main").split('\t').take(2).sumOf { it.toInt() }
            }
        withClue("the fixture needs algorithms that differ") { ownCounts shouldBe listOf(8, 8, 10, 8, 10) }
        root.resolve("settings.gradle").writeText(projects.keys.joinToString("") { "include '$it'\n" })
        root.resolve("build.gradle").writeText(
            "buildscript { dependencies { classpath files('$plugins') } }\n" +
                "subprojects { apply plugin: dev.pmcb.conventions.DiffSizePlugin }\n",
        )
        val home = root.resolve("project-cache").createDirectories()
        val kept = System.getenv().filterKeys { it in setOf("PATH", "HOME", "GRADLE_USER_HOME") }
        val gradle = SystemProcessRunner(kept + ("JAVA_HOME" to System.getProperty("java.home")))
        val words =
            listOf("./gradlew", "-p", "$root", "--project-cache-dir", "$home", "--offline", "--no-daemon", "diffSize")

        val run = gradle.run(Command(words))

        withClue(run) { run.succeeded shouldBe true }
        run.output.lines().filter { it.startsWith("diff-size: ") } shouldBe
            algorithms.map { "diff-size: 8 non-test lines changed against origin/main" }
    }
})
