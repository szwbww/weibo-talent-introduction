package com.weibo.talentintroduction.document.service

import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.xslf.usermodel.XMLSlideShow
import org.apache.poi.xslf.usermodel.XSLFTable
import org.apache.poi.xslf.usermodel.XSLFTextShape
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.apache.poi.xwpf.usermodel.XWPFParagraph
import org.apache.poi.xwpf.usermodel.XWPFTable
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * 统一的 MIME 规范化与浏览器直接预览渲染支持：
 * - 修复历史大写 MIME（如 APPLICATION/PDF、IMAGE/PNG）或带参数 MIME 导致无法预览的问题；
 * - 原生内联预览：PDF、常见光栅图片；
 * - 服务端安全 HTML 预览：纯文本/Markdown/CSV/EML，以及 DOCX / PPTX / XLSX（基于项目已有的 poi-ooxml）。
 */
object MaterialPreviewSupport {
    const val MIME_PDF = "application/pdf"
    const val MIME_DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    const val MIME_PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    const val MIME_XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    const val MIME_EML = "message/rfc822"

    private val NATIVE_IMAGE_MIMES = setOf(
        "image/png",
        "image/jpeg",
        "image/jpg",
        "image/gif",
        "image/webp",
        "image/bmp"
    )

    private val GENERIC_MIMES = setOf(
        "",
        "application/octet-stream",
        "binary/octet-stream"
    )

    private const val MAX_TEXT_PREVIEW_BYTES = 2 * 1024 * 1024
    private const val MAX_SHEET_ROWS = 200
    private const val MAX_SHEET_COLS = 30

    fun normalizeContentType(rawContentType: String?, fileName: String): String {
        val cleaned = rawContentType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
        if (cleaned !in GENERIC_MIMES) {
            return if (cleaned == "image/jpg") "image/jpeg" else cleaned
        }
        return inferFromFileName(fileName)
    }

    fun inferFromFileName(fileName: String): String {
        val name = fileName.trim().lowercase(Locale.ROOT)
        return when {
            name.endsWith(".pdf") -> MIME_PDF
            name.endsWith(".png") -> "image/png"
            name.endsWith(".jpg") || name.endsWith(".jpeg") -> "image/jpeg"
            name.endsWith(".gif") -> "image/gif"
            name.endsWith(".webp") -> "image/webp"
            name.endsWith(".bmp") -> "image/bmp"
            name.endsWith(".txt") || name.endsWith(".csv") || name.endsWith(".log") ||
                name.endsWith(".md") || name.endsWith(".json") || name.endsWith(".xml") -> "text/plain"
            name.endsWith(".docx") -> MIME_DOCX
            name.endsWith(".pptx") -> MIME_PPTX
            name.endsWith(".xlsx") -> MIME_XLSX
            name.endsWith(".eml") -> MIME_EML
            else -> "application/octet-stream"
        }
    }

    fun isPreviewable(rawContentType: String?, fileName: String = ""): Boolean {
        val mime = normalizeContentType(rawContentType, fileName)
        return isNativeInline(mime) || isHtmlRendered(mime)
    }

    fun isNativeInline(normalizedMime: String): Boolean =
        normalizedMime == MIME_PDF ||
            normalizedMime in NATIVE_IMAGE_MIMES ||
            (normalizedMime.startsWith("text/") && normalizedMime != "text/html")

    fun isHtmlRendered(normalizedMime: String): Boolean =
        normalizedMime == MIME_DOCX ||
            normalizedMime == MIME_PPTX ||
            normalizedMime == MIME_XLSX ||
            normalizedMime == MIME_EML ||
            normalizedMime == "text/html"

    fun isAnalysisSupported(rawContentType: String?, fileName: String = ""): Boolean {
        val mime = normalizeContentType(rawContentType, fileName)
        return mime == MIME_PDF || mime.startsWith("text/")
    }

