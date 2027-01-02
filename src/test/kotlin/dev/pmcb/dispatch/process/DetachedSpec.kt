package dev.pmcb.dispatch.process

import dev.pmcb.dispatch.Sandbox
import dev.pmcb.dispatch.sandbox
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.jvm.optionals.getOrNull
import kotlin.time.Duration.Companion.seconds

private val system = SystemProcessRunner(mapOf("PATH" to System.getenv("PATH")))

fun main(arguments: Array<String>) {
    println(system.startDetached(arguments.drop(1), emptyMap(), Path.of(arguments.first())))
}

private fun Sandbox.log(): String = root.resolve("log").let { if (it.exists()) it.readText() else "" }

private fun soon(check: () -> Unit) = runBlocking { eventually(20.seconds) { check() } }

private fun isAlive(pid: Long): Boolean = ProcessHandle.of(pid).getOrNull()?.isAlive ?: false

class DetachedSpec : FunSpec({
    test("a detached process is still running after its caller and the group of its caller are gone") {
        sandbox {
            val java = "${System.getProperty("java.home")}/bin/java"
            val main = "${DetachedSpec::class.java.packageName}.DetachedSpecKt"
            val caller = listOf(java, "-cp", System.getProperty("java.class.path"), main)
            val script = "echo started; until [ -e '$root/go' ]; do sleep 0.05; done; echo finished"

            val pid = system.run(Command(caller + listOf("$root/log", "sh", "-c", script))).output.trim().toLong()

            try {
                soon { log() shouldBe "started\n" }
                isAlive(pid) shouldBe true
                system.run(Command(listOf("ps", "-o", "pgid=", "-p", "$pid"))).output.trim() shouldBe "$pid"
                system.run(Command(listOf("kill", "-HUP", "$pid"))) shouldBe Outcome(0)
                root.resolve("go").writeText("")
                soon { log() shouldBe "started\nfinished\n" }
            } finally {
                ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
            }
        }
    }

    test("a detached process gets its arguments and variables and an empty input and adds to the log") {
        sandbox {
            root.resolve("log").writeText("before\n")
            val script = "cat; printf '%s|' \"\$A\" \"\$@\"; echo; echo error >&2"
            val words = listOf("sh", "-c", script, "sh", "a b", "", "\$HOME'\"*")

            system.startDetached(words, mapOf("A" to "1"), root.resolve("log"))

            soon { log() shouldBe "before\n1|a b||\$HOME'\"*|\nerror\n" }
        }
    }

    test("a program that does not exist ends at once and the log says why") {
        sandbox {
            val pid = system.startDetached(listOf("no-such-program-of-dispatch"), emptyMap(), root.resolve("log"))

            soon { isAlive(pid) shouldBe false }
            log() shouldContain "no-such-program-of-dispatch"
        }
    }

    test("nothing starts without the log") {
        sandbox {
            val started = root.resolve("started")

            shouldThrow<IOException> {
                system.startDetached(listOf("touch", "$started"), emptyMap(), root.resolve("missing/log"))
            }.message shouldContain "missing/log"

            started.exists() shouldBe false
        }
    }
})
