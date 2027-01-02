package dev.pmcb.dispatch.process

import dev.pmcb.dispatch.sandbox
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.time.Duration
import java.time.Instant
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.jvm.optionals.getOrNull
import kotlin.time.Duration.Companion.milliseconds

class SystemProcessRunnerSpec : FunSpec({
    val path = "PATH" to System.getenv("PATH")

    fun shell(script: String) = listOf("sh", "-c", script)

    test("a command gets its arguments unchanged") {
        val command = Command(listOf("printf", "%s|", "a b", "\$HOME", "", "'\"*"))

        SystemProcessRunner(mapOf(path)).run(command) shouldBe Outcome(0, "a b|\$HOME||'\"*|")
    }

    test("a command gets its environment and directory and input") {
        sandbox {
            val command = Command(shell("pwd; echo \"\$A \$B\"; cat"), mapOf("B" to "2"), root, "text\n")

            SystemProcessRunner(mapOf(path, "A" to "1", "B" to "1")).run(command) shouldBe
                Outcome(0, "$root\n1 2\ntext\n")
        }
    }

    test("the outcome has the exit code and both outputs") {
        val outcome = SystemProcessRunner(mapOf(path)).run(Command(shell("echo out; echo err >&2; exit 3")))

        outcome shouldBe Outcome(3, "out\n", "err\n")
        outcome.succeeded shouldBe false
    }

    test("a command that writes a lot to both outputs ends") {
        val script = "i=0; while [ \$i -lt 20000 ]; do echo 0123456789; echo 0123456789 >&2; i=\$((i + 1)); done"
        val outcome = SystemProcessRunner(mapOf(path)).run(Command(shell(script)))

        outcome.output.length to outcome.errors.length shouldBe (220_000 to 220_000)
    }

    test("a command streams its output to a file while it runs") {
        sandbox {
            val file = root.resolve("stream")
            val script = "echo first; until grep -q first '$file'; do sleep 0.02; done; echo second"
            val command = Command(shell(script), streamTo = file, timeout = 20_000.milliseconds)

            SystemProcessRunner(mapOf(path)).run(command) shouldBe Outcome(0)

            file.readText() shouldBe "first\nsecond\n"
        }
    }

    test("a timeout stops the command and its descendants") {
        sandbox {
            val pid = root.resolve("pid")
            val script = "sleep 60 & echo \$! > '$pid'; wait"
            val start = Instant.now()

            val outcome = SystemProcessRunner(mapOf(path)).run(Command(shell(script), timeout = 1_000.milliseconds))

            outcome.exitCode shouldBe null
            Duration.between(start, Instant.now()).toSeconds() shouldBeLessThan 30
            pid.exists() shouldBe true
            val descendant = ProcessHandle.of(pid.readText().trim().toLong()).getOrNull()
            descendant?.onExit()?.get()
            (descendant?.isAlive ?: false) shouldBe false
        }
    }

    test("a timeout also stops a process that starts while the others end") {
        sandbox {
            val pid = root.resolve("pid")
            val script = "trap \"sleep 60 & echo \\$! > '$pid'; wait\" TERM; sleep 60 & wait"

            SystemProcessRunner(mapOf(path)).run(Command(shell(script), timeout = 1_000.milliseconds)).exitCode shouldBe
                null

            ProcessHandle.of(pid.readText().trim().toLong()).getOrNull()?.isAlive shouldNotBe true
        }
    }

    test("a timeout kills a process that ignores the request to end") {
        sandbox {
            val pid = root.resolve("pid")
            val script = "trap '' TERM; sleep 60 & echo \$! > '$pid'; wait"

            SystemProcessRunner(mapOf(path)).run(Command(shell(script), timeout = 1_000.milliseconds)).exitCode shouldBe
                null

            ProcessHandle.of(pid.readText().trim().toLong()).getOrNull()?.isAlive shouldNotBe true
        }
    }

    test("a missing program gives the exit code of a shell") {
        val outcome = SystemProcessRunner(mapOf(path)).run(Command(listOf("no-such-program-of-dispatch")))

        outcome.exitCode shouldBe 127
    }

    test("a command does not inherit the secrets of the engine and git does not ask for a password") {
        val secrets =
            listOf("LINEAR_API_KEY", "DISPATCH_WEBHOOK_URL", "DISPATCH_WEBHOOK_SECRET").associateWith {
                "secret"
            }
        val outcome = SystemProcessRunner(secrets + path).run(Command(listOf("env")))

        outcome.output.lines().filter { "secret" in it || it.startsWith("GIT_") } shouldBe
            listOf("GIT_TERMINAL_PROMPT=0")
    }

    test("a command does not inherit the variables that it removes") {
        val runner = SystemProcessRunner(mapOf(path, "A" to "1", "B" to "1", "C" to "1"))
        val command = Command(listOf("env"), mapOf("B" to "2"), removed = setOf("A", "B", "MISSING", ""))

        runner.run(command).output.lines().filter { it.substringBefore('=').length == 1 }.sorted() shouldBe
            listOf("B=2", "C=1")
    }
})