    fun renderHtmlPreview(
        fileName: String,
        normalizedMime: String,
        path: Path,
        downloadUrl: String
    ): ByteArray {
        val bodyHtml = try {
            when (normalizedMime) {
                MIME_DOCX -> renderDocx(path)
                MIME_PPTX -> renderPptx(path)
                MIME_XLSX -> renderXlsx(path)
                MIME_EML, "text/html" -> renderPlainText(path)
                else -> renderPlainText(path)
            }
        } catch (ex: Exception) {
            "<div class=\"pv-empty\">文件解析预览失败：${escapeHtml(ex.message ?: "格式不受支持")}，请点击右上角下载原文件查看。</div>"
        }

        val html = """
            <!DOCTYPE html>
            <html lang="zh-CN">
            <head>
            <meta charset="UTF-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0">
            <title>${escapeHtml(fileName)} - 在线预览</title>
            <style>
              *{box-sizing:border-box}
              body{margin:0;background:#f1f5f9;color:#1e293b;font:14px/1.7 -apple-system,BlinkMacSystemFont,"Segoe UI","PingFang SC","Microsoft YaHei",sans-serif}
              .pv-bar{position:sticky;top:0;z-index:10;display:flex;align-items:center;justify-content:space-between;gap:12px;padding:12px 20px;background:#fff;border-bottom:1px solid #dce4ef}
              .pv-title{font-weight:600;font-size:14px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
              .pv-btn{display:inline-flex;align-items:center;padding:6px 12px;border-radius:7px;background:#1e40af;color:#fff;text-decoration:none;font-size:12px;font-weight:500;white-space:nowrap}
              .pv-btn:hover{background:#1d4ed8}
              .pv-main{max-width:960px;margin:20px auto;padding:24px 28px;background:#fff;border:1px solid #dce4ef;border-radius:10px;box-shadow:0 4px 16px rgba(15,23,42,.05)}
              .pv-p{margin:0 0 10px;white-space:pre-wrap;word-break:break-word}
              .pv-slide{margin:0 0 18px;padding:16px 18px;border:1px solid #e2e8f0;border-radius:8px;background:#f8fafc}
              .pv-slide h3{margin:0 0 10px;font-size:13px;color:#1e40af}
              .pv-sheet{margin:0 0 22px}
              .pv-sheet h3{margin:0 0 8px;font-size:14px;color:#0f172a}
              .pv-table-wrap{overflow:auto;margin:10px 0 14px;border:1px solid #cbd5e1;border-radius:6px}
              table{border-collapse:collapse;width:100%;font-size:12.5px}
              th,td{border:1px solid #e2e8f0;padding:6px 10px;text-align:left;vertical-align:top;word-break:break-word}
              th{background:#f8fafc;font-weight:600}
              pre{margin:0;white-space:pre-wrap;word-break:break-word;font:13px/1.6 ui-monospace,SFMono-Regular,Menlo,monospace}
              .pv-note{margin:8px 0 0;font-size:12px;color:#64748b}
              .pv-empty{padding:24px;text-align:center;color:#64748b}
            </style>
            </head>
            <body>
              <header class="pv-bar">
                <span class="pv-title">${escapeHtml(fileName)}</span>
                <a class="pv-btn" href="${escapeHtml(downloadUrl)}">下载原文件</a>
              </header>
              <main class="pv-main">$bodyHtml</main>
            </body>
            </html>
        """.trimIndent()
        return html.toByteArray(StandardCharsets.UTF_8)
    }

    private fun renderDocx(path: Path): String {
        val sb = StringBuilder()
        Files.newInputStream(path).use { input ->
            XWPFDocument(input).use { doc ->
                doc.bodyElements.forEach { element ->
                    when (element) {
                        is XWPFParagraph -> {
                            val text = element.text.orEmpty()
                            if (text.isNotBlank()) {
                                sb.append("<p class=\"pv-p\">").append(escapeHtml(text)).append("</p>")
                            }
                        }
                        is XWPFTable -> {
                            sb.append("<div class=\"pv-table-wrap\"><table>")
                            element.rows.forEach { row ->
                                sb.append("<tr>")
                                row.tableCells.forEach { cell ->
                                    sb.append("<td>").append(escapeHtml(cell.text.orEmpty())).append("</td>")
                                }
                                sb.append("</tr>")
                            }
                            sb.append("</table></div>")
                        }
                    }
                }
            }
        }
        return if (sb.isEmpty()) "<div class=\"pv-empty\">文档未包含可展示的文字内容</div>" else sb.toString()
    }

