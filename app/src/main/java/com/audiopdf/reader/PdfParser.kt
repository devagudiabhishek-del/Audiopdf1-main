package com.audiopdf.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max

data class OcrProgress(
    val processedOcrPages: Int,
    val totalOcrPages: Int,
    val currentPdfPage: Int,
    val totalPdfPages: Int
)

/**
 * Extracts selectable PDF text in reading order, and falls back to offline OCR
 * (Android PdfRenderer + bundled ML Kit Text Recognition) for scanned pages with no text.
 *
 * Layout heuristics for selectable text:
 * - larger/short, bold-looking or uppercase lines become chapter headings;
 * - ordinary adjacent lines are joined into paragraphs;
 * - lines with repeated, wide horizontal gaps are emitted as table rows.
 *
 * PDF layout is inherently ambiguous, so table and heading detection is heuristic.
 */
class PdfParser(private val applicationContext: Context) : DocumentParser {

    override fun parse(title: String, bytes: ByteArray): Document {
        PDFBoxResourceLoader.init(applicationContext)
        val pdf = try {
            PDDocument.load(bytes)
        } catch (e: Exception) {
            throw IOException("Unable to open this PDF. It may be damaged or password protected.", e)
        }

        val (totalPages, lines, textPages) = extractSelectableLines(pdf)
        // Only pages that never had text are scanned. A page left empty after removing its page
        // number or header is blank, not an image.
        val pagesNeedingOcr = (1..totalPages).filter { it !in textPages }

        val ocrByPage = if (pagesNeedingOcr.isEmpty()) {
            emptyMap()
        } else {
            val tempFile = File.createTempFile("audiopdf_ocr_", ".pdf", applicationContext.cacheDir)
            try {
                tempFile.writeBytes(bytes)
                runBlocking {
                    ocrPages(tempFile, pagesNeedingOcr, totalPages) {}
                }
            } finally {
                tempFile.delete()
            }
        }

        return buildDocument(title, totalPages, lines, ocrByPage)
    }

    suspend fun parse(
        title: String,
        file: File,
        onProgress: suspend (OcrProgress) -> Unit = {}
    ): Document {
        PDFBoxResourceLoader.init(applicationContext)
        val pdf = try {
            PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly())
        } catch (e: Exception) {
            throw IOException("Unable to open this PDF. It may be damaged or password protected.", e)
        }

        val (totalPages, lines, textPages) = extractSelectableLines(pdf)
        val pagesNeedingOcr = (1..totalPages).filter { it !in textPages }

        val ocrByPage = if (pagesNeedingOcr.isEmpty()) {
            emptyMap()
        } else {
            // Scan once, then reuse the saved text.
            val saved = File(applicationContext.filesDir, "ocr/${file.name}.json")
            readOcr(saved) ?: ocrPages(file, pagesNeedingOcr, totalPages, onProgress)
                .also { saveOcr(saved, it) }
        }

