package dev.pmcb.dispatch.push

import dev.pmcb.dispatch.refuse
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class PushCount(private val guard: Path, private val cap: Long, private val remote: String) {
    private val file = guard.resolve("pushes")

    fun newOf(heads: List<String>): String? {
        val counted = counted()
        return heads.lastOrNull { it !in counted }
    }

    fun requireRoom() = requireRoom(counted())

    fun count(head: String) {
        FileChannel.open(file, CREATE, READ, WRITE).use { channel ->
            channel.lock()
            val counted = headsIn(Channels.newInputStream(channel).readBytes().decodeToString())
            if (head !in counted) {
                requireRoom(counted)
                channel.write(ByteBuffer.wrap("$head\n".toByteArray()))
            }
        }
    }

    private fun counted(): List<String> = if (file.exists()) headsIn(file.readText()) else emptyList()

    private fun headsIn(text: String): List<String> = text.lines().filter { it.isNotEmpty() }

    private fun requireRoom(counted: List<String>) {
        if (counted.size < cap) return
        guard.resolve("refused").writeText("of CI_CAP=$cap\n")
        val why = "the ticket has used its $cap pushes (CI_CAP)"
        refuse("refused to push to $remote: $why. End with DISPATCH_RESULT: parked review-cap")
    }
}
