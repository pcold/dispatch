package dev.pmcb.dispatch

import dev.pmcb.dispatch.github.answering
import dev.pmcb.dispatch.github.finding
import dev.pmcb.dispatch.github.history
import dev.pmcb.dispatch.github.reviewed
import dev.pmcb.dispatch.http.HttpAnswer
import dev.pmcb.dispatch.queue.RuleTickets
import dev.pmcb.dispatch.queue.TicketQueue
import dev.pmcb.dispatch.queue.engineSettings
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.io.path.createTempDirectory
import kotlin.time.Duration.Companion.seconds

private const val NOT_MOVED = "could not move it to In Progress in Linear"
private const val STATES = """{"states":{"nodes":[{"id":"a","name":"b","position":1}]}}"""
private const val CAN_MOVE = """{"data":{"issue":{"state":{"type":"triage"},"team":$STATES}}}"""

private class LinearTest(key: String? = "lin_secret") {
    val server = FakeLinear()
    val log = mutableListOf<String>()
    val linear = Linear(server, key?.let(::Secret), log::add)

    fun issue(ticket: String, type: String) {
        server.issues[ticket] = type
    }

    fun pull() {
        val home = createTempDirectory("dispatch-test")
        val settings = engineSettings(home, Setting.PULL_LABEL to "ready")
        TicketQueue(linear, answering("[]").reader(), settings, log::add).pull()
        home.toFile().deleteRecursively()
    }

    fun fileRule() {
        val home = createTempDirectory("dispatch-test")
        val pulls = listOf(1, 2).map { reviewed(it, listOf(finding(it, "naming"))) }
        val gitHub = answering(history(*pulls.toTypedArray())).reader()
        RuleTickets(linear, gitHub, engineSettings(home), log::add).fileAndListWaiting()
        home.toFile().deleteRecursively()
    }

    fun answers(body: String, status: Int = 200) {
        server.fixedAnswers += HttpAnswer(status, body)
    }
}

private fun linearTest(key: String? = "lin_secret", test: LinearTest.() -> Unit) = LinearTest(key).test()

