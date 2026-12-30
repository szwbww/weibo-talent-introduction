package com.weibo.talentintroduction.enterprise.service

import com.weibo.talentintroduction.enterprise.domain.EnterpriseCooperationStatus
import com.weibo.talentintroduction.enterprise.domain.EnterpriseImportRow
import com.weibo.talentintroduction.enterprise.domain.EnterpriseView
import com.weibo.talentintroduction.enterprise.domain.WordCloudCategory
import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.HorizontalAlignment
import org.apache.poi.ss.usermodel.IndexedColors
import org.apache.poi.ss.usermodel.Row
import org.apache.poi.ss.usermodel.VerticalAlignment
import org.apache.poi.ss.usermodel.WorkbookFactory
import org.apache.poi.xssf.usermodel.XSSFCellStyle
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.springframework.stereotype.Component
import java.io.ByteArrayOutputStream
import java.io.InputStream

@Component
class EnterpriseExcelService {

    companion object {
        private val EXPORT_HEADERS = listOf(
            "序号", "企业名称", "省", "市", "区", "板块/区镇",
            "标签", "研发方向词云", "企业突出点词云", "配合状态",
            "备注", "研发/产业方向摘要", "企业简介", "来源批次"
        )
        private val TEMPLATE_HEADERS = listOf(
            "企业名称", "省", "市", "区", "板块/区镇",
            "标签", "研发方向词云", "企业突出点词云", "配合状态",
            "备注", "研发/产业方向摘要", "企业简介"
        )
        private val SPLIT_TOKENS = Regex("[,，、;；|]+")
    }

    fun export(items: List<EnterpriseView>): ByteArray {
        XSSFWorkbook().use { wb ->
            val sheet = wb.createSheet("企业库列表")
            val headerStyle = createHeaderStyle(wb)
            val bodyStyle = createBodyStyle(wb, HorizontalAlignment.LEFT)
            val numStyle = createBodyStyle(wb, HorizontalAlignment.CENTER)

            val hRow = sheet.createRow(0)
            EXPORT_HEADERS.forEachIndexed { idx, title ->
                hRow.createCell(idx).apply {
                    setCellValue(title)
                    cellStyle = headerStyle
                }
            }

            items.forEachIndexed { idx, item ->
                val r = sheet.createRow(idx + 1)
                val rdTerms = item.wordCloud.filter { it.category == WordCloudCategory.RD }.joinToString("、") { it.term }
                val hlTerms = item.wordCloud.filter { it.category == WordCloudCategory.HIGHLIGHT }.joinToString("、") { it.term }
                val values = listOf<Any>(
                    idx + 1,
                    item.name,
                    item.province,
                    item.city,
                    item.district,
                    item.zone,
                    item.tags.joinToString("、"),
                    rdTerms,
                    hlTerms,
                    item.cooperationStatusLabel,
                    item.remark,
                    item.rdSummary,
                    item.profile,
                    item.sourceBatch
                )
                values.forEachIndexed { c, v ->
                    r.createCell(c).apply {
                        if (v is Number) {
                            setCellValue(v.toDouble())
                            cellStyle = numStyle
                        } else {
                            setCellValue(v.toString())
                            cellStyle = bodyStyle
                        }
                    }
                }
            }

            val widths = intArrayOf(8, 34, 10, 10, 12, 14, 20, 34, 28, 12, 36, 34, 48, 20)
            widths.forEachIndexed { idx, w -> sheet.setColumnWidth(idx, w * 256) }

            val out = ByteArrayOutputStream()
            wb.write(out)
            return out.toByteArray()
        }
    }

    fun exportTemplate(): ByteArray {
        XSSFWorkbook().use { wb ->
            val sheet = wb.createSheet("企业导入模板")
            val headerStyle = createHeaderStyle(wb)
            val bodyStyle = createBodyStyle(wb, HorizontalAlignment.LEFT)

            val hRow = sheet.createRow(0)
            TEMPLATE_HEADERS.forEachIndexed { idx, title ->
                hRow.createCell(idx).apply {
                    setCellValue(title)
                    cellStyle = headerStyle
                }
            }

            val sample = listOf(
                "示例半导体材料股份有限公司",
                "江苏省",
                "苏州市",
                "昆山市",
                "千灯镇",
                "愿意配合、半导体",
                "光刻胶、半导体电镀液、电子化学品",
                "科创板上市、国产替代",
                "正常配合",
                "可按需对接海外博士研发专家",
                "半导体电镀液与光刻胶研发制造",
                "专注于半导体关键电子化学品研发与生产。"
            )
            val sRow = sheet.createRow(1)
            sample.forEachIndexed { idx, v ->
                sRow.createCell(idx).apply {
                    setCellValue(v)
                    cellStyle = bodyStyle
                }
            }

            val widths = intArrayOf(30, 10, 10, 12, 14, 22, 32, 26, 12, 30, 30, 44)
            widths.forEachIndexed { idx, w -> sheet.setColumnWidth(idx, w * 256) }

            val out = ByteArrayOutputStream()
            wb.write(out)
            return out.toByteArray()
        }
    }

