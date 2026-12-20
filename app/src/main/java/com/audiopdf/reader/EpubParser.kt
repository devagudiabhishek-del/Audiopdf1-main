package com.audiopdf.reader

import android.net.Uri
import android.text.Html
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Extracts text from .epub archives offline using standard Android ZIP/XML/HTML APIs.
 * Follows the OPF spine order, preserves chapters and headings, and skips images.
 */
class EpubParser : DocumentParser {

    override fun parse(title: String, bytes: ByteArray): Document {
        val entries = readZipEntries(bytes)
        val containerBytes = entries["META-INF/container.xml"]
            ?: throw IOException("Unable to read this EPUB file. Missing META-INF/container.xml.")

        val opfPath = parseOpfPath(containerBytes)
            ?: throw IOException("Unable to locate package document in this EPUB file.")
        val opfBytes = entries[opfPath]
            ?: throw IOException("Missing OPF package file in this EPUB archive.")

        val opfDir = opfPath.substringBeforeLast('/', "")
        val pkg = parseOpf(opfBytes, opfDir)
        val baseTitle = pkg.bookTitle?.takeIf { it.isNotBlank() } ?: title.ifBlank { "EPUB" }

        val chapters = mutableListOf<ChapterBuilder>()
        var current = ChapterBuilder(baseTitle)
        chapters += current

        for (itemPath in pkg.spinePaths) {
            val htmlBytes = entries[itemPath] ?: continue
            val html = htmlBytes.toString(Charsets.UTF_8)
            val blocks = extractHtmlBlocks(html)
            if (blocks.isEmpty()) continue

            val tocTitle = pkg.tocTitles[itemPath]
            if (!tocTitle.isNullOrBlank()) {
                if (current.sentences.isNotEmpty() || current.title != baseTitle) {
                    current = ChapterBuilder(tocTitle.take(120))
                    chapters += current
                } else {
                    current.title = tocTitle.take(120)
                }
            }

            for (block in blocks) {
                if (block.isHeading) {
                    val heading = block.text.take(120)
                    if (current.sentences.isNotEmpty() || current.title != baseTitle) {
                        current = ChapterBuilder(heading)
                        chapters += current
                    } else {
                        current.title = heading
                    }
                } else {
                    splitText(block.text).forEach { current.sentences += Sentence(it) }
                }
            }
        }

        val result = chapters
            .filter { it.sentences.isNotEmpty() }
            .map { Chapter(it.title, it.sentences.toList()) }

        if (result.isEmpty()) {
            throw IOException("No readable text was found in this EPUB file.")
        }

        return Document(baseTitle, result)
    }

    private fun readZipEntries(bytes: ByteArray): Map<String, ByteArray> {
        val map = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val name = entry.name.trimStart('/')
                    // Skip images, fonts and audio: they are never read and can use a lot of memory.
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (name == "META-INF/container.xml" || ext in TEXT_EXTENSIONS) map[name] = zip.readBytes()
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return map
    }

    private fun parseOpfPath(containerBytes: ByteArray): String? {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(ByteArrayInputStream(containerBytes))
        val rootfiles = doc.getElementsByTagNameNS("*", "rootfile")
        if (rootfiles.length == 0) return null
        val el = rootfiles.item(0) as? Element ?: return null
        return el.getAttribute("full-path").takeIf { it.isNotBlank() }?.trimStart('/')
    }

    private fun parseOpf(opfBytes: ByteArray, opfDir: String): OpfPackage {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(ByteArrayInputStream(opfBytes))

        val titleNodes = doc.getElementsByTagNameNS("*", "title")
        val bookTitle = if (titleNodes.length > 0) titleNodes.item(0).textContent?.trim() else null

        val manifest = mutableMapOf<String, String>()
        val itemNodes = doc.getElementsByTagNameNS("*", "item")
        for (i in 0 until itemNodes.length) {
            val item = itemNodes.item(i) as? Element ?: continue
            val id = item.getAttribute("id")
            val href = item.getAttribute("href")
            val mediaType = item.getAttribute("media-type")
            if (id.isNotBlank() && href.isNotBlank() &&
                (mediaType.contains("html", ignoreCase = true) ||
                    href.endsWith(".xhtml", true) ||
                    href.endsWith(".html", true) ||
                    href.endsWith(".htm", true))
            ) {
                manifest[id] = resolvePath(opfDir, href)
            }
        }

        val spinePaths = mutableListOf<String>()
        val itemrefNodes = doc.getElementsByTagNameNS("*", "itemref")
        for (i in 0 until itemrefNodes.length) {
            val ref = itemrefNodes.item(i) as? Element ?: continue
            if (ref.getAttribute("linear").equals("no", ignoreCase = true)) continue
            val idref = ref.getAttribute("idref")
            manifest[idref]?.let { spinePaths += it }
        }

        return OpfPackage(bookTitle, spinePaths, emptyMap())
    }

    private fun resolvePath(baseDir: String, href: String): String {
        // Links in the package file are URL-encoded ("My%20Chapter.xhtml").
        val cleanHref = Uri.decode(href.substringBefore('#')).trimStart('/')
        if (baseDir.isEmpty()) return cleanHref
        val parts = (baseDir.split('/') + cleanHref.split('/')).filter { it.isNotEmpty() }
        val normalized = ArrayDeque<String>()
        for (part in parts) {
            when (part) {
                "." -> Unit
                ".." -> if (normalized.isNotEmpty()) normalized.removeLast()
                else -> normalized.addLast(part)
            }
        }
        return normalized.joinToString("/")
    }

    private fun extractHtmlBlocks(rawHtml: String): List<HtmlBlock> {
        val cleaned = rawHtml
            .replace(Regex("(?is)<(script|style|head|svg|noscript)[^>]*>.*?</\\1>"), " ")
            .replace(Regex("(?is)<img\\b[^>]*>"), " ")
            .replace(Regex("(?i)</t[dh]>"), ", ") // keep table cells apart

        val blockRegex = Regex(
            "(?is)<(h[1-6]|p|li|blockquote|tr)\\b[^>]*>(.*?)</\\1>"
        )
        val blocks = mutableListOf<HtmlBlock>()
        for (match in blockRegex.findAll(cleaned)) {
            val tag = match.groupValues[1].lowercase()
            val innerHtml = match.groupValues[2]
            val plain = Html.fromHtml(innerHtml, Html.FROM_HTML_MODE_LEGACY)
                .toString()
                .replace('\u00A0', ' ')
                .replace(Regex("\\s+"), " ")
                .trim()
            if (plain.isNotEmpty()) {
                blocks += HtmlBlock(isHeading = tag.startsWith("h"), text = plain)
            }
        }

        if (blocks.isEmpty()) {
            val fallback = Html.fromHtml(cleaned, Html.FROM_HTML_MODE_LEGACY)
                .toString()
                .replace('\u00A0', ' ')
                .replace(Regex("\\s+"), " ")
                .trim()
            if (fallback.isNotEmpty()) {
                blocks += HtmlBlock(isHeading = false, text = fallback)
            }
        }
        return blocks
    }

    private companion object {
        val TEXT_EXTENSIONS = setOf("xml", "opf", "xhtml", "html", "htm", "ncx")
    }

    private data class OpfPackage(
        val bookTitle: String?,
        val spinePaths: List<String>,
        val tocTitles: Map<String, String>
    )

    private data class HtmlBlock(
        val isHeading: Boolean,
        val text: String
    )

    private class ChapterBuilder(var title: String) {
        val sentences = mutableListOf<Sentence>()
    }
}
