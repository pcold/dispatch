package dev.pmcb.dispatch.command

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.flatMap
import dev.pmcb.dispatch.observed.ticketId
import dev.pmcb.dispatch.refuse
import dev.pmcb.dispatch.state.Hold

internal fun Engine.setHold(argument: String, isHeld: Boolean) {
    val command = if (isHeld) "hold" else "release"
    val team = settings[Setting.LINEAR_TEAM]
    val ticket = ticketId(argument, team) ?: refuse("not a $team ticket: '$argument'")
    val failure = "$ticket: could not $command"
    val pulls = observe(ticket).pull.orRefuse(failure)?.allOfBranch.orEmpty()
    val isLinearKnown = settings[Setting.LINEAR_API_KEY] != null
    if (pulls.isEmpty() && !isLinearKnown) refuse("$failure: LINEAR_API_KEY is missing")
    store.read(ticket, pulls).flatMap { state ->
        val isDone = isLinearKnown && state.isHeld == isHeld && state.damaged.isEmpty()
        if (isDone) Answer.Known(state) else store.write(ticket, pulls, listOf(Hold(head = null, isHeld = isHeld)))
    }.orRefuse(failure)
    log("$ticket: $command")
}

internal fun <T> Answer<T>.orRefuse(failure: String): T =
    when (this) {
        is Answer.Known -> value
        is Answer.Missing -> refuse("$failure: $reason")
    }
