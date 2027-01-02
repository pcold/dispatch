package dev.pmcb.dispatch.session

import dev.pmcb.dispatch.FakeLinear
import dev.pmcb.dispatch.Linear
import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.git.Ready
import dev.pmcb.dispatch.github.known
import dev.pmcb.dispatch.http.HttpAnswer
import dev.pmcb.dispatch.observed.LIVING
import dev.pmcb.dispatch.observed.SessionRecords
import dev.pmcb.dispatch.observed.StopTimers
import dev.pmcb.dispatch.observed.Timer
import dev.pmcb.dispatch.observed.record
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.Processes
import dev.pmcb.dispatch.process.SystemProcessRunner
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.maps.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createParentDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

private const val OLD = "11111111-2222-4333-a444-555555555555"
private const val NOT_MOVED = "ABC-1: could not move it to In Progress in Linear"
private const val UUID = "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"
private val system = SystemProcessRunner(mapOf("PATH" to System.getenv("PATH")))

private fun initOf(session: String) = """{"type":"system","subtype":"init","session_id":"$session"}"""

private fun settingsIn(root: Path) =
    Settings(
        mapOf(
            Setting.DISPATCH_HOME to "$root/d",
            Setting.GH_REPO to "example-owner/example-repo",
            Setting.GATES to "make",
            Setting.LOCAL_REVIEW to "",
        ),
    )

fun main(arguments: Array<String>) {
    val root = Path.of(arguments.single())
    val linear = Linear(FakeLinear(), key = null, ::println)
    val inputs = PromptInputs("ABC-1", "Fix the thing\n", "Do @@TICKET@@.\n", Ready(BRANCH, root.resolve("wt/abc-1")))
    SessionLauncher(system, settingsIn(root), root.resolve("engine"), Processes(), linear, ::println)
        .launch(inputs, previous = null, resumes = 0)
}

