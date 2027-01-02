package dev.pmcb.dispatch

import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.SystemProcessRunner
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createParentDirectories
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.isExecutable
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText

class LauncherSpec : FunSpec({
    val launcher = checkNotNull(System.getProperty("launcher"))
    val installed = listOf("events", "logs", "queue.txt", "rules", "state", "tickets")

    test("the launcher installs from a real repository for the owner only") {
        sandbox {
            val origin = TestRepository(root.resolve("origin"))
            origin.write(".dispatch/config.sh", git.publishedConfig)
            origin.commit()
            origin.git("clone", "-q", "${origin.folder}", "$root/repo")

            origin.runner.run(Command(listOf(launcher, "$root/machine.sh", "install"))) shouldBe Outcome(0)

            treeOf(home) shouldBe installed
            PosixFilePermissions.toString(home.getPosixFilePermissions()) shouldBe "rwx------"
            PosixFilePermissions.toString(home.resolve("queue.txt").getPosixFilePermissions()) shouldBe "rw-------"

            origin.runner.run(Command(listOf(launcher, "$root/machine.sh", "once"))) shouldBe
                Outcome(1, errors = "dispatch: not ported yet: once\n")
        }
    }

    test("the program that runs a local review is installed with the launcher") {
        Path.of(launcher).parent.resolveSibling("local-review.mjs").readText() shouldBe
            Path.of("local-review.mjs").readText()
    }

    test("build-lock.sh of the installation runs a command and stops it when its job has ended") {
        sandbox {
            val lock = Path.of(launcher).parent.resolveSibling("build-lock.sh")
            val path = "PATH" to System.getenv("PATH")
            val job = Command(listOf("sh", "-c", "echo \$\$"))
            val ended = SystemProcessRunner(mapOf(path)).run(job).output.trim()
            val build = Command(listOf("$lock", "sh", "-c", "echo built; exit 3"), mapOf("BUILD_LOCK" to "$root/lock"))

            SystemProcessRunner(mapOf(path)).run(build) shouldBe Outcome(3, "built\n")
            SystemProcessRunner(mapOf(path, "DISPATCH_JOB_PID" to ended)).run(build).output shouldBe ""
            Path.of(launcher).parent.resolveSibling("kill-tree.sh").isExecutable() shouldBe true
        }
    }

    test("a git hook of the clone does not get the secrets") {
        sandbox {
            val origin = TestRepository(root.resolve("origin"))
            origin.write(".dispatch/config.sh", git.publishedConfig)
            origin.commit()
            origin.git("clone", "-q", "${origin.folder}", "$root/repo")
            val hook = root.resolve("repo/.git/hooks/reference-transaction").createParentDirectories()
            hook.writeText("#!/bin/sh\nenv >> '$root/hook-env'\n")
            hook.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
            origin.commit()
            val secrets = listOf("LINEAR_API_KEY", "DISPATCH_WEBHOOK_URL", "DISPATCH_WEBHOOK_SECRET")
            val install = Command(listOf(launcher, "$machineFile", "install"), secrets.associateWith { "hidden-value" })

            origin.runner.run(install) shouldBe Outcome(0)

            val environment = root.resolve("hook-env").readText()
            environment shouldContain "PATH="
            (secrets + "hidden-value").forEach { environment shouldNotContain it }
        }
    }

    listOf(emptyMap(), mapOf("LC_ALL" to "C"), mapOf("LC_ALL" to "POSIX", "LANG" to "C.UTF-8")).forEach { locale ->
        test("the launcher reads and prints UTF-8 file names with the locale $locale") {
            sandbox {
                val origin = TestRepository(root.resolve("origin é"))
                origin.write(".dispatch/config.sh", git.publishedConfig)
                origin.commit()
                origin.git("clone", "-q", "${origin.folder}", "$root/repo é")
                machine("REPO_DIR='$root/repo é'", "DISPATCH_HOME='$root/home é'")

                origin.runner.run(Command(listOf(launcher, "$root/machine.sh", "install"), locale)) shouldBe Outcome(0)

                treeOf(root.resolve("home é")) shouldBe installed
                origin.runner.run(Command(listOf(launcher, "$root/é.sh", "install"), locale)) shouldBe
                    Outcome(1, errors = "dispatch: cannot read the machine file: $root/é.sh\n")
            }
        }
    }
})