        return buildDocument(title, totalPages, lines, ocrByPage)
    }

    private fun extractSelectableLines(pdf: PDDocument): Triple<Int, List<PositionedLine>, Set<Int>> {
        return pdf.use { document ->
            val totalPages = document.numberOfPages
            if (totalPages <= 0) {
                throw IOException("This PDF has no pages.")
            }
            val stripper = PositionedTextStripper()
            stripper.sortByPosition = true
            stripper.startPage = 1
            stripper.endPage = totalPages
            stripper.getText(document)

            val lines = stripper.lines
                .map { it.copy(text = it.text.trim()) }
                .filter { it.text.isNotBlank() }

            Triple(totalPages, removeHeadersAndFooters(lines), lines.map { it.page }.toSet())
        }
    }

    /** Drops page numbers, and text repeated at the top or bottom of many pages. */
    private fun removeHeadersAndFooters(lines: List<PositionedLine>): List<PositionedLine> {
        val pages = lines.groupBy { it.page }.values
        fun edges(page: List<PositionedLine>) = page.take(2) + page.takeLast(2)
        // "Report 3" and "Report 4" are the same header. Chapter numbers are not.
        fun key(text: String): String {
            val lower = text.lowercase()
            return if (Regex("^(chapter|section|part)\\b").containsMatchIn(lower)) lower
            else lower.replace(Regex("\\d+"), "#")
        }
        val counts = pages.flatMap { page -> edges(page).map { key(it.text) }.distinct() }
            .groupingBy { it }.eachCount()
        val needed = max(3, pages.size / 3)
        val unwanted = pages.flatMap { page ->
            edges(page).filter { isPageNumber(it.text) || (counts[key(it.text)] ?: 0) >= needed }
        }.toSet()
        return lines.filterNot { it in unwanted }
    }

    private fun isPageNumber(text: String): Boolean =
        Regex("^[-–—|\\s]*(page\\s*)?\\d{1,4}(\\s*(of|/)\\s*\\d{1,4})?[-–—|\\s]*$", RegexOption.IGNORE_CASE)
            .matches(text.trim())

    private fun readOcr(file: File): Map<Int, List<String>>? = try {
        val json = JSONObject(file.readText())
        json.keys().asSequence().associate { key ->
            val blocks = json.getJSONArray(key)
            key.toInt() to (0 until blocks.length()).map { blocks.getString(it) }
        }
    } catch (_: Exception) {
        null // Not saved yet, or unreadable: scan again.
    }

    private fun saveOcr(file: File, pages: Map<Int, List<String>>) {
        try {
            val json = JSONObject()
            pages.forEach { (page, blocks) -> json.put(page.toString(), JSONArray(blocks)) }
            file.parentFile?.mkdirs()
            file.writeText(json.toString())
        } catch (_: Exception) {
            // Saving only speeds up the next opening.
        }
    }

    private suspend fun ocrPages(
        file: File,
        pagesNeedingOcr: List<Int>,
        totalPdfPages: Int,
        onProgress: suspend (OcrProgress) -> Unit
    ): Map<Int, List<String>> {
        val results = mutableMapOf<Int, List<String>>()
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

        try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    val totalOcr = pagesNeedingOcr.size
                    pagesNeedingOcr.forEachIndexed { idx, pageNumber ->
                        currentCoroutineContext().ensureActive()
                        onProgress(
                            OcrProgress(
                                processedOcrPages = idx + 1,
                                totalOcrPages = totalOcr,
                                currentPdfPage = pageNumber,
                                totalPdfPages = totalPdfPages
                            )
                        )

                        val pageIndex = pageNumber - 1
                        if (pageIndex < 0 || pageIndex >= renderer.pageCount) return@forEachIndexed

                        val recognizedBlocks = renderer.openPage(pageIndex).use { page ->
                            val targetScale = 2.0f
                            val maxDimension = 2048
                            val rawWidth = (page.width * targetScale).toInt().coerceAtLeast(1)
                            val rawHeight = (page.height * targetScale).toInt().coerceAtLeast(1)
                            val longest = max(rawWidth, rawHeight)
                            val factor = if (longest > maxDimension) maxDimension.toFloat() / longest else 1f
                            val width = (rawWidth * factor).toInt().coerceAtLeast(1)
                            val height = (rawHeight * factor).toInt().coerceAtLeast(1)

                            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                            try {
                                bitmap.eraseColor(Color.WHITE)
                                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                val image = InputImage.fromBitmap(bitmap, 0)
                                val visionText = recognizeText(recognizer, image)
                                visionText.textBlocks
                                    .map { block -> block.text.replace(Regex("\\s+"), " ").trim() }
                                    .filter { it.isNotEmpty() && !isPageNumber(it) }
                            } finally {
                                bitmap.recycle()
                            }
                        }

                        if (recognizedBlocks.isNotEmpty()) {
                            results[pageNumber] = recognizedBlocks
                        }
                    }
                }
            }
        } finally {
            recognizer.close()
        }

        return results
    }

    private suspend fun recognizeText(recognizer: TextRecognizer, image: InputImage): Text =
        suspendCancellableCoroutine { cont ->
            recognizer.process(image)
                .addOnSuccessListener { result ->
                    if (cont.isActive) cont.resume(result)
                }
                .addOnFailureListener { e ->
                    if (cont.isActive) cont.resumeWithException(e)
                }
        }

    private fun buildDocument(
        title: String,
        totalPages: Int,
        lines: List<PositionedLine>,
        ocrByPage: Map<Int, List<String>>
    ): Document {
        val docTitle = title.ifBlank { "PDF" }
        val typicalFont = lines.map { it.fontSize }.filter { it > 0f }
            .sorted().let { values -> if (values.isEmpty()) 10f else values[values.size / 2] }
        val linesByPage = lines.groupBy { it.page }

        val chapters = mutableListOf<ChapterBuilder>()
        var current = ChapterBuilder(docTitle)
        chapters += current
        var paragraph = StringBuilder()
        var paragraphPage = 1

        fun flushParagraph() {
            val text = paragraph.toString().trim()
            if (text.isNotEmpty()) {
                // Keep utterances below Android TTS's practical utterance limit.
                splitText(text).forEach { current.sentences += Sentence(it, paragraphPage) }
            }
            paragraph = StringBuilder()
        }

        // Normal distance between two lines, used to spot the larger gap between paragraphs.
        val pitches = lines.zipWithNext()
            .filter { (a, b) -> a.page == b.page && b.y - a.y > 0f && b.y - a.y < typicalFont * 3f }
            .map { (a, b) -> b.y - a.y }.sorted()
        val linePitch = if (pitches.isEmpty()) typicalFont * 1.2f else pitches[pitches.size / 2]
        var prev: PositionedLine? = null

        for (pageNum in 1..totalPages) {
            val pageLines = linesByPage[pageNum].orEmpty()
            if (pageLines.isNotEmpty()) {
                for (line in pageLines) {
                    val raw = line.text
                    val isHeading = isHeading(line, typicalFont)
                    val cells = line.cells.map { it.trim() }.filter { it.isNotEmpty() }
                    val isTableRow = cells.size >= 2 && line.hasColumnGaps

                    when {
                        isHeading -> {
                            flushParagraph()
                            val heading = raw.trim().take(120)
                            if (current.sentences.isNotEmpty() || current.title != docTitle) {
                                current = ChapterBuilder(heading)
                                chapters += current
                            } else {
                                current.title = heading
                            }
                        }
                        isTableRow -> {
                            flushParagraph()
                            // Read each row from left to right, retaining cell boundaries.
                            current.sentences += Sentence(cells.joinToString(", "), line.page)
                        }
                        else -> {
                            val before = prev
                            val newParagraph = paragraph.isNotEmpty() && before != null && before.page == line.page && (
                                line.y - before.y > linePitch * 1.45f ||
                                    (line.x - before.x > line.fontSize * 0.8f && before.text.last() in ".!?:\"\u201D\u2019")
                                )
                            if (newParagraph) flushParagraph()
                            val piece = raw.replace(Regex("\\s+"), " ")
                            if (paragraph.isNotEmpty()) {
                                // Join words that were split by a hyphen at the end of a line.
                                if (paragraph.length >= 2 && paragraph.last() == '-' &&
                                    paragraph[paragraph.length - 2].isLetter() && piece.firstOrNull()?.isLowerCase() == true
                                ) paragraph.setLength(paragraph.length - 1)
                                else paragraph.append(' ')
                            } else paragraphPage = line.page
                            paragraph.append(piece)
                        }
                    }
                    prev = line
                }
            } else {
                val ocrBlocks = ocrByPage[pageNum].orEmpty()
                if (ocrBlocks.isNotEmpty()) {
                    flushParagraph()
                    for (blockText in ocrBlocks) {
                        splitText(blockText).forEach { chunk ->
                            current.sentences += Sentence(chunk, pageNum)
                        }
                    }
                }
            }
        }
        flushParagraph()

        val result = chapters
            .filter { it.sentences.isNotEmpty() }
            .map { Chapter(it.title, it.sentences.toList()) }

        if (result.isEmpty()) {
            throw IOException("No text was found in this PDF, even after OCR.")
        }

        return Document(docTitle, result)
    }

    private fun isHeading(line: PositionedLine, typicalFont: Float): Boolean {
        val text = line.text.trim()
        if (text.length > 110 || text.length < 2) return false
        val large = line.fontSize >= typicalFont * 1.25f && line.fontSize >= typicalFont + 1.5f
        val numbered = Regex("^(chapter|section|part)\\s+[0-9ivxlcdm]+\\b", RegexOption.IGNORE_CASE)
            .containsMatchIn(text)
        val uppercase = text.length <= 75 && text.any { it.isLetter() } &&
            text.filter { it.isLetter() }.all { it.isUpperCase() }
        return large || numbered || uppercase
    }

    private data class PositionedLine(
        var text: String,
        val page: Int,
        val fontSize: Float,
        val cells: List<String>,
        val hasColumnGaps: Boolean,
        val x: Float = 0f,
        val y: Float = 0f
    )

    private class ChapterBuilder(var title: String) {
        val sentences = mutableListOf<Sentence>()
    }

    private class PositionedTextStripper : PDFTextStripper() {
        val lines = mutableListOf<PositionedLine>()
        private var currentText = StringBuilder()
        private var currentCells = mutableListOf<StringBuilder>()
        private var maxFont = 0f
        private var previousEnd = Float.NaN
        private var wideGap = false
        private var firstX = Float.NaN
        private var firstY = 0f

        override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
            for (position in textPositions) {
                val value = position.unicode ?: continue
                val x = position.xDirAdj
                val width = position.widthDirAdj
                val font = max(1f, position.fontSizeInPt)
                if (firstX.isNaN()) {
                    firstX = x
                    firstY = position.yDirAdj
                }

                if (previousEnd.isFinite() && x - previousEnd > max(5f, font * 1.35f)) {
                    currentCells += StringBuilder()
                    wideGap = true
                }
                if (currentCells.isEmpty()) currentCells += StringBuilder()
                currentCells.last().append(value)
                currentText.append(value)
                previousEnd = x + width
                maxFont = max(maxFont, position.fontSizeInPt)
            }
        }

        override fun writeWordSeparator() {
            if (currentCells.isEmpty()) currentCells += StringBuilder()
            currentCells.last().append(' ')
            currentText.append(' ')
        }

        override fun writeLineSeparator() {
            saveLine()
        }

        override fun writePageEnd() {
            saveLine()
            super.writePageEnd()
        }

        private fun saveLine() {
            val text = currentText.toString().replace(Regex("\\s+"), " ").trim()
            if (text.isNotEmpty()) {
                val cellValues = currentCells.map { it.toString().trim() }.filter { it.isNotEmpty() }
                lines += PositionedLine(
                    text,
                    currentPageNo,
                    maxFont,
                    cellValues.ifEmpty { listOf(text) },
                    wideGap && cellValues.size >= 2,
                    if (firstX.isNaN()) 0f else firstX,
                    firstY
                )
            }
            currentText = StringBuilder()
            currentCells = mutableListOf()
            maxFont = 0f
            previousEnd = Float.NaN
            wideGap = false
            firstX = Float.NaN
            firstY = 0f
        }
    }
}
