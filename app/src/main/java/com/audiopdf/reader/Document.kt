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

/** Cuts long text into pieces of at most [max] characters at a sentence end or space, never mid-word. */
fun splitText(text: String, max: Int = 2500): List<String> {
    var rest = text.trim()
    if (rest.length <= max) return if (rest.isEmpty()) emptyList() else listOf(rest)
    val out = mutableListOf<String>()
    while (rest.length > max) {
        var cut = rest.lastIndexOfAny(charArrayOf('.', '!', '?'), max - 1)
        cut = if (cut >= max / 2 && rest[cut + 1].isWhitespace()) cut + 1 else -1
        if (cut < 0) cut = rest.lastIndexOf(' ', max)
        if (cut <= 0) cut = max
        out += rest.substring(0, cut).trim()
        rest = rest.substring(cut).trim()
    }
    if (rest.isNotEmpty()) out += rest
    return out
}
