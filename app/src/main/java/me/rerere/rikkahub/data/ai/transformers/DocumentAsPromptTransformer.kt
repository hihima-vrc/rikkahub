package me.rerere.rikkahub.data.ai.transformers

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Base64
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.Modality
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.document.DocxParser
import me.rerere.document.EpubParser
import me.rerere.document.PdfParser
import me.rerere.document.PptxParser
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Turns attached documents into prompt text.
 *
 * PDFs get a hybrid treatment when the selected model accepts images: the
 * extracted text of each page is immediately followed by a rendered image of
 * that same page, so wording/numbers can be read from the text while figures,
 * tables, layout and handwriting remain visible in the image. The rendered
 * images exist only in this transient request copy as data URLs; they are not
 * written to conversation history or persistent storage. Non-vision models
 * keep the previous text-only behaviour (in particular, no OCR fan-out), as
 * does turning off [me.rerere.rikkahub.data.datastore.Settings.enablePdfPageImages]
 * in settings (in that case pages are not rendered at all).
 */
object DocumentAsPromptTransformer : InputMessageTransformer {
    internal const val MAX_PDF_PAGE_IMAGES = 20
    internal const val PDF_PAGE_IMAGE_MAX_DIMENSION = 1600
    internal const val PDF_PAGE_IMAGE_JPEG_QUALITY = 80

