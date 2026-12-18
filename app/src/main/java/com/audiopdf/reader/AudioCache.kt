package com.audiopdf.reader

import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Which voice and "skip" settings an audio file was made with. */
data class AudioVariant(val voice: Int, val skipCaptions: Boolean, val skipNumbers: Boolean) {
    val name: String
        get() = "v${voice}_c${if (skipCaptions) 1 else 0}_n${if (skipNumbers) 1 else 0}"
}

/**
 * Saved speech, one file per paragraph: raw 16-bit mono sound at 24,000 samples a second,
 * made at normal speed. Speed and pitch are applied when playing, so changing them never
 * needs new audio.
 */
class AudioCache(context: Context) {
    private val root = File(context.applicationContext.filesDir, "audio")

    fun folder(document: String, variant: AudioVariant) = File(root, "$document/${variant.name}")

    private fun file(folder: File, index: Int) = File(folder, "s$index.pcm")

    fun has(folder: File, index: Int) = file(folder, index).isFile

    /** Returns the saved sound, an empty array for a paragraph with nothing to say, or null if not saved yet. */
    fun read(folder: File, index: Int): ShortArray? {
        val f = file(folder, index)
        if (!f.isFile) return null
        return try {
            val bytes = f.readBytes()
            val out = ShortArray(bytes.size / 2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out)
            out
        } catch (_: Exception) {
            null
        }
    }

    fun write(folder: File, index: Int, pcm: ShortArray) {
        try {
            folder.mkdirs()
            val bytes = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            bytes.asShortBuffer().put(pcm)
            val temp = File(folder, "s$index.${System.nanoTime()}.tmp")
            temp.writeBytes(bytes.array())
            if (!temp.renameTo(file(folder, index))) temp.delete()
        } catch (_: Exception) {
            // Saving only makes the next listen quicker.
        }
    }

    fun count(folder: File): Int =
        folder.list()?.count { it.startsWith("s") && it.endsWith(".pcm") } ?: 0

    fun sizeOf(document: String): Long = File(root, document).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun delete(document: String) {
        File(root, document).deleteRecursively()
    }
}