    fun parseImport(inputStream: InputStream): List<EnterpriseImportRow> {
        WorkbookFactory.create(inputStream).use { wb ->
            val sheet = wb.getSheetAt(0) ?: return emptyList()
            val formatter = DataFormatter()
            var headerRowIndex = -1
            var colMap: Map<String, Int> = emptyMap()

            for (r in 0..minOf(sheet.lastRowNum, 5)) {
                val row = sheet.getRow(r) ?: continue
                val map = detectHeaderColumns(row, formatter)
                if (map.containsKey("name")) {
                    headerRowIndex = r
                    colMap = map
                    break
                }
            }
            if (headerRowIndex < 0) {
                throw IllegalArgumentException("未在表格前 6 行识别到「企业名称 / 公司名称 / 单位名称」列")
            }

            val results = mutableListOf<EnterpriseImportRow>()
            for (r in (headerRowIndex + 1)..sheet.lastRowNum) {
                val row = sheet.getRow(r) ?: continue
                fun cellText(key: String): String {
                    val idx = colMap[key] ?: return ""
                    val cell = row.getCell(idx) ?: return ""
                    return formatter.formatCellValue(cell).trim()
                }
                val name = cellText("name").lineSequence().firstOrNull()?.trim().orEmpty()
                if (name.isBlank()) continue

                results.add(
                    EnterpriseImportRow(
                        name = name,
                        province = cellText("province").ifBlank { "江苏省" },
                        city = cellText("city"),
                        district = cellText("district"),
                        zone = cellText("zone"),
                        tags = splitList(cellText("tags")),
                        rdTerms = splitList(cellText("rdTerms")),
                        highlightTerms = splitList(cellText("highlightTerms")),
                        cooperationStatus = EnterpriseCooperationStatus.fromNullable(cellText("cooperationStatus")),
                        remark = cellText("remark"),
                        rdSummary = cellText("rdSummary"),
                        profile = cellText("profile")
                    )
                )
            }
            return results
        }
    }

    private fun detectHeaderColumns(row: Row, formatter: DataFormatter): Map<String, Int> {
        val map = mutableMapOf<String, Int>()
        for (c in 0 until row.lastCellNum) {
            val cell = row.getCell(c) ?: continue
            val h = formatter.formatCellValue(cell).trim().replace(Regex("\\s+"), "")
            if (h.isBlank()) continue
            when {
                h.contains("企业名称") || h.contains("公司名称") || h.contains("单位名称") -> map.putIfAbsent("name", c)
                h == "省" || h == "省份" -> map.putIfAbsent("province", c)
                h == "市" || h == "城市" -> map.putIfAbsent("city", c)
                h == "区" || h == "区/县" || h == "区县" || h == "区域" -> map.putIfAbsent("district", c)
                h.contains("板块") || h.contains("区镇") || h.contains("园区") -> map.putIfAbsent("zone", c)
                h.contains("标签") -> map.putIfAbsent("tags", c)
                h.contains("研发方向词云") || h.contains("研发词云") -> map.putIfAbsent("rdTerms", c)
                h.contains("突出点词云") || h.contains("亮点词云") -> map.putIfAbsent("highlightTerms", c)
                h.contains("配合状态") || h.contains("配合度") -> map.putIfAbsent("cooperationStatus", c)
                h.contains("备注") || h.contains("其他情况") -> map.putIfAbsent("remark", c)
                h.contains("产业方向") || h.contains("研发方向") || h.contains("研究方向") -> map.putIfAbsent("rdSummary", c)
                h.contains("简介") -> map.putIfAbsent("profile", c)
            }
        }
        return map
    }

    private fun splitList(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        return raw.split(SPLIT_TOKENS)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
    }

    private fun createHeaderStyle(wb: XSSFWorkbook): XSSFCellStyle = wb.createCellStyle().apply {
        val font = wb.createFont().apply {
            bold = true
            fontHeightInPoints = 11
        }
        setFont(font)
        fillForegroundColor = IndexedColors.GREY_25_PERCENT.index
        fillPattern = FillPatternType.SOLID_FOREGROUND
        alignment = HorizontalAlignment.CENTER
        verticalAlignment = VerticalAlignment.CENTER
        applyThinBorder(this)
    }

    private fun createBodyStyle(wb: XSSFWorkbook, align: HorizontalAlignment): XSSFCellStyle = wb.createCellStyle().apply {
        alignment = align
        verticalAlignment = VerticalAlignment.CENTER
        applyThinBorder(this)
    }

    private fun applyThinBorder(style: XSSFCellStyle) {
        style.borderTop = BorderStyle.THIN
        style.borderBottom = BorderStyle.THIN
        style.borderLeft = BorderStyle.THIN
        style.borderRight = BorderStyle.THIN
    }
}
