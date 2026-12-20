package com.audiopdf.reader

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Extracts text from .docx (Office Open XML) files offline using standard Android XML/ZIP APIs.
 * Preserves headings as chapters, reads table rows left-to-right, and ignores embedded images.
 */
class DocxParser : DocumentParser {

    override fun parse(title: String, bytes: ByteArray): Document {
        val documentXml = extractDocumentXml(bytes)
            ?: throw IOException("Unable to read this DOCX file. Missing word/document.xml.")

        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        val dom = try {
            factory.newDocumentBuilder().parse(ByteArrayInputStream(documentXml))
        } catch (e: Exception) {
            throw IOException("Unable to parse this DOCX file.", e)
        }

        val body = dom.getElementsByTagNameNS("*", "body").item(0)
            ?: throw IOException("No readable body found in this DOCX file.")

        val baseTitle = title.ifBlank { "DOCX" }
        val chapters = mutableListOf<ChapterBuilder>()
        var current = ChapterBuilder(baseTitle)
        chapters += current

        // Unwrap content controls (sdt) so their paragraphs are read too.
        val blocks = mutableListOf<Element>()
        fun collect(parent: Node) {
            val kids = parent.childNodes
            for (i in 0 until kids.length) {
                val n = kids.item(i)
                if (n.nodeType != Node.ELEMENT_NODE) continue
                val e = n as Element
                if (e.localName == "sdt" || e.localName == "sdtContent" || e.localName == "customXml") collect(e)
                else blocks += e
            }
        }
        collect(body)
        for (element in blocks) {
            when (element.localName) {
                "p" -> {
                    val text = extractParagraphText(element)
                    if (text.isBlank()) continue
                    if (isHeading(element, text)) {
                        val heading = text.take(120)
                        if (current.sentences.isNotEmpty() || current.title != baseTitle) {
                            current = ChapterBuilder(heading)
                            chapters += current
                        } else {
                            current.title = heading
                        }
                    } else {
                        splitText(text).forEach { current.sentences += Sentence(it) }
                    }
                }
                "tbl" -> {
                    extractTableRows(element).forEach { rowText ->
                        splitText(rowText).forEach { current.sentences += Sentence(it) }
                    }
                }
            }
        }

        val result = chapters
            .filter { it.sentences.isNotEmpty() }
            .map { Chapter(it.title, it.sentences.toList()) }

        if (result.isEmpty()) {
            throw IOException("No readable text was found in this DOCX file.")
        }

        return Document(baseTitle, result)
    }

    private fun extractDocumentXml(bytes: ByteArray): ByteArray? {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name.equals("word/document.xml", ignoreCase = true)) {
                    return zip.readBytes()
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return null
    }

    private fun isHeading(paragraph: Element, text: String): Boolean {
        if (text.length > 140) return false
        val pPr = firstChildByLocalName(paragraph, "pPr") ?: return false
        val pStyle = firstChildByLocalName(pPr, "pStyle")
        val styleVal = attr(pStyle, "val")
        if (styleVal.startsWith("Heading", ignoreCase = true) ||
            styleVal.equals("Title", ignoreCase = true) ||
            styleVal.equals("Subtitle", ignoreCase = true)
        ) {
            return true
        }
        return firstChildByLocalName(pPr, "outlineLvl") != null
    }

    private fun extractParagraphText(paragraph: Element): String {
        val sb = StringBuilder()
        collectText(paragraph, sb)
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }

    private fun collectText(node: Node, sb: StringBuilder) {
        if (node.nodeType != Node.ELEMENT_NODE) return
        val el = node as Element
        when (el.localName) {
            // Skip embedded images/drawings
            "drawing", "pict", "object" -> return
            // Text removed with tracked changes must not be read aloud.
            "del", "moveFrom" -> return
            "t" -> sb.append(el.textContent)
            "tab", "br", "cr" -> sb.append(' ')
            else -> {
                val children = el.childNodes
                for (i in 0 until children.length) {
                    collectText(children.item(i), sb)
                }
            }
        }
    }

    private fun extractTableRows(table: Element): List<String> {
        val rows = mutableListOf<String>()
        val trList = table.childNodes
        for (i in 0 until trList.length) {
            val trNode = trList.item(i)
            if (trNode.nodeType != Node.ELEMENT_NODE) continue
            val tr = trNode as Element
            if (tr.localName != "tr") continue

            val cells = mutableListOf<String>()
            val tcList = tr.childNodes
            for (j in 0 until tcList.length) {
                val tcNode = tcList.item(j)
                if (tcNode.nodeType != Node.ELEMENT_NODE) continue
                val tc = tcNode as Element
                if (tc.localName != "tc") continue

                val cellParts = mutableListOf<String>()
                val pList = tc.childNodes
                for (k in 0 until pList.length) {
                    val pNode = pList.item(k)
                    if (pNode.nodeType == Node.ELEMENT_NODE && (pNode as Element).localName == "p") {
                        val t = extractParagraphText(pNode)
                        if (t.isNotEmpty()) cellParts += t
                    }
                }
                val cellText = cellParts.joinToString(" ").trim()
                if (cellText.isNotEmpty()) cells += cellText
            }
            if (cells.isNotEmpty()) rows += cells.joinToString(", ")
        }
        return rows
    }

    private fun attr(el: Element?, local: String): String {
        val attrs = el?.attributes ?: return ""
        for (i in 0 until attrs.length) {
            val a = attrs.item(i)
            if (a.localName == local || a.nodeName.substringAfter(':') == local) return a.nodeValue.orEmpty()
        }
        return ""
    }

    private fun firstChildByLocalName(parent: Element, localName: String): Element? {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType == Node.ELEMENT_NODE && (node as Element).localName == localName) {
                return node
            }
        }
        return null
    }

    private class ChapterBuilder(var title: String) {
        val sentences = mutableListOf<Sentence>()
    }
}
