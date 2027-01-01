package dev.pmcb.dispatch.process

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeEmpty
import java.io.File
import java.util.UUID
import kotlin.io.path.createParentDirectories
import kotlin.io.path.writeText
import kotlin.jvm.optionals.getOrNull
import kotlin.time.Duration.Companion.seconds

class ProcessesSpec : FunSpec({
    val fields = (4..52).joinToString(" ")

    fun proc(vararg files: Pair<String, String>): Processes {
        val folder = tempdir().toPath()
        files.forEach { (name, text) -> folder.resolve(name).createParentDirectories().writeText(text) }
        return Processes(folder.toFile())
    }

    fun linux(vararg files: Pair<String, String>) = proc("sys/kernel/random/boot_id" to "boot-1\n", *files)

    test("this computer gives the same boot id and the same start of a process each time") {
        val own = ProcessHandle.current().pid()

        Processes().bootId().orEmpty().shouldNotBeEmpty()
        Processes().bootId() shouldBe Processes().bootId()
        Processes().startOf(own).orEmpty().shouldNotBeEmpty()
        Processes().startOf(own) shouldBe Processes().startOf(own)
    }

    test("a computer without a proc folder uses the start of its first process as the boot id") {
        val processes = Processes(File("/does/not/exist"))
        val first = ProcessHandle.of(1).flatMap { it.info().startInstant() }

        processes.bootId() shouldBe first.map { "$it" }.orElse(null)
        processes.startOf(ProcessHandle.current().pid()) shouldBe
            "${ProcessHandle.current().info().startInstant().get()}"
    }

    test("Linux gives the boot id and the start of a process in clock ticks") {
        val processes = linux("42/stat" to "42 (a) S 1) S $fields\n")

        processes.bootId() shouldBe "boot-1"
        processes.startOf(42) shouldBe "22"
    }

    test("a session is found by its id after the option -p") {
        val runner = SystemProcessRunner(mapOf("PATH" to System.getenv("PATH")))

        fun start(vararg arguments: String): Long {
            val script = "sh -c 'sleep 60; :' ${arguments.joinToString(" ")} > /dev/null 2>&1 & echo \$!"
            return runner.run(Command(listOf("sh", "-c", script))).output.trim().toLong()
        }

        val id = "${UUID.randomUUID()}"
        val sessions = listOf(start("claude", "-p", "--resume", id), start("claude", "-p", "--session-id", id, "--x"))
        val others =
            listOf(
                start("claude", "--resume", id),
                start("claude", id, "-p"),
                start("claude", "-p", "--resume", "${id}0"),
                start("claude", "-p", "--resume", "${UUID.randomUUID()}"),
                start("claude", "-p", "''"),
            )
        try {
            eventually(20.seconds) { Processes().ofSession(id) shouldContainExactlyInAnyOrder sessions }
            Processes().ofSession("${UUID.randomUUID()}").shouldBeEmpty()
            Processes().ofSession("").shouldBeEmpty()
        } finally {
            (sessions + others).mapNotNull { ProcessHandle.of(it).getOrNull() }.forEach { process ->
                process.descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
            }
        }
    }

    test("the time awake is that of the clock which stops while the computer sleeps") {
        val script = "print clock_gettime(\$^O eq \"darwin\" ? 8 : 1)"
        val command = Command(listOf("perl", "-MTime::HiRes=clock_gettime", "-e", script))
        val start = timeAwake()
        val stated = SystemProcessRunner(mapOf("PATH" to System.getenv("PATH"))).run(command).output.toDouble().seconds

        stated shouldBeGreaterThanOrEqualTo start - 1.seconds
        stated shouldBeLessThanOrEqualTo timeAwake() + 1.seconds
    }

    test("a process that is gone or a zombie has no start") {
        val processes = linux("42/stat" to "42 (sh) Z $fields\n", "43/stat" to "43 (sh) X $fields\n")

        listOf<Long>(41, 42, 43).forEach { processes.startOf(it).shouldBeNull() }
        Processes(File("/does/not/exist")).startOf(Long.MAX_VALUE).shouldBeNull()
    }
})
