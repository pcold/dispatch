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
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.createParentDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.jvm.optionals.getOrNull
import kotlin.time.Duration.Companion.seconds

private val system = SystemProcessRunner(mapOf("PATH" to System.getenv("PATH")))

private fun isAlive(pid: Long): Boolean = Processes().startOf(pid) != null

private class RunningJobs(private val folder: Path) : AutoCloseable {
    private val started = mutableListOf<Long>()

    fun start(script: String, vararg words: String): Long =
        system.startDetached(listOf("sh", "-c", script, *words), emptyMap(), folder.resolve("log"))
            .also { started += it }

    fun session(id: String): Long =
        start(
            "sh -c 'sleep 60; :' claude -p --resume $id & wait; :",
            "job", "--session", "$folder/d\u00e9/ABC-1-1", "$folder/ABC-1.exit", """{"session":"$id"}""",
        )

    suspend fun startedIn(file: String): Long =
        eventually(20.seconds) { folder.resolve(file).readText().trim().toLong() }.also { started += it }

    override fun close() =
        started.mapNotNull { ProcessHandle.of(it).getOrNull() }.forEach { process ->
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
        }
}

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
        fun start(vararg arguments: String): Long {
            val script = "sh -c 'sleep 60; :' ${arguments.joinToString(" ")} > /dev/null 2>&1 & echo \$!"
            return system.run(Command(listOf("sh", "-c", script))).output.trim().toLong()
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

    fun commandLine(vararg words: String) = words.joinToString("") { "$it\u0000" }

    test("the job of a session is found by the id in its argument and a session by its option") {
        val job =
            arrayOf("java", "Main", "--session", "/d\u00e9/ABC-1-1", "/x", """{"worktree":"/w","session":"s-1"}""")
        val long = arrayOf("java", "-cp", "a".repeat(200_000), *job.drop(1).toTypedArray())
        val processes =
            linux(
                "40/cmdline" to commandLine("claude", "-p", "", "--session-id", "s-1"),
                "41/cmdline" to commandLine(*long).replace("s-1", "s-2"),
                "42/cmdline" to commandLine(*job),
                "43/cmdline" to commandLine(*job).replace("s-1", "s-10"),
                "44/cmdline" to commandLine("cat", """{"session":"s-3"}""", "--session", "s-3"),
                "45/cmdline" to "",
                "46/stat" to "46 (gone) S $fields\n",
                "self/cmdline" to commandLine(*job),
            )

        processes.jobOf("s-1") shouldBe 42
        processes.jobOf("s-2") shouldBe 41
        processes.ofSession("s-1") shouldBe listOf<Long>(40)
        listOf("s-3", "s-4", "s", "").forEach { processes.jobOf(it).shouldBeNull() }
    }

    test("stopping the job of a session ends its tree and leaves other sessions alone") {
        RunningJobs(tempdir().toPath()).use { jobs ->
            val (own, other) = List(2) { "${UUID.randomUUID()}" }
            val job = jobs.session(own)
            val otherJob = jobs.session(other)
            val sessions =
                eventually(20.seconds) { listOf(own, other).map { Processes().ofSession(it).single() } }
            Processes().jobOf(own) shouldBe job

            Processes().stop(listOf(job)) shouldBe true

            listOf(job, sessions.first()).map(::isAlive) shouldBe listOf(false, false)
            listOf(otherJob, sessions.last()).map(::isAlive) shouldBe listOf(true, true)
            Processes().jobOf(own).shouldBeNull()
            Processes().jobOf(other) shouldBe otherJob
        }
    }

    test("a session that outlives its job is found by its id and stopped") {
        RunningJobs(tempdir().toPath()).use { jobs ->
            val id = "${UUID.randomUUID()}"
            val job = jobs.session(id)
            val session = eventually(20.seconds) { Processes().ofSession(id).single() }
            ProcessHandle.of(job).get().destroyForcibly()
            eventually(20.seconds) { isAlive(job) shouldBe false }

            Processes().ofSession(id) shouldBe listOf(session)
            Processes().stop(listOf(session)) shouldBe true

            isAlive(session) shouldBe false
        }
    }

    test("a process that ignores SIGTERM and a child that it starts later are killed") {
        val folder = tempdir().toPath()
        RunningJobs(folder).use { jobs ->
            val late = "late() { trap '' TERM; sleep 60 & echo \$! > '$folder/late'; wait; }"
            val root = jobs.start("$late; trap late TERM; echo \$\$ > '$folder/root'; while :; do sleep 0.1; done")
            jobs.startedIn("root") shouldBe root

            Processes().stop(listOf(root)) shouldBe true

            listOf(root, jobs.startedIn("late")).map(::isAlive) shouldBe listOf(false, false)
        }
    }

    test("a child that a process starts after SIGTERM is killed even if the process ends before SIGKILL") {
        val folder = tempdir().toPath()
        RunningJobs(folder).use { jobs ->
            val late = "late() { (trap '' TERM; exec sleep 60) & echo \$! > '$folder/late'; sleep 1; exit; }"
            val root = jobs.start("$late; trap late TERM; echo \$\$ > '$folder/root'; while :; do sleep 0.1; done")
            jobs.startedIn("root") shouldBe root

            Processes().stop(listOf(root)) shouldBe true

            listOf(root, jobs.startedIn("late")).map(::isAlive) shouldBe listOf(false, false)
        }
    }

    test("a stop fails if a process is still alive after SIGKILL") {
        RunningJobs(tempdir().toPath()).use { jobs ->
            val process = ProcessHandle.of(jobs.start("sleep 60; :")).get()

            endWithDescendants(isAlive = { true }) { listOf(process) } shouldBe false
        }
    }

    test("no process, one that is gone and a zombie need no stop") {
        val folder = tempdir().toPath()
        RunningJobs(folder).use { jobs ->
            val parent = jobs.start("sleep 0.5 & echo \$! > '$folder/zombie'; exec sleep 60")
            val zombie = jobs.startedIn("zombie")

            Processes().stop(emptyList()) shouldBe true
            Processes().stop(listOf(Long.MAX_VALUE)) shouldBe true
            Processes().stop(listOf(zombie)) shouldBe true
            listOf(zombie, parent).map { ProcessHandle.of(it).isPresent } shouldBe listOf(true, true)
        }
    }

    test("the time awake is that of the clock which stops while the computer sleeps") {
        val script = "print clock_gettime(\$^O eq \"darwin\" ? 8 : 1)"
        val command = Command(listOf("perl", "-MTime::HiRes=clock_gettime", "-e", script))
        val start = timeAwake()
        val stated = system.run(command).output.toDouble().seconds

        stated shouldBeGreaterThanOrEqualTo start - 1.seconds
        stated shouldBeLessThanOrEqualTo timeAwake() + 1.seconds
    }

    test("a process that is gone or a zombie has no start") {
        val processes = linux("42/stat" to "42 (sh) Z $fields\n", "43/stat" to "43 (sh) X $fields\n")

        listOf<Long>(41, 42, 43).forEach { processes.startOf(it).shouldBeNull() }
        Processes(File("/does/not/exist")).startOf(Long.MAX_VALUE).shouldBeNull()
    }
})
