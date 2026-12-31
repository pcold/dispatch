package dev.pmcb.dispatch

import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.getPosixFilePermissions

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

            origin.runner.run(Command(listOf(launcher, "$root/machine.sh", "status"))) shouldBe
                Outcome(1, errors = "dispatch: not ported yet: status\n")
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
