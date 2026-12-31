package dev.pmcb.dispatch.process

import kotlin.io.path.writeText

class FakeProcessRunner(private val programs: Map<String, (List<String>) -> Outcome>) : ProcessRunner {
    val commands = mutableListOf<Command>()

    override fun run(command: Command): Outcome {
        commands += command
        val outcome = programs.getValue(command.words.first())(command.words)
        val file = command.streamTo ?: return outcome
        file.writeText(outcome.output)
        return outcome.copy(output = "")
    }
}
