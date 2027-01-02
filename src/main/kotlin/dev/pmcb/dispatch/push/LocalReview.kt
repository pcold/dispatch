package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.process.isBillingVariable
import dev.pmcb.dispatch.refuse
import dev.pmcb.dispatch.state.Defect
import dev.pmcb.dispatch.state.Review
import dev.pmcb.dispatch.state.ReviewStart
import dev.pmcb.dispatch.state.TicketState
import dev.pmcb.dispatch.state.publicLines
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Clock

private const val DEFECT = "DEFECT"
private const val ACTIONS = "https://github.com/pcold/actions"
private const val REVIEW = """\.github/workflows/claude-review\.yml"""
private val usesFormat =
    Regex("""^ *uses: *(?:pcold/actions/$REVIEW@([A-Za-z0-9]\S*)|\./$REVIEW(?=\s|$))""", RegexOption.MULTILINE)
private val json = Json { ignoreUnknownKeys = true }

@Serializable
private data class LocalResult(
    val verdict: String,
    val defects: Int,
    val findings: List<LocalFinding>,
    val model: String? = null,
)

@Serializable
private data class LocalFinding(
    val severity: String,
    val body: String,
    private val path: String? = null,
    private val line: Int? = null,
    private val posted: Boolean = false,
    private val repeated: Boolean = false,
) {
    private val position = listOfNotNull(path, line).joinToString(":").ifEmpty { null }
    val place: String get() = position ?: "pull request"
    val asDefect: Defect get() = Defect(position, isRepeated = posted || repeated)
}

internal data class Head(val commit: String, val branch: String)

internal class LocalReview(
    private val runner: ProcessRunner,
    private val settings: Settings,
    private val variables: Map<String, String>,
    private val directory: Path,
    private val engine: Path,
    private val records: ReviewRecords,
    private val errors: PrintStream,
    private val head: Head,
) {
    private val workflow = checkNotNull(settings[Setting.LOCAL_REVIEW])

    fun check() {
        val before = records.read()
        val recorded = (before.pastReviews + before.reviews).lastOrNull { it.ci == null && it.head == head.commit }
        if (recorded != null) report("${recorded.defects} DEFECT", listOf(recorded.text).filter { it.isNotEmpty() })
        val defects = recorded?.defects ?: review(before)
        if (defects == 0) return
        refuse(
            "refused to push ${head.branch}: the local review found a DEFECT. " +
                "Fix the findings, commit and push again.",
        )
    }

    private fun report(result: String, findings: List<String>) {
        errors.println("dispatch: local review of ${head.commit}: $result")
        findings.forEach(errors::println)
    }

    private fun review(before: TicketState): Int {
        records.add(ReviewStart(head.commit))
        errors.println("dispatch: reviewing ${head.commit} before the push. This can take many minutes.")
        val result = resultOf(outputOfReview(before))
        report(
            "${result.verdict}, ${result.defects} DEFECT",
            result.findings.map { "- ${it.severity} at ${it.place}: ${it.body}" },
        )
        val defects = result.findings.filter { it.severity == DEFECT }
        val found = defects.map { it.asDefect }
        records.add(
            Review(
                head.commit,
                ci = null,
                defects = result.defects,
                isRepeated = found.any { it.isRepeated },
                text = publicLines(defects.map { "- ${it.place}: ${it.body}" }),
                found = found,
                at = Clock.System.now(),
                verdict = result.verdict,
                model = result.model,
            ),
        )
        return result.defects
    }

    @Suppress("CaughtExceptionLogging") // -- this prints the cause for the session
    private fun resultOf(output: String): LocalResult =
        try {
            json.decodeFromString<LocalResult>(output)
        } catch (unreadable: IllegalArgumentException) {
            errors.println("the review printed an unreadable result: ${unreadable.message?.substringBefore('\n')}")
            stopUnfinished()
        }

    @OptIn(ExperimentalPathApi::class)
    private fun outputOfReview(before: TicketState): String {
        val folder = createTempDirectory("dispatch-review")
        return try {
            reviewIn(folder, before)
        } finally {
            folder.deleteRecursively()
        }
    }

    private fun reviewIn(folder: Path, before: TicketState): String {
        val billing = variables.keys.filter(::isBillingVariable)
        val removed = git("rev-parse", "--local-env-vars").lines().toSet() + billing
        val base = git("rev-parse", "-q", "--verify", "refs/remotes/origin/${settings[Setting.BASE_BRANCH]}").trim()
        val tree = folder.resolve("tree").createDirectory()
        plainGit(tree, "init", "-q")
        val objects = git("rev-parse", "--path-format=absolute", "--git-path", "objects")
        tree.resolve(".git/objects/info/alternates").writeText(objects)
        plainGit(tree, "checkout", "-q", "--detach", head.commit)
        val changes = folder.resolve("changes")
        changes.writeText(
            records.descriptionOf(head.branch) +
                plainGit(tree, "log", "$base..${head.commit}") +
                plainGit(tree, "diff", "--patch-with-raw", "$base...${head.commit}"),
        )
        val earlier = folder.resolve("earlier")
        val defects = before.reviews.filter { it.defects > 0 }
        earlier.writeText(defects.joinToString("") { "${it.text}\n" })
        val action = actionFor(tree, folder.resolve("action"), removed)
        val script = "$engine/local-review.mjs"
        val words = listOf("node", script, "$action", workflow, "$changes", base, head.commit, "$earlier")
        val gitSettings = mapOf("GIT_CONFIG_GLOBAL" to "/dev/null", "GIT_CONFIG_NOSYSTEM" to "1")
        return run(Command(words, gitSettings, tree, removed = removed))
    }

    private fun actionFor(tree: Path, fetched: Path, removed: Set<String>): Path {
        val text = tree.resolve(workflow).let { if (it.exists()) it.readText() else "" }
        val uses = usesFormat.find(text)
        if (uses == null) {
            errors.println("$workflow does not use the review of pcold/actions")
            stopUnfinished()
        }
        val reference = uses.destructured.component1().ifEmpty { return tree }
        listOf(
            listOf("init", "-q"),
            listOf("fetch", "-q", "--depth", "1", ACTIONS, reference),
            listOf("checkout", "-q", "FETCH_HEAD"),
        ).forEach { run(Command(listOf("git", "-C", "${fetched.createDirectories()}") + it, removed = removed)) }
        return fetched
    }

    private fun git(vararg arguments: String): String = run(Command(listOf("git", "-C", "$directory") + arguments))

    private fun plainGit(tree: Path, vararg arguments: String): String {
        val own = mapOf("HOME" to "/dev/null", "GIT_CONFIG_NOSYSTEM" to "1")
        val kept = variables.filterKeys { it == "PATH" }
        return run(Command(listOf("git", "-C", "$tree") + arguments, kept + own, removed = variables.keys))
    }

    private fun run(command: Command): String {
        val outcome = runner.run(command)
        errors.print(outcome.errors)
        if (!outcome.succeeded) stopUnfinished()
        return outcome.output
    }

    private fun stopUnfinished(): Nothing =
        refuse("refused to push ${head.branch}: the local review did not finish. Push again to repeat it.")
}
