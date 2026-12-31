package dev.pmcb.dispatch

import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.SystemProcessRunner
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class BashSuiteSpec : FunSpec({
    listOf("java", "Kotlin", "").forEach { implementation ->
        test("the bash suite rejects the implementation '$implementation'") {
            val runner = SystemProcessRunner(mapOf("PATH" to System.getenv("PATH")))
            val suite = Command(listOf("bash", "tests/run.sh", "^none$"), mapOf("DISPATCH_IMPL" to implementation))

            runner.run(suite) shouldBe
                Outcome(1, errors = "tests/run.sh: DISPATCH_IMPL must be bash or kotlin, not '$implementation'\n")
        }
    }
})
