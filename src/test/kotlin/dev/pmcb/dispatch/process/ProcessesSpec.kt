package dev.pmcb.dispatch.process

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeEmpty
import java.io.File
import kotlin.io.path.createParentDirectories
import kotlin.io.path.writeText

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

    test("a process that is gone or a zombie has no start") {
        val processes = linux("42/stat" to "42 (sh) Z $fields\n", "43/stat" to "43 (sh) X $fields\n")

        listOf<Long>(41, 42, 43).forEach { processes.startOf(it).shouldBeNull() }
        Processes(File("/does/not/exist")).startOf(Long.MAX_VALUE).shouldBeNull()
    }
})