class LinearSpec : FunSpec({
    listOf("triage", "backlog", "unstarted").forEach { type ->
        test("an issue of the type $type moves to the first started state") {
            linearTest {
                issue("ABC-1", type)

                linear.moveToInProgress("ABC-1")

                server.moves shouldBe listOf("ABC-1" to "progress-uuid")
                log shouldBe listOf("ABC-1: moved to In Progress in Linear")
            }
        }
    }

    listOf("started", "completed", "canceled", "duplicate", "paused").forEach { type ->
        test("an issue of the type $type does not move and nothing is logged") {
            linearTest {
                issue("ABC-1", type)

                linear.moveToInProgress("ABC-1")

                server.posts.size shouldBe 1
                server.moves.shouldBeEmpty()
                log.shouldBeEmpty()
            }
        }
    }

    listOf(-1.5 to 0.0, 0.25 to 0.5, 2.0 to 1000.0).forEach { (lower, higher) ->
        test("the started state at $lower comes before the one at $higher and its name is logged") {
            linearTest {
                issue("ABC-1", "backlog")
                server.states = listOf(TeamState("b", "Review", higher), TeamState("a", "Doing it", lower))

                linear.moveToInProgress("ABC-1")

                server.moves shouldBe listOf("ABC-1" to "a")
                log shouldBe listOf("ABC-1: moved to Doing it in Linear")
            }
        }
    }

    test("an issue of a team without a started state does not move") {
        linearTest {
            issue("ABC-1", "backlog")
            server.states = emptyList()

            linear.moveToInProgress("ABC-1")

            server.posts.size shouldBe 1
            log shouldBe listOf("ABC-1: $NOT_MOVED: its team has no started state")
        }
    }

    test("a move of an issue that Linear does not know is only logged with the reason") {
        linearTest {
            linear.moveToInProgress("ABC-9")

            server.posts.size shouldBe 1
            log shouldBe listOf("ABC-9: $NOT_MOVED: Entity not found: Issue")
        }
    }

    test("a move that Linear refuses with HTTP 200 is only logged with the reason") {
        linearTest {
            issue("ABC-1", "unstarted")
            server.moveError = "Invalid scope: write required"

            linear.moveToInProgress("ABC-1")

            server.moves.shouldBeEmpty()
            log shouldBe listOf("ABC-1: $NOT_MOVED: Invalid scope: write required")
        }
    }

    test("a move that Linear refuses with another status is only logged with the reason") {
        linearTest {
            answers(CAN_MOVE)
            answers("""{"errors":[{"message":"Invalid scope: write required"}],"data":null}""", status = 400)

            linear.moveToInProgress("ABC-1")

            log shouldBe
                listOf("Linear refused a request with HTTP 400: Invalid scope: write required", "ABC-1: $NOT_MOVED")
        }
    }

    listOf("""{"data":{"issueUpdate":{"success":false}}}""", """{"data":{"issueUpdate":{}}}""").forEach { answer ->
        test("the answer $answer to a move means that the issue did not move") {
            linearTest {
                answers(CAN_MOVE)
                answers(answer)

                linear.moveToInProgress("ABC-1")

                log shouldBe listOf("ABC-1: $NOT_MOVED")
            }
        }
    }

    test("a move is only logged as failed while Linear is down or cannot be reached") {
        linearTest {
            answers("<html>down</html>", status = 500)
            linear.moveToInProgress("ABC-1")
            server.disconnected = IOException("no answer in 10s")
            linear.moveToInProgress("ABC-2")

            server.moves.shouldBeEmpty()
            log shouldBe
                listOf(
                    "Linear refused a request with HTTP 500",
                    "ABC-1: $NOT_MOVED",
                    "could not ask Linear: no answer in 10s",
                    "ABC-2: $NOT_MOVED",
                )
        }
    }

    test("without a key nothing asks Linear or logs anything") {
        linearTest(key = null) {
            issue("ABC-1", "unstarted")

            linear.moveToInProgress("ABC-1")
            linear.stateOf("ABC-1") shouldBe LinearAnswer.Missing(null)

            server.posts.shouldBeEmpty()
            log.shouldBeEmpty()
        }
    }

    listOf(
        "triage" to StateType.TRIAGE,
        "backlog" to StateType.BACKLOG,
        "unstarted" to StateType.UNSTARTED,
        "started" to StateType.STARTED,
        "completed" to StateType.COMPLETED,
        "canceled" to StateType.CANCELED,
        "duplicate" to StateType.DUPLICATE,
        "paused" to StateType.OTHER,
        "Completed" to StateType.OTHER,
    ).forEach { (type, expected) ->
        test("the state type $type is read as $expected") {
            linearTest {
                issue("ABC-1", type)

                linear.stateOf("ABC-1") shouldBe LinearAnswer.Received(expected)
            }
        }
    }

    test("an issue that Linear does not know has no state but a reason") {
        linearTest {
            linear.stateOf("ABC-9") shouldBe LinearAnswer.Missing("Entity not found: Issue")
            log.shouldBeEmpty()
        }
    }

    listOf(
        "",
        "<html>",
        "[]",
        "null",
        "{}",
        """{"data":null}""",
        """{"data":{"issue":null}}""",
        """{"data":{"issue":{}}}""",
        """{"data":{"issue":{"state":null}}}""",
        """{"data":{"issue":{"state":{"type":null}}}}""",
        """{"data":null,"errors":[]}""",
        """{"data":null,"errors":{}}""",
        """{"data":null,"errors":["text"]}""",
        """{"data":null,"errors":[{}]}""",
        """{"data":null,"errors":[{"message":null}]}""",
        """{"data":null,"errors":[{"message":""}]}""",
        """{"data":null,"errors":[{"message":{"text":"nested"}}]}""",
    ).forEach { body ->
        test("the answer '$body' has neither a state nor a reason") {
            linearTest {
                answers(body)

                linear.stateOf("ABC-1") shouldBe LinearAnswer.Missing(null)
            }
        }
    }

    test("the first of several errors is the reason") {
        linearTest {
            answers("""{"errors":[{"message":"first","path":["issue"]},{"message":"second"}]}""")

            linear.stateOf("ABC-1") shouldBe LinearAnswer.Missing("first")
        }
    }

    test("a state counts even if the answer has unknown fields and an error") {
        linearTest {
            answers("""{"data":{"issue":{"state":{"type":"started","x":1}}},"errors":[{"message":"m"}],"z":{}}""")

            linear.stateOf("ABC-1") shouldBe LinearAnswer.Received(StateType.STARTED)
        }
    }

    listOf(200, 201, 299).forEach { status ->
        test("an answer with HTTP $status counts") {
            linearTest {
                answers("""{"data":{"issue":{"state":{"type":"completed"}}}}""", status)

                linear.stateOf("ABC-1") shouldBe LinearAnswer.Received(StateType.COMPLETED)
                log.shouldBeEmpty()
            }
        }
    }

    listOf(302, 401, 500).forEach { status ->
        test("an answer with HTTP $status does not count even if it has a state") {
            linearTest {
                answers("""{"data":{"issue":{"state":{"type":"completed"}}}}""", status)

                linear.stateOf("ABC-1") shouldBe LinearAnswer.Missing(null)
                log shouldBe listOf("Linear refused a request with HTTP $status")
            }
        }
    }

    test("a reason with control characters is one line in the log") {
        linearTest {
            answers("""{"errors":[{"message":"a\nb\u001b[31m\u0085c"}]}""", status = 400)

            linear.stateOf("ABC-1")

            log shouldBe listOf("Linear refused a request with HTTP 400: a b [31m c")
        }
    }

    test("a ticket ID with quotes stays a value") {
        linearTest {
            val ticket = "A\"}) { x } \\ \$id"
            issue(ticket, "started")

            linear.stateOf(ticket) shouldBe LinearAnswer.Received(StateType.STARTED)
        }
    }

    test("each request goes to Linear with its variables and every call in the sources is covered") {
        linearTest {
            issue("ABC-1", "unstarted")
            issue("ABC-12", "completed")

            linear.stateOf("ABC-12")
            linear.moveToInProgress("ABC-1")
            linear.comment("ABC-1", "x")
            linear.ownComments("ABC-1")
            server.board += BoardIssue("ABC-2")
            pull()
            fileRule()

            val rule = server.filed.single()
            server.posts.map(server::variablesOf) shouldBe
                listOf(
                    mapOf("id" to "ABC-12"),
                    mapOf("id" to "ABC-1"),
                    mapOf(
                        "id" to "ABC-1",
                        "state" to "progress-uuid",
                    ),
                    mapOf("id" to "ABC-1", "body" to "x"),
                    mapOf("id" to "ABC-1"),
                    mapOf("team" to "ABC", "state" to "Todo", "label" to "ready"),
                    mapOf("id" to "ABC-2"),
                    mapOf("team" to "ABC", "marker" to "dispatch-rule:example-owner/example-repo:"),
                    mapOf(
                        "id" to rule.id,
                        "team" to "team-uuid",
                        "title" to rule.title,
                        "description" to rule.description,
                    ),
                )
            server.posts.forEach {
                "${it.uri}" shouldBe "https://api.linear.app/graphql"
                it.headers shouldBe mapOf("Authorization" to Secret("lin_secret"))
                it.timeout shouldBe 10.seconds
                "$it" shouldNotContain "lin_secret"
            }
            val sources = File("src/main/kotlin").walk().filter { it.isFile }.joinToString("\n") { it.readText() }
            Regex("""(?<!fun <T> )\bask\(""").findAll(sources).count() shouldBe server.posts.size
            Regex("""api\.linear\.app""").findAll(sources).count() shouldBe 1
        }
    }

    test("a new UUID is a random one of version 4") {
        val uuids = List(100) { newUuid() }

        uuids.toSet().size shouldBe 100
        uuids.forEach { UUID.fromString(it).run { version() to variant() } shouldBe (4 to 2) }
        uuids.first() shouldBe uuids.first().lowercase()
    }
})
