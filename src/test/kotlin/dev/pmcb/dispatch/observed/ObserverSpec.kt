package dev.pmcb.dispatch.observed

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.StateType
import dev.pmcb.dispatch.git.BRANCH
import dev.pmcb.dispatch.git.GitSandbox
import dev.pmcb.dispatch.git.Worktree
import dev.pmcb.dispatch.git.gitSandbox
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.json
import dev.pmcb.dispatch.github.known
import dev.pmcb.dispatch.github.missing
import dev.pmcb.dispatch.github.page
import dev.pmcb.dispatch.observed.TicketStatus.Plain
import dev.pmcb.dispatch.process.Command
import dev.pmcb.dispatch.process.Outcome
import dev.pmcb.dispatch.process.ProcessRunner
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createParentDirectories
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

private class Tick(val git: GitSandbox) {
    val home: Path = git.root.resolve("d")
    val issue = LinearIssue(StateType.UNSTARTED, listOf("dispatch"), "dispatch", listOf("ABC-2"))
    var pulls = emptyMap<String, String>()
    var gitHubWorks = true
    var recorded: Answer<RecordedState> =
        Answer.Known(RecordedState(attempts = 1, reportedHead = HEAD, isReportChecked = true))
    var onIssue = emptyMap<String, Answer<RecordedState>>().withDefault { Answer.Known(RecordedState()) }
    private val processes = processesIn(git.root.resolve("proc"))
    private val runner =
        object : ProcessRunner {
            override fun run(command: Command): Outcome =
                if (command.words.first() == "gh") gitHub(command.words) else git.runner.run(command)
        }
    val sessions get() = SessionRecords(git.settings, processes)

    init {
        git.set(Setting.DISPATCH_HOME, "$home")
        git.set(Setting.GH_REPO, "example-owner/example-repo")
        git.set(Setting.LINEAR_TEAM, "ABC")
        write("ABC-1", "${git.ticket.text}Blocked by: 2")
    }

    fun write(ticket: String, text: String) = fileOf(ticket).writeText(text)

    fun fileOf(ticket: String): Path = home.resolve("tickets/$ticket.md").createParentDirectories()

    fun observe(vararg tickets: String = arrayOf("ABC-1")): Observed =
        Observer(
            runner,
            git.settings,
            sessions,
            issueOf = { if (it == "ABC-1") Answer.Known(issue) else Answer.Missing("no key") },
            recordedOf = { ticket, pull -> if (pull == null) onIssue.getValue(ticket) else recorded },
        ).observe(tickets.toList(), now)

    fun ticket(id: String = "ABC-1"): ObservedTicket = observe(id).tickets.getValue(id)

    private fun gitHub(words: List<String>): Outcome {
        if (!gitHubWorks) return Outcome(1, errors = "HTTP 502\n")
        if (words[1] == "api") return Outcome(0, page("state" to json(pulls.values.first())))
        val branch = words[words.indexOf("--head") + 1]
        val listed =
            pulls[branch]?.let { state ->
                """{"number":7,"title":"x","state":"$state","headRefName":"$branch","baseRefName":"main",""" +
                    """"headRefOid":"$HEAD","isDraft":false,"isCrossRepository":false}"""
            }
        return Outcome(0, "[${listed.orEmpty()}]")
    }
}

private fun tick(test: Tick.() -> Unit) = gitSandbox { Tick(this).test() }

