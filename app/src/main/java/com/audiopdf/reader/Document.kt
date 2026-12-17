package com.audiopdf.reader

data class Sentence(
    val text: String,
    val page: Int = 0
)

data class Chapter(
    val title: String,
    val sentences: List<Sentence>
)

data class Document(
    val title: String,
    val chapters: List<Chapter>
)

interface DocumentParser {
    fun parse(title: String, bytes: ByteArray): Document
}
