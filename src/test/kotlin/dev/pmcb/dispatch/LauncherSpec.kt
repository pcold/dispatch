package dev.pmcb.dispatch

import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.getPosixFilePermissions

class LauncherSpec : FunSpec({
    val launcher = checkNotNull(System.getProperty("launcher"))

    test("the launcher installs from a real repository for the owner only") {
        sandbox {
            val origin = TestRepository(root.resolve("origin"))
            origin.write(".dispatch/config.sh", git.publishedConfig)
            origin.commit()
            origin.git("clone", "-q", "${origin.folder}", "$root/repo")

            origin.runner.run(Command(listOf(launcher, "$root/machine.sh", "install"))) shouldBe Outcome(0)

            treeOf(home) shouldBe listOf("events", "logs", "queue.txt", "rules", "state", "tickets")
            PosixFilePermissions.toString(home.getPosixFilePermissions()) shouldBe "rwx------"
            PosixFilePermissions.toString(home.resolve("queue.txt").getPosixFilePermissions()) shouldBe "rw-------"

            origin.runner.run(Command(listOf(launcher, "$root/machine.sh", "status"))) shouldBe
                Outcome(1, errors = "dispatch: not ported yet: status\n")
        }
    }
})