    /** Page images are sent only when enabled in settings and the model accepts images. */
    internal fun shouldSendPdfPageImages(
        enabledInSettings: Boolean,
        modelSupportsImages: Boolean,
    ): Boolean = enabledInSettings && modelSupportsImages

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val modelSupportsImages = shouldSendPdfPageImages(
            enabledInSettings = ctx.settings.enablePdfPageImages,
            modelSupportsImages = Modality.IMAGE in ctx.model.inputModalities,
        )
        return withContext(Dispatchers.IO) {
            messages.map { message ->
                if (message.parts.none { it is UIMessagePart.Document }) {
                    message
                } else {
                    message.copy(
                        parts = buildList {
                            message.parts.forEach { part ->
                                if (part is UIMessagePart.Document) {
                                    addAll(expandDocument(part, modelSupportsImages))
                                }
                                // Keep the original document part, matching the
                                // previous behaviour for providers/UI metadata.
                                add(part)
                            }
                        }
                    )
                }
            }
        }
    }

    private fun expandDocument(
        document: UIMessagePart.Document,
        modelSupportsImages: Boolean,
    ): List<UIMessagePart> {
        val file = resolveFile(document)
        if (document.mime == "application/pdf" && modelSupportsImages && file != null) {
            expandPdfHybrid(document, file)?.let { return it }
            // Rendering/extraction failed: fall through to the text-only path.
        }
        return listOf(UIMessagePart.Text(documentPrompt(document, readDocumentContent(document))))
    }

    /**
     * Page-by-page text+image expansion, or null if the PDF cannot be parsed
     * as pages at all (the caller then falls back to plain text extraction,
     * which reports the error in the prompt as before).
     */
    private fun expandPdfHybrid(
        document: UIMessagePart.Document,
        file: File,
    ): List<UIMessagePart>? {
        val pageTexts = runCatching { PdfParser.parsePdfPages(file) }.getOrNull() ?: return null
        val pageImages = renderPdfPageImages(file, MAX_PDF_PAGE_IMAGES)
        val pathAttr = resolveWorkspacePath(document)?.let { " path=\"$it\"" } ?: ""

        return buildList {
            add(
                UIMessagePart.Text(
                    """
                    <UploadFile name="${document.fileName}"$pathAttr>
                    This PDF is provided page by page as extracted text followed by a rendered image of the same page.
                    Prefer the extracted text for wording and numbers; prefer the page image for figures, tables, layout and handwriting. If they disagree, point out the discrepancy.
                    """.trimIndent()
                )
            )
            pageTexts.forEachIndexed { index, text ->
                add(
                    UIMessagePart.Text(
                        """
                        ---Page ${index + 1} extracted text:
                        ```
                        $text
                        ```
                        """.trimIndent()
                    )
                )
                pageImages.getOrNull(index)?.let { imageUrl ->
                    add(UIMessagePart.Text("[Rendered image of page ${index + 1} follows.]"))
                    add(UIMessagePart.Image(imageUrl))
                }
            }
            if (pageTexts.size > pageImages.size) {
                val omittedStart = pageImages.size + 1
                add(
                    UIMessagePart.Text(
                        "[Page images omitted for pages $omittedStart-${pageTexts.size} " +
                            "to limit request size; extracted text for those pages is included above.]"
                    )
                )
            }
            add(UIMessagePart.Text("</UploadFile>"))
        }
    }

    /**
     * Renders up to [maxPages] pages to JPEG data URLs (long edge at most
     * [PDF_PAGE_IMAGE_MAX_DIMENSION] px). Returns fewer (possibly zero)
     * images if rendering fails partway; never throws.
     */
    private fun renderPdfPageImages(file: File, maxPages: Int): List<String> {
        return runCatching {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                PdfRenderer(descriptor).use { renderer ->
                    val count = minOf(renderer.pageCount, maxPages)
                    buildList {
                        for (index in 0 until count) {
                            val image = runCatching {
                                renderer.openPage(index).use { page -> renderPage(page) }
                            }.getOrNull() ?: break
                            add(image)
                        }
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun renderPage(page: PdfRenderer.Page): String {
        val scale = PDF_PAGE_IMAGE_MAX_DIMENSION.toFloat() / max(page.width, page.height)
        val width = max(1, (page.width * scale).roundToInt())
        val height = max(1, (page.height * scale).roundToInt())
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            val output = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, PDF_PAGE_IMAGE_JPEG_QUALITY, output)) {
                "Failed to encode PDF page image"
            }
            return "data:image/jpeg;base64," +
                Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
        } finally {
            bitmap.recycle()
        }
    }

    private fun documentPrompt(document: UIMessagePart.Document, content: String): String {
        val pathAttr = resolveWorkspacePath(document)?.let { " path=\"$it\"" } ?: ""
        return """
          <UploadFile name="${document.fileName}"$pathAttr>
          ```
          $content
          ```
          </UploadFile>
          """.trimMargin()
    }

    private fun resolveFile(document: UIMessagePart.Document): File? {
        val file = runCatching { document.url.toUri().toFile() }.getOrNull() ?: return null
        return file.takeIf { it.exists() && it.isFile }
    }

    private fun parsePdfAsText(file: File): String {
        return PdfParser.parserPdf(file)
    }

    private fun parseDocxAsText(file: File): String {
        return DocxParser.parse(file)
    }

    private fun parsePptxAsText(file: File): String {
        return PptxParser.parse(file)
    }

    private fun parseEpubAsText(file: File): String {
        return EpubParser.parse(file)
    }

    // 上传文件保存在 filesDir/upload 下, 该目录通过 proot 挂载到 workspace 的 /upload
    // 返回文件在 workspace 内的绝对路径, 便于 AI 用 workspace 工具直接读取原始文件
    private fun resolveWorkspacePath(document: UIMessagePart.Document): String? {
        val file = runCatching { document.url.toUri().toFile() }.getOrNull() ?: return null
        if (file.parentFile?.name != "upload") return null
        return "/upload/${file.name}"
    }

    private fun readDocumentContent(document: UIMessagePart.Document): String {
        val file = runCatching { document.url.toUri().toFile() }.getOrNull()
            ?: return "[ERROR, invalid file uri: ${document.fileName}]"
        if (!file.exists() || !file.isFile) {
            return "[ERROR, file not found: ${document.fileName}]"
        }
        return runCatching {
            when (document.mime) {
                "application/pdf" -> parsePdfAsText(file)
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> parseDocxAsText(file)
                "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> parsePptxAsText(file)
                "application/epub+zip" -> parseEpubAsText(file)
                else -> file.readText()
            }
        }.getOrElse {
            "[ERROR, failed to read file: ${document.fileName}]"
        }
    }
}