    private fun renderPptx(path: Path): String {
        val sb = StringBuilder()
        Files.newInputStream(path).use { input ->
            XMLSlideShow(input).use { show ->
                show.slides.forEachIndexed { idx, slide ->
                    sb.append("<section class=\"pv-slide\"><h3>第 ${idx + 1} 页</h3>")
                    var hasContent = false
                    slide.shapes.forEach { shape ->
                        when (shape) {
                            is XSLFTextShape -> {
                                val text = shape.text.orEmpty().trim()
                                if (text.isNotEmpty()) {
                                    hasContent = true
                                    sb.append("<p class=\"pv-p\">").append(escapeHtml(text)).append("</p>")
                                }
                            }
                            is XSLFTable -> {
                                hasContent = true
                                sb.append("<div class=\"pv-table-wrap\"><table>")
                                shape.rows.forEach { row ->
                                    sb.append("<tr>")
                                    row.cells.forEach { cell ->
                                        sb.append("<td>").append(escapeHtml(cell.text.orEmpty())).append("</td>")
                                    }
                                    sb.append("</tr>")
                                }
                                sb.append("</table></div>")
                            }
                        }
                    }
                    if (!hasContent) {
                        sb.append("<p class=\"pv-note\">（本页主要为图片或图表，请下载原文件查看完整排版）</p>")
                    }
                    sb.append("</section>")
                }
            }
        }
        return if (sb.isEmpty()) "<div class=\"pv-empty\">演示文稿无内容</div>" else sb.toString()
    }

    private fun renderXlsx(path: Path): String {
        val sb = StringBuilder()
        val formatter = DataFormatter()
        Files.newInputStream(path).use { input ->
            XSSFWorkbook(input).use { wb ->
                for (s in 0 until wb.numberOfSheets) {
                    val sheet = wb.getSheetAt(s)
                    sb.append("<section class=\"pv-sheet\"><h3>").append(escapeHtml(sheet.sheetName)).append("</h3>")
                    sb.append("<div class=\"pv-table-wrap\"><table>")
                    var renderedRows = 0
                    val iter = sheet.rowIterator()
                    while (iter.hasNext() && renderedRows < MAX_SHEET_ROWS) {
                        val row = iter.next()
                        val lastCol = minOf(row.lastCellNum.toInt().coerceAtLeast(0), MAX_SHEET_COLS)
                        if (lastCol == 0) continue
                        sb.append("<tr>")
                        for (c in 0 until lastCol) {
                            val cell = row.getCell(c)
                            val value = if (cell == null) "" else formatter.formatCellValue(cell)
                            sb.append("<td>").append(escapeHtml(value)).append("</td>")
                        }
                        sb.append("</tr>")
                        renderedRows++
                    }
                    sb.append("</table></div>")
                    if (iter.hasNext()) {
                        sb.append("<p class=\"pv-note\">仅预览前 $MAX_SHEET_ROWS 行，完整内容请下载原文件查看。</p>")
                    }
                    sb.append("</section>")
                }
            }
        }
        return if (sb.isEmpty()) "<div class=\"pv-empty\">工作簿无数据</div>" else sb.toString()
    }

    private fun renderPlainText(path: Path): String {
        val bytes = Files.newInputStream(path).use { it.readNBytes(MAX_TEXT_PREVIEW_BYTES) }
        val truncated = Files.size(path) > MAX_TEXT_PREVIEW_BYTES
        val text = String(bytes, StandardCharsets.UTF_8)
        val suffix = if (truncated) "<p class=\"pv-note\">文件较大，仅预览前 2 MB 内容。</p>" else ""
        return "<pre>${escapeHtml(text)}</pre>$suffix"
    }

    private fun escapeHtml(input: String): String = buildString(input.length) {
        input.forEach { ch ->
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }
}