class ObserverSpec : FunSpec({
    test("a tick observes every part of a ticket") {
        tick {
            git.prepare()
            pulls = mapOf(BRANCH to "OPEN")
            sessions.save(record())

            val observed = observe()
            val ticket = observed.tickets.getValue("ABC-1")

            observed.at shouldBe now
            ticket.text.known() shouldBe
                TicketText("${git.ticket.text}Blocked by: 2", listOf(Blocker("2", "ABC-2")))
            ticket.issue.known() shouldBe issue
            ticket.pull.known()?.number shouldBe 7
            ticket.pull.known()?.content?.head shouldBe HEAD
            ticket.checkout.known().worktree.shouldBeInstanceOf<Worktree.Created>()
            ticket.recorded shouldBe recorded
            ticket.session.known() shouldBe ObservedSession(record(), isRunning = true)
            ticket.status.known() shouldBe TicketStatus.Running(record())
        }
    }

    test("a ticket that never started has no pull request and no state and no session") {
        tick {
            recorded = Answer.Missing("nobody asks")

            val ticket = ticket()

            ticket.pull.known() shouldBe null
            ticket.recorded.known() shouldBe RecordedState()
            ticket.session.known() shouldBe null
            ticket.status.known() shouldBe Plain.QUEUED
        }
    }

    test("state without a pull request comes from the issue of the ticket") {
        tick {
            onIssue = mapOf("ABC-1" to Answer.Known(RecordedState(parked = "size-limit", isHeld = true)))

            ticket().recorded.known().isHeld shouldBe true
            ticket().status.known() shouldBe TicketStatus.Parked("size-limit")
        }
    }

    test("a record from an earlier boot makes the ticket wait once its end is decided") {
        tick {
            val earlier = record(boot = "boot-1")
            sessions.save(earlier)
            ticket().status.known() shouldBe TicketStatus.Running(earlier)

            sessions.save(earlier.copy(isDecided = true))
            ticket().status.known() shouldBe Plain.WAITING
            observe().sessions.known().ownSlots shouldBe 0
        }
    }

    test("a merged pull request is found by the branch name of the text once the branch is gone") {
        tick {
            pulls = mapOf(BRANCH to "MERGED")

            ticket().status.known() shouldBe Plain.REMOVED
        }
    }

    test("a pull request is found by the branch of the worktree after the title changed") {
        tick {
            git.prepare()
            write("ABC-1", "Another title")
            pulls = mapOf(BRANCH to "OPEN")

            ticket().status.known() shouldBe Plain.IN_REVIEW
        }
    }

    test("a missing and an empty ticket file make the ticket stuck") {
        tick {
            write("ABC-3", "")

            observe("ABC-2", "ABC-3").tickets.values.map { it.status.known() }.toSet() shouldBe
                setOf(TicketStatus.Stuck("no ticket file"))
        }
    }

    test("invalid bytes in a ticket file do not hide its blockers") {
        tick {
            fileOf("ABC-1").writeBytes("bad byte ".toByteArray() + -1 + "\nBlocked by: 2, ABC-12".toByteArray() + -1)

            ticket().text.known()?.blockers?.map { it.ticket }.orEmpty().shouldContainExactly("ABC-2", null)
        }
    }

    test("a ticket file that cannot be read keeps the text and the status unknown") {
        tick {
            fileOf("ABC-2").createDirectories()

            val ticket = ticket("ABC-2")

            ticket.text.missing() shouldContain "ABC-2.md"
            ticket.status.missing() shouldContain "ABC-2.md"
        }
    }

    test("GitHub without an answer keeps the pull request and its state unknown") {
        tick {
            gitHubWorks = false

            val ticket = ticket()

            listOf(ticket.pull, ticket.recorded, ticket.status).forEach { it.missing() shouldBe "HTTP 502" }
            ticket.issue.known() shouldBe issue
            ticket.checkout.known().worktree shouldBe Worktree.Missing(null)
        }
    }

    test("git without an answer keeps the worktree unknown") {
        tick {
            git.disconnect()

            val ticket = ticket()

            listOf(ticket.checkout, ticket.pull, ticket.status).forEach { it.missing() shouldContain "origin" }
            ticket.text.known()?.blockers?.size shouldBe 1
        }
    }

    test("state on the pull request and an issue without an answer stay unknown") {
        tick {
            pulls = mapOf(BRANCH to "OPEN")
            recorded = Answer.Missing("unreadable state")
            write("ABC-3", "Other")

            ticket().recorded.missing() shouldBe "unreadable state"
            ticket().status.missing() shouldBe "unreadable state"
            ticket("ABC-3").issue.missing() shouldBe "no key"
        }
    }

    test("running and unknown sessions take slots and ended ones do not") {
        tick {
            val slots = git.root.resolve("slots")
            git.set(Setting.SLOT_DIR, "$slots")
            sessions.save(record())
            sessions.save(record("ABC-2", pid = 41).copy(isDecided = true))
            home.resolve("sessions/ABC-3.json").writeText("")
            SessionFolders(git.root).engine("other").save(record("XYZ-1"))

            val observed = observe("ABC-3")

            observed.sessions.known().ownSlots shouldBe 2
            observed.sessions.known().machineSlots shouldBe 3
            observed.tickets.getValue("ABC-3").session.missing() shouldContain "ABC-3.json"
        }
    }

    test("session records without an answer keep every session and the slots unknown") {
        tick {
            home.resolve("sessions").writeText("")

            observe().sessions.missing() shouldContain "sessions"
            ticket().session.missing() shouldContain "sessions"
            ticket().status.missing() shouldContain "sessions"
        }
    }
})
