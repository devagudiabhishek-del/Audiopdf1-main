package com.audiopdf.reader

object TextParser : DocumentParser {
    override fun parse(title: String, bytes: ByteArray): Document {
        val content = bytes.toString(Charsets.UTF_8)
        val sentences = content
            .split(Regex("\\r?\\n+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .flatMap { line -> line.chunked(2500) }
            .map { Sentence(it) }

        val docTitle = title.ifBlank { "Text" }
        return Document(docTitle, listOf(Chapter(docTitle, sentences)))
    }
}
