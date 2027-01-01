package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.ProcessRunner
import dev.pmcb.dispatch.process.billingVariables
import dev.pmcb.dispatch.refuse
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

private const val ACTIONS = "https://github.com/pcold/actions"
private const val REVIEW = """\.github/workflows/claude-review\.yml"""
private val usesFormat =
    Regex("""^ *uses: *(?:pcold/actions/$REVIEW@([A-Za-z0-9]\S*)|\./$REVIEW(?=\s|$))""", RegexOption.MULTILINE)

internal class LocalReview(
    private val runner: ProcessRunner,
    private val environment: HookEnvironment,
    private val reviews: Reviews,
    private val errors: PrintStream,
    private val head: Head,
) {
    private val settings = environment.settings
    private val workflow = checkNotNull(settings[Setting.LOCAL_REVIEW])

    fun check() {
        val result = reviews.resultOf(head.commit) ?: review()
        errors.println("dispatch: local review of ${head.commit}: ${result.verdict}, ${result.defects} DEFECT")
        result.findings.forEach { errors.println("- ${it.severity} at ${it.place}: ${it.body}") }
        if (result.defects == 0) return
        reviews.requireRoom(head.branch)
        refuse(
            "refused to push ${head.branch}: the local review found a DEFECT. " +
                "Fix the findings, commit and push again. The next review must find fewer than ${result.defects}.",
        )
    }

    @OptIn(ExperimentalPathApi::class)
    @Suppress("CaughtExceptionLogging", "SwallowedException") // -- the refusal names the cause
    private fun review(): LocalResult {
        reviews.requireRoom(head.branch)
        reviews.recordStart()
        errors.println("dispatch: reviewing ${head.commit} before the push. This can take many minutes.")
        val folder = createTempDirectory("dispatch-review")
        val output =
            try {
                reviewIn(folder)
            } finally {
                folder.deleteRecursively()
            }
        return try {
            reviews.record(head.commit, output)
        } catch (unreadable: IllegalArgumentException) {
            stopUnfinished()
        }
    }

    private fun reviewIn(folder: Path): String {
        val removed = billingVariables + git("rev-parse", "--local-env-vars").lines()
        val base = git("rev-parse", "-q", "--verify", "refs/remotes/origin/${settings[Setting.BASE_BRANCH]}").trim()
        val tree = folder.resolve("tree").createDirectory()
        plainGit(tree, "init", "-q")
        val objects = git("rev-parse", "--path-format=absolute", "--git-path", "objects")
        tree.resolve(".git/objects/info/alternates").writeText(objects)
        plainGit(tree, "checkout", "-q", "--detach", head.commit)
        val pull = reviews.pullRequest(head.branch)
        val changes = folder.resolve("changes")
        changes.writeText(
            pull?.let { "${it.title}\n${it.content.description}\n" }.orEmpty() +
                plainGit(tree, "log", "$base..${head.commit}") +
                plainGit(tree, "diff", "--patch-with-raw", "$base...${head.commit}"),
        )
        val earlier = folder.resolve("earlier")
        earlier.writeText(reviews.earlierDefects(head.branch).joinToString("") { "- $it\n" })
        val action = actionFor(tree, folder.resolve("action"), removed)
        val script = environment.engine.resolve("local-review.mjs")
        val words = listOf("node", "$script", "$action", workflow, "$changes", base, head.commit, "$earlier")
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

    private fun git(vararg arguments: String): String =
        run(Command(listOf("git", "-C", "${environment.directory}") + arguments))

    private fun plainGit(tree: Path, vararg arguments: String): String {
        val own = mapOf("HOME" to "/dev/null", "GIT_CONFIG_NOSYSTEM" to "1")
        val kept = environment.variables.filterKeys { it == "PATH" }
        val removed = environment.variables.keys
        return run(Command(listOf("git", "-C", "$tree") + arguments, kept + own, removed = removed))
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
