package dev.pmcb.dispatch

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlin.io.path.createParentDirectories
import kotlin.io.path.name

internal fun Path.replaceText(text: String) {
    val draft = resolveSibling("$name.new").createParentDirectories()
    draft.toFile().outputStream().use { file ->
        file.write(text.toByteArray())
        file.fd.sync()
    }
    Files.move(draft, this, ATOMIC_MOVE)
}

internal fun File.entries(): List<File> =
    if (exists()) listFiles()?.toList() ?: throw IOException("cannot list $this") else emptyList()
