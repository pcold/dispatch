package dev.pmcb.dispatch.session

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.Settings
import dev.pmcb.dispatch.decide.BaseMerge
import dev.pmcb.dispatch.decide.RoutineFacts
import dev.pmcb.dispatch.decide.SessionReading
import dev.pmcb.dispatch.decide.TicketPulls
import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.HEAD
import dev.pmcb.dispatch.github.known
import dev.pmcb.dispatch.github.missing
import dev.pmcb.dispatch.observed.LIVING
import dev.pmcb.dispatch.observed.ObservedSession
import dev.pmcb.dispatch.observed.SessionRecord
import dev.pmcb.dispatch.observed.processesIn
import dev.pmcb.dispatch.observed.record
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createParentDirectories
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

private const val READY = "DISPATCH_RESULT: ready 7 $HEAD"
private const val LOST = "No conversation found with session ID: s-1\n"
private val facts =
    RoutineFacts(
        Answer.Known(TicketPulls(null, emptyList())),
        Answer.Known(BaseMerge(emptyList(), emptyList())),
    )

private fun resultOf(text: String) = """{"type":"result","subtype":"success","result":"$text"}"""

private class ReaderSandbox(private val root: Path) {
    val last: SessionRecord = record(pid = 41).copy(log = "$root/d/logs/ABC-1-2.jsonl")

    fun path(file: String): Path = root.resolve("d/$file").createParentDirectories()

    fun write(file: String, text: String) = path(file).writeText(text)

    fun log(text: String) = write("logs/ABC-1-2.jsonl", text)

    fun process(pid: Long, vararg words: String) =
        root.resolve("proc/$pid/cmdline").createParentDirectories().writeText(words.joinToString("") { "$it\u0000" })

    fun answer(record: SessionRecord = last, isRunning: Boolean = false): Answer<SessionReading> =
        SessionReader(Settings(mapOf(Setting.DISPATCH_HOME to "$root/d")), processesIn(root.resolve("proc")))
            .read(ObservedSession(record, isRunning = isRunning), branchHead = HEAD, reviewStop = "stop", facts)

    fun read(record: SessionRecord = last, isRunning: Boolean = false): SessionReading =
        answer(record, isRunning = isRunning).known()
}

class SessionReaderSpec : FunSpec({
    fun reader(test: ReaderSandbox.() -> Unit) = ReaderSandbox(tempdir().toPath().toRealPath()).test()

    test("a running session has the size of its log and no exit code") {
        reader {
            log("{}\né\n")
            process(LIVING, "claude", "-p", "--resume", "s-1")

            read(last.copy(pid = LIVING), isRunning = true) shouldBe
                SessionReading(
                    ObservedSession(last.copy(pid = LIVING), isRunning = true),
                    leftovers = listOf(LIVING),
                    logSize = 6,
                    branchHead = HEAD,
                    exitCode = null,
                    output = "",
                    begunSession = null,
                    refusedPush = null,
                    reviewStop = "stop",
                    facts,
                )
        }
    }

    test("a finished session has its exit code, its result and the session that began") {
        reader {
            log("""{"type":"system","subtype":"init","session_id":"s-2"}""" + "\n${resultOf(READY)}\n")
            write("state/ABC-1.exit", "143\n")
            write("state/ABC-11.exit", "1\n")

            read().run { listOf(exitCode, output, begunSession) } shouldBe listOf(143, READY, "s-2")
        }
    }

    test("a session that is gone without an exit file has no exit code and keeps its result") {
        reader {
            log(resultOf(READY))

            read().run { listOf(session.isRunning, leftovers, exitCode, output) } shouldBe
                listOf(false, emptyList<Long>(), null, READY)
        }
    }

    test("a session without any file has no output and did not begin") {
        reader {
            read().run { listOf(logSize, exitCode, output, begunSession, refusedPush) } shouldBe
                listOf(0L, null, "", null, null)
        }
    }

    test("an exit file without a number gives no exit code") {
        listOf("", "\n", "x\n", "1 2\n", "99999999999\n").forEach { text ->
            withClue(text) {
                reader {
                    write("state/ABC-1.exit", text)
                    read().exitCode shouldBe null
                }
            }
        }
    }

    test("an exit code is read with or without spaces around it") {
        mapOf("0" to 0, "0\n" to 0, " 98 \n" to 98).forEach { (text, code) ->
            reader {
                write("state/ABC-1.exit", text)
                read().exitCode shouldBe code
            }
        }
    }

    test("a file that cannot be read gives no answer") {
        listOf("state/ABC-1.exit", "logs/ABC-1-2.jsonl", "push-guard/ABC-1/refused").forEach { file ->
            reader {
                path(file).createDirectories()
                answer().missing() shouldContain "the session of ABC-1"
            }
        }
    }

    test("only the text of a result event is output") {
        val logs =
            mapOf(
                "empty" to "",
                "no JSON" to "\n$READY\n",
                "cut" to resultOf(READY).dropLast(1),
                "no object" to "[${resultOf(READY)}]\n\"$READY\"\nnull\n7",
                "nested" to """{"type":"user","message":${resultOf(READY)}}""",
                "another type" to """{"type":"assistant","result":"$READY"}""",
                "no type" to """{"result":"$READY"}""",
                "no result" to """{"type":"result","subtype":"error_max_turns"}""",
                "null" to """{"type":"result","result":null}""",
                "empty result" to resultOf(""),
            )
        logs.forEach { (case, text) ->
            withClue(case) {
                reader {
                    log(text)
                    read().output shouldBe ""
                }
            }
        }
    }

    test("the output has every line of each result event in their order") {
        reader {
            val damaged = byteArrayOf(0xC3.toByte(), 0x28, 0x0A)
            val events = "${resultOf("Done é.\\n  DISPATCH_RESULT: stuck a")}\n{\n${resultOf(READY)}"
            path("logs/ABC-1-2.jsonl").writeBytes(damaged + events.toByteArray())

            read().output shouldBe "Done é.\n  DISPATCH_RESULT: stuck a\n$READY"
        }
    }

    test("a resumed session did not begin only if Claude does not find it") {
        reader {
            val resumed = last.copy(isResumed = true)
            read(resumed).begunSession shouldBe "s-1"
            write("logs/ABC-1-2.stderr", "API error\n")
            read(resumed).begunSession shouldBe "s-1"
            write("logs/ABC-1-2.stderr", LOST)
            read(resumed).begunSession shouldBe null
        }
    }

    test("a refused push is its text, also if that is empty") {
        listOf("", "of CI_CAP=10\n").forEach { text ->
            reader {
                write("push-guard/ABC-1/refused", text)
                write("push-guard/ABC-11/refused", "x")
                read().refusedPush shouldBe text
            }
        }
    }

    test("a leftover is found by the session id after its job is gone") {
        reader {
            process(43, "claude", "-p", "--resume", "s-1", "--model", "opus")
            process(44, "claude", "-p", "--resume", "s-10")

            read().leftovers shouldBe listOf(43L)
            read(last.copy(session = "")).leftovers shouldBe emptyList()
        }
    }
})
