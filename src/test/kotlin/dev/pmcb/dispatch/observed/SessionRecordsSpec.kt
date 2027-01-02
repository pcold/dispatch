package dev.pmcb.dispatch.observed

import dev.pmcb.dispatch.github.Answer
import dev.pmcb.dispatch.github.known
import dev.pmcb.dispatch.github.missing
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalPathApi::class)
class SessionRecordsSpec : FunSpec({
    fun folders(test: SessionFolders.() -> Unit) = SessionFolders(tempdir().toPath().toRealPath()).test()

    fun SessionRecords.own() = read().known().own

    fun SessionRecords.isRunning(record: SessionRecord): Boolean {
        save(record)
        return own().getValue(record.ticket).known().isRunning
    }

    test("a saved record is read again with every field") {
        folders {
            engine().save(record())

            engine().own() shouldBe mapOf("ABC-1" to Answer.Known(ObservedSession(record(), isRunning = true)))
        }
    }

    test("a new record replaces the old one and leaves no other file") {
        folders {
            engine().save(record())
            engine().save(record(start = "901"))

            engine().own().getValue("ABC-1").known().record.processStart shouldBe "901"
            root.resolve("d/sessions").listDirectoryEntries().map { it.name }.shouldContainExactly("ABC-1.json")
        }
    }

    test("a record from an earlier boot is not running even if its process id and start are in use again") {
        folders { engine().isRunning(record(boot = "boot-1")) shouldBe false }
    }

    test("a process that is gone or has another start is not the session") {
        folders {
            engine().isRunning(record(pid = 41)) shouldBe false
            engine().isRunning(record(start = "901")) shouldBe false
        }
    }

    test("a job whose process was not saved is found by its session id") {
        folders {
            job(LIVING, "s-1")
            val unsaved = record(pid = 0, start = "")

            engine().isRunning(unsaved) shouldBe true
            engine().own().getValue("ABC-1").known().record shouldBe record()
            engine().isRunning(unsaved.copy(session = "s-2")) shouldBe false
            engine().isRunning(unsaved.copy(isDecided = true)) shouldBe false
        }
    }

    test("a job is found under a path that is not ASCII") {
        folders {
            job(LIVING, "s-1", "$root/d\u00e9/logs/ABC-1-2")

            engine("d\u00e9").isRunning(record(pid = 0, start = "")) shouldBe true
            engine("d\u00e9").isRunning(record()) shouldBe true
        }
    }

    test("a job without a saved session is found only by its process") {
        folders {
            job(LIVING, "")

            engine().isRunning(record().copy(session = "")) shouldBe true
            engine().isRunning(record(start = "901").copy(session = "")) shouldBe false
            engine().isRunning(record(pid = 0, start = "").copy(session = "")) shouldBe false
        }
    }

    test("no folder and no record mean no session") {
        folders {
            engine().read().known() shouldBe Sessions(emptyMap(), emptyList())
            root.resolve("d/sessions").createDirectories()
            slots.resolve("sessions").createDirectories()
            engine().read().known() shouldBe Sessions(emptyMap(), emptyList())
        }
    }

    test("a damaged record is unknown and does not hide the others") {
        folders {
            engine().save(record("ABC-2"))
            val sessions = root.resolve("d/sessions")
            sessions.resolve("ABC-3.json").writeText("")
            sessions.resolve("ABC-4.json").writeText("""{"ticket":"ABC-4"}""")
            sessions.resolve("ABC-5.json").writeText(sessions.resolve("ABC-2.json").readText())
            sessions.resolve("ABC-6.json").createDirectories()

            val own = engine().own()

            own.getValue("ABC-2").known().isRunning shouldBe true
            listOf("ABC-3", "ABC-4", "ABC-5", "ABC-6")
                .forEach { own.getValue(it).missing() shouldContain "$it.json" }
        }
    }

    test("a field that a newer engine adds does not damage a record") {
        folders {
            engine().save(record())
            val file = root.resolve("d/sessions/ABC-1.json").toFile()
            file.writeText(file.readText().replaceFirst("{", """{"added":[1],"""))

            engine().own().getValue("ABC-1").known().record shouldBe record()
        }
    }

    test("the timers and the reason of a stop are the same after they are saved and read") {
        folders {
            val timer = Timer("7", 90_061.000000001.seconds)
            val timers = StopTimers(timer, timer, commit = null)
            val stopped = record().copy(resumes = 1, timers = timers, stopReason = "x", isDecided = true)
            engine().save(stopped)

            engine().own().getValue("ABC-1").known().record shouldBe stopped
        }
    }

    test("a record without timers and a reason has none") {
        folders {
            engine().save(record())
            root.resolve("d/sessions/ABC-1.json").readText() shouldNotContain "timers"

            engine().own().getValue("ABC-1").known().record.timers shouldBe StopTimers()
        }
    }

    test("a resumed session is the same after it is saved and read, and an older record is not one") {
        folders {
            engine().save(record().copy(isResumed = true))
            engine().own().getValue("ABC-1").known().record.isResumed shouldBe true
            val older =
                """{"ticket":"ABC-1","pid":42,"processStart":"900","bootId":"boot-2","attempt":2,"session":"s-1",""" +
                    """"log":"/logs/ABC-1.log","startedAt":"2026-01-02T03:04:05Z"}"""
            root.resolve("d/sessions/ABC-1.json").writeText(older)

            engine().own().getValue("ABC-1").known().record shouldBe record()
        }
    }

    test("files that are not records are ignored") {
        folders {
            engine().save(record())
            root.resolve("d/sessions/ABC-2.json.new").writeText("{")
            slots.resolve("slot.1").writeText("")
            slots.resolve("sessions/.DS_Store").writeText("")

            engine().own().keys shouldBe setOf("ABC-1")
            engine().read().known().others.shouldBeEmpty()
        }
    }

    test("engines that share a slot folder see the sessions of each other apart from their own") {
        folders {
            engine("one").save(record())
            engine("two").save(record(start = "901"))

            val sessions = engine("one").read().known()

            sessions.own.getValue("ABC-1").known().isRunning shouldBe true
            sessions.others.map { it.known().record.processStart }.shouldContainExactly("901")
            engine("three", slots = null).read().known().others.shouldBeEmpty()
        }
    }

    test("a slot folder that is added or removed later does not hide the own sessions") {
        folders {
            engine(slots = null).save(record())
            engine().own().keys shouldBe setOf("ABC-1")
            engine().save(record("ABC-2"))
            engine(slots = null).own().keys shouldBe setOf("ABC-1", "ABC-2")
        }
    }

    test("an ended session takes a slot of its own engine until its end is decided") {
        folders {
            val ended = record(start = "901")
            engine("one").save(ended)
            val undecided = engine("one").read().known()
            undecided.ownSlots shouldBe 1
            undecided.machineSlots shouldBe 1
            engine("two").read().known().machineSlots shouldBe 0

            engine("one").save(ended.copy(isDecided = true))
            engine("one").read().known().ownSlots shouldBe 0
        }
    }

    test("a session counts once if its engine is known by two paths") {
        folders {
            engine("one").save(record())
            root.resolve("alias").createSymbolicLinkPointingTo(root.resolve("one"))
            engine("alias").save(record("ABC-2"))

            listOf("one", "alias", "one/../one").forEach { home ->
                engine(home).read().known().machineSlots shouldBe 2
                engine(home).read().known().ownSlots shouldBe 2
            }
            engine("two").read().known().machineSlots shouldBe 2
        }
    }

    test("an engine whose folder was deleted has no sessions") {
        folders {
            engine("two").save(record())
            root.resolve("two").deleteRecursively()

            engine("one").read().known().others.shouldBeEmpty()
        }
    }

    test("a folder that cannot be listed gives no answer") {
        folders {
            root.resolve("d").createDirectories().resolve("sessions").writeText("")

            engine().read().missing() shouldContain "d/sessions"
        }
    }
})
