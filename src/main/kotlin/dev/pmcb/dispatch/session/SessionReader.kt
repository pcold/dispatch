package dev.pmcb.dispatch.session

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.decide.RoutineFacts
import dev.pmcb.dispatch.decide.SessionReading
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.observed.ObservedSession
import dev.pmcb.dispatch.observed.answerFrom
import dev.pmcb.dispatch.process.Processes
import java.io.File

internal class SessionReader(settings: Settings, private val processes: Processes) {
    private val home = settings[Setting.DISPATCH_HOME]

    fun read(
        session: ObservedSession,
        branchHead: String?,
        reviewStop: String?,
        routine: RoutineFacts,
    ): Answer<SessionReading> {
        val record = session.record
        return answerFrom("the session of ${record.ticket}") {
            val exitCode = textOf("state/${record.ticket}.exit")?.trim()?.toIntOrNull()
            SessionReading(
                session,
                leftovers = processes.ofSession(record.session),
                logSize = File(record.log).length(),
                branchHead,
                exitCode,
                output = record.results(),
                begunSession = record.begunSession(),
                refusedPush = textOf("push-guard/${record.ticket}/refused"),
                reviewStop,
                routine,
            )
        }
    }

    private fun textOf(file: String): String? = home.resolve(file).toFile().takeIf { it.exists() }?.readText()
}