class SessionLauncherSpec : FunSpec({
    fun LaunchSandbox.sessionAfter(log: String?, errors: String? = null, isResumed: Boolean = false): SessionJob {
        log?.let { write("logs/ABC-1-1.jsonl", it) }
        errors?.let { write("logs/ABC-1-1.stderr", it) }
        launch(record().copy(session = OLD, log = "$home/logs/ABC-1-1.jsonl", isResumed = isResumed))
        return job()
    }

    fun LaunchSandbox.shouldBeNew(job: SessionJob) {
        job.isResumed shouldBe false
        job.session shouldMatch UUID
        job.session shouldNotBe OLD
        saved().record.session shouldBe job.session
    }

    test("a launch starts one detached job and records the running session with its process") {
        launchSandbox {
            val before = Clock.System.now()

            val launched = launch()

            val running = saved()
            running.record shouldBe launched
            running.isRunning shouldBe true
            launched shouldBe
                record().copy(
                    attempt = 1,
                    session = job().session,
                    log = "$home/logs/ABC-1-1.jsonl",
                    startedAt = launched.startedAt,
                )
            (launched.startedAt in before..Clock.System.now()) shouldBe true
            starts.single().words.drop(3).dropLast(1) shouldContainExactly
                listOf("$home/logs/job-wrapper.log", "$engine/bin/dispatch", "--session") +
                listOf("$home/logs/ABC-1-1", "$home/state/ABC-1.exit")
            job() shouldBe
                SessionJob(
                    worktree = "${git.folder}",
                    session = launched.session,
                    isResumed = false,
                    model = "opus",
                    permissionMode = "bypassPermissions",
                    maxTurns = null,
                    mode = "/poteto-mode",
                    autoCompactWindow = 200_000,
                )
            log.first() shouldBe
                "ABC-1: launched attempt 1, pid $LIVING, --session-id ${launched.session}, auto-compact window 200000"
        }
    }

    test("the job gets the model, the turns, the mode and the window of the config") {
        launchSandbox {
            git.set(Setting.MODEL, "sonnet")
            git.set(Setting.PERMISSION_MODE, "acceptEdits")
            git.set(Setting.MAX_TURNS, "7")
            git.set(Setting.MODE, "")
            git.set(Setting.AUTO_COMPACT_WINDOW, "150000")

            val launched = launch()

            job().run { listOf(session, model, permissionMode, maxTurns, mode, autoCompactWindow) } shouldBe
                listOf(launched.session, "sonnet", "acceptEdits", 7L, null, 150_000L)
        }
    }

    test("the record is saved without a process before the start, so a start that fails is an ended session") {
        launchSandbox {
            onStart = {
                saved().isRunning shouldBe false
                saved().record.attempt shouldBe 1
                Outcome(1, errors = "no log")
            }

            shouldThrow<IOException> { launch() }.message shouldContain "no log"

            saved().isRunning shouldBe false
            saved().record.isDecided shouldBe false
            linear.posts.shouldBeEmpty()
        }
    }

    test("a job that has already ended is not a running session") {
        launchSandbox {
            onStart = { Outcome(0, "41\n") }

            launch().pid shouldBe 41

            saved().isRunning shouldBe false
        }
    }

    test("a launch sets new stop timers and no stop reason and keeps the number of resumes") {
        launchSandbox {
            val timer = Timer("7", 90.seconds)
            val stopped =
                record().copy(timers = StopTimers(timer, timer, timer), stopReason = "x", isDecided = true, resumes = 1)

            launch(stopped, resumes = 2)

            saved().record.run { listOf(timers, stopReason, isDecided, resumes) } shouldBe
                listOf(StopTimers(), null, false, 2)
        }
    }

    test("the number of an attempt is the first one without a prompt file") {
        launchSandbox {
            launch().attempt shouldBe 1
            home.resolve("logs/ABC-1-1.prompt.md").readText() shouldStartWith "Do ABC-1 on $BRANCH.\n"
            launch().attempt shouldBe 2
            write("logs/ABC-1-4.prompt.md")
            launch().attempt shouldBe 3
            launch().attempt shouldBe 5
        }
    }

    test("files of other tickets, drafts and logs without a prompt do not use up a number") {
        launchSandbox {
            listOf("ABC-11-1.prompt.md", "ABC-1-01.prompt.md", "ABC-1-1.prompt.md.new", "ABC-1-1.jsonl")
                .forEach { write("logs/$it") }

            launch().attempt shouldBe 1
        }
    }

    test("a session that began is resumed after a crash with the same id") {
        launchSandbox {
            val first = launch()
            runJob() shouldBe 0
            val second = launch(first)
            runJob() shouldBe 0

            sessions shouldContainExactly listOf("--session-id ${first.session}", "--resume ${first.session}")
            second.attempt shouldBe 2
            log.last() shouldStartWith "ABC-1: launched attempt 2, pid $LIVING, --resume ${first.session}, "
        }
    }

    test("a session that never began is not resumed") {
        launchSandbox {
            claude = "echo 'network error' >&2; exit 1"
            val first = launch()
            runJob() shouldBe 1

            launch(first)

            shouldBeNew(job())
            job().session shouldNotBe first.session
        }
    }

    test("a session survives attempts that fail early until Claude does not have it any more") {
        launchSandbox {
            val first = launch().also { runJob() }
            claude = "echo 'network error' >&2; exit 1"
            val second = launch(first).also { runJob() }
            val third = launch(second).also { runJob() }
            claude = "echo 'No conversation found with session ID: x' >&2; exit 1"
            val fourth = launch(third).also { runJob() }
            val fifth = launch(fourth)

            listOf(second, third, fourth).map { it.session }.distinct() shouldBe listOf(first.session)
            sessions.drop(1).distinct() shouldBe listOf("--resume ${first.session}")
            fifth.session shouldNotBe first.session
            shouldBeNew(job())
        }
    }

    test("a log without an init event of a session starts a new session") {
        val logs =
            mapOf(
                "missing" to null,
                "empty" to "",
                "blank lines" to "\n \n",
                "no init" to """{"type":"system","subtype":"status","session_id":"s-2"}""",
                "no JSON" to "subtype init session_id s-2",
                "cut" to initOf("s-2").dropLast(1),
                "no object" to "[${initOf("s-2")}]\n\"init\"\nnull\n7",
                "nested" to """{"type":"user","message":${initOf("s-2")}}""",
                "no id" to """{"subtype":"init"}""",
                "empty id" to initOf(""),
                "null" to """{"subtype":"init","session_id":null}""",
            )
        logs.forEach { (case, text) -> withClue(case) { launchSandbox { shouldBeNew(sessionAfter(text)) } } }
    }

    test("the first init event of a log names the session to resume") {
        val logs =
            mapOf(
                "without a newline" to initOf("s-2"),
                "with other fields and spaces" to
                    """ { "session_id" : "s-2", "tools": [{"a": {}}], "subtype" : "init" } """,
                "after damaged lines" to "{\"subtype\":\"in\n[]\n\n${initOf("s-2")}\n",
                "after an init without an id" to "${initOf("")}\n${initOf("s-2")}\n",
                "several" to "${initOf("s-2")}\n${initOf("s-3")}\n",
            )
        logs.forEach { (case, text) ->
            withClue(case) {
                launchSandbox {
                    sessionAfter(text).run { session to isResumed } shouldBe ("s-2" to true)
                    saved().record.run { session to isResumed } shouldBe ("s-2" to true)
                }
            }
        }
    }

    test("a log that is not valid UTF-8 still names its session") {
        launchSandbox {
            val log = home.resolve("logs/ABC-1-1.jsonl").createParentDirectories()
            log.writeBytes(byteArrayOf(0xC3.toByte(), 0x28, 0x0A) + initOf("s-2").toByteArray())

            sessionAfter(log = null).session shouldBe "s-2"
        }
    }

    test("a resumed session is given up only if Claude does not find it and it did not begin") {
        val lost = "No conversation found with session ID: $OLD\n"
        launchSandbox { sessionAfter(log = null, isResumed = true).session shouldBe OLD }
        launchSandbox { sessionAfter("", "API error\n", isResumed = true).session shouldBe OLD }
        launchSandbox { shouldBeNew(sessionAfter("", "Warning\nError: $lost", isResumed = true)) }
        launchSandbox { sessionAfter(initOf(OLD), lost, isResumed = true).session shouldBe OLD }
    }

    test("the job gets the variables of the engine and of the config") {
        launchSandbox {
            launch()

            starts.last().environment shouldBe
                mapOf(
                    "DISPATCH_ENGINE" to "$engine",
                    "BUILD_LOCK" to "",
                    "DISPATCH_BASE_BRANCH" to "main",
                    "DISPATCH_BRANCH_PREFIX" to "dispatch",
                    "DISPATCH_CI_CAP" to "10",
                    "DISPATCH_REVIEW_CAP" to "5",
                    "DISPATCH_REVIEW_CONTRACT" to ".github/review-contract.md",
                    "DISPATCH_PERMISSION_MODE" to "bypassPermissions",
                    "DISPATCH_HIGH_RISK_PATHS" to
                        "**/migration/** **/migrations/** **/auth/** **/authentication/** **/authorization/** " +
                        "**/crypto/** **/security/** **/*.tf .github/actions/** .github/workflows/**",
                    "DISPATCH_BLOCKING_LABELS" to "DEFECT,NEEDS JUSTIFICATION",
                    "DISPATCH_LOCAL_REVIEW" to "",
                    "DISPATCH_GH_REPO" to "example-owner/example-repo",
                    "DISPATCH_PUSH_GUARD" to "$home/push-guard/ABC-1",
                )
        }
    }

    test("a launched session can run the self-review that its prompt names from the installation") {
        launchSandbox {
            engine = Path.of(checkNotNull(System.getProperty("launcher"))).parent.parent
            val claude = git.root.resolve("bin/claude").createParentDirectories()
            claude.writeText("#!/bin/sh\ncat > '${git.root}/prompt'\necho \"$*\"\necho 'SELF_REVIEW: clean'\n")
            claude.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
            launch()
            git.commit("a", "b\n")
            val script = "\"\$DISPATCH_ENGINE/self-review.sh\""
            home.resolve("logs/ABC-1-1.prompt.md").readText() shouldContain script
            val environment =
                starts.last().environment + ("PATH" to "${claude.parent}:${System.getenv("PATH")}")

            val outcome = system.run(Command(listOf("bash", "-c", script), environment, git.folder))

            outcome shouldBe Outcome(0, "-p --model opus --permission-mode default\nSELF_REVIEW: clean\n")
            git.root.resolve("prompt").readText() shouldStartWith
                "Review the whole diff \"git diff origin/main...HEAD\" of this repository"
            home.resolve("push-guard/ABC-1/self-reviews").readText() shouldContain " clean\n"
        }
    }

    test("the variables of the job follow each setting") {
        launchSandbox {
            git.set(Setting.BUILD_LOCK, "/tmp/build lock")
            git.set(Setting.BASE_BRANCH, "release")
            git.set(Setting.BRANCH_PREFIX, "disp")
            git.set(Setting.CI_CAP, "3")
            git.set(Setting.REVIEW_CAP, "2")
            git.set(Setting.REVIEW_CONTRACT, "contract.md")
            git.set(Setting.PERMISSION_MODE, "acceptEdits")
            git.set(Setting.HIGH_RISK_PATHS, "a/**\n b/** c\n")
            git.set(Setting.FINDING_LABELS, "\nBUG\nNIT\n\nNIT PICK\nNIT\n")
            git.set(Setting.LOCAL_REVIEW, ".github/workflows/review.yml")

            launch()

            starts.last().environment shouldContainAll
                mapOf(
                    "BUILD_LOCK" to "/tmp/build lock",
                    "DISPATCH_BASE_BRANCH" to "release",
                    "DISPATCH_BRANCH_PREFIX" to "disp",
                    "DISPATCH_CI_CAP" to "3",
                    "DISPATCH_REVIEW_CAP" to "2",
                    "DISPATCH_REVIEW_CONTRACT" to "contract.md",
                    "DISPATCH_PERMISSION_MODE" to "acceptEdits",
                    "DISPATCH_HIGH_RISK_PATHS" to "a/** b/** c",
                    "DISPATCH_BLOCKING_LABELS" to "BUG,NIT PICK",
                    "DISPATCH_LOCAL_REVIEW" to ".github/workflows/review.yml",
                )
        }
    }

    test("no high-risk paths and no blocking labels are empty variables") {
        launchSandbox {
            git.set(Setting.HIGH_RISK_PATHS, "")
            git.set(Setting.FINDING_LABELS, "NIT")

            launch()

            starts.last().environment shouldContainAll
                mapOf("DISPATCH_HIGH_RISK_PATHS" to "", "DISPATCH_BLOCKING_LABELS" to "")
        }
    }

    test("a launch installs the push guard and repairs it the next time") {
        launchSandbox {
            val first = launch()
            runJob() shouldBe 0
            val hook = home.resolve("push-guard/ABC-1/hooks/pre-push")
            hook.writeText("")
            runJob() shouldBe 98

            launch(first)

            runJob() shouldBe 0
        }
    }

    test("a push guard that cannot be installed is logged, and the job does not start a session") {
        launchSandbox {
            write("push-guard/ABC-1/hooks", "no folder")
            launch()
            log.first() shouldContain "ABC-1: could not install the push guard: "
            runJob() shouldBe 98
        }
        launchSandbox {
            launch(inputs = inputs(git.root.resolve("missing")))
            log.first() shouldContain "ABC-1: could not install the push guard: git "
            runJob() shouldBe 97
            sessions.shouldBeEmpty()
        }
    }

    test("a launch removes the old exit file and the refused push, but not the count of the pushes") {
        launchSandbox {
            write("state/ABC-1.exit", "1\n")
            write("state/ABC-11.exit", "1\n")
            write("push-guard/ABC-1/refused", "of CI_CAP=10\n")
            write("push-guard/ABC-1/pushes", "a\n")

            launch()

            listOf("state/ABC-1.exit", "push-guard/ABC-1/refused", "state/ABC-11.exit", "push-guard/ABC-1/pushes")
                .map { home.resolve(it).exists() } shouldBe listOf(false, false, true, true)
        }
    }

    test("a new job moves its issue to In Progress after the start") {
        listOf("triage", "backlog", "unstarted").forEach { type ->
            launchSandbox {
                linear.issues["ABC-1"] = type
                onStart = {
                    linear.posts.shouldBeEmpty()
                    Outcome(0, "$LIVING\n")
                }

                launch()

                linear.moves shouldBe listOf("ABC-1" to "progress-uuid")
                log.last() shouldBe "ABC-1: moved to In Progress in Linear"
            }
        }
    }

    test("a new job never moves its issue back") {
        listOf("started", "completed", "canceled", "duplicate", "unknown").forEach { type ->
            launchSandbox {
                linear.issues["ABC-1"] = type

                launch()

                linear.posts.size shouldBe 1
                linear.moves.shouldBeEmpty()
                log.size shouldBe 1
            }
        }
    }

    test("a new job without a key does not ask Linear") {
        launchSandbox {
            key = null

            launch()

            saved().isRunning shouldBe true
            linear.posts.shouldBeEmpty()
        }
    }

    test("a resume does not ask Linear") {
        launchSandbox {
            sessionAfter(initOf("s-2")).isResumed shouldBe true

            linear.posts.shouldBeEmpty()
        }
    }

    test("a job runs even if Linear does not move its issue") {
        val failures =
            mapOf<String, FakeLinear.() -> Unit>(
                "could not ask Linear: no route" to { disconnected = IOException("no route") },
                "Linear refused a request with HTTP 500" to { fixedAnswers += HttpAnswer(500, "") },
                "$NOT_MOVED: Invalid scope: write required" to { moveError = "Invalid scope: write required" },
                "$NOT_MOVED: Entity not found: Issue" to { issues.clear() },
            )
        failures.forEach { (message, fail) ->
            launchSandbox {
                linear.fail()

                launch()

                saved().isRunning shouldBe true
                log shouldContain message
                log.last() shouldStartWith NOT_MOVED
            }
        }
    }

    test("the job and its record survive the end of the process that launched it") {
        launchSandbox {
            val launcher = engine.resolve("bin/dispatch").createParentDirectories()
            val wait = "until [ -e '${git.root}/go' ]; do sleep 0.05; done"
            launcher.writeText("#!/bin/sh\n$wait\necho 0 > \"$3\"\n")
            launcher.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
            home.resolve("state/x").createParentDirectories()
            val java = "${System.getProperty("java.home")}/bin/java"
            val main = "${SessionLauncherSpec::class.java.packageName}.SessionLauncherSpecKt"
            val words = listOf(java, "-cp", System.getProperty("java.class.path"), main, "${git.root}")

            val outcome = system.run(Command(words))

            withClue(outcome.errors) { outcome.exitCode shouldBe 0 }
            val running = SessionRecords(settingsIn(git.root), Processes()).read().known().own.getValue("ABC-1").known()
            try {
                outcome.output shouldStartWith "ABC-1: launched attempt 1, pid ${running.record.pid}, --session-id "
                running.isRunning shouldBe true
                git.root.resolve("go").writeText("")
                runBlocking {
                    eventually(20.seconds) { home.resolve("state/ABC-1.exit").readText() shouldBe "0\n" }
                }
            } finally {
                ProcessHandle.of(running.record.pid).ifPresent { it.destroyForcibly() }
            }
        }
    }
})
