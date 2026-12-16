package me.rerere.document

import me.rerere.document.pdf.PdfFile
import me.rerere.document.pdf.PdfTextExtractor
import java.io.File

object PdfParser {
    /** Extracted text for each page, in page order. */
    fun parsePdfPages(file: File): List<String> {
        val pdf = PdfFile(file.readBytes())
        val extractor = PdfTextExtractor(pdf)
        val pages = pdf.pages()
        if (pages.isEmpty()) throw IllegalStateException("No pages found in PDF")
        return pages.map { page ->
            try {
                extractor.extract(page)
            } catch (e: Exception) {
                "[Failed to extract text from this page: ${e.message}]"
            }
        }
    }

    fun parserPdf(file: File): String {
        val result = StringBuilder()
        parsePdfPages(file).forEachIndexed { i, text ->
            result.append("---")
            result.append("Page ${i + 1}:\n")
            result.append(text)
            result.appendLine()
        }
        return result.toString()
    }
}
