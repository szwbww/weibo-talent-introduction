package com.weibo.talentintroduction.settlement.service

import com.weibo.talentintroduction.settlement.domain.SettlementPeriodWindow
import com.weibo.talentintroduction.settlement.domain.SettlementStatementView
import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.HorizontalAlignment
import org.apache.poi.ss.usermodel.IndexedColors
import org.apache.poi.ss.usermodel.VerticalAlignment
import org.apache.poi.xssf.usermodel.XSSFCellStyle
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.springframework.stereotype.Component
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.format.DateTimeFormatter

@Component
class SettlementExcelExporter {
    companion object {
        private val BEIJING_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    }

    fun export(view: SettlementStatementView, exportedAt: Instant = Instant.now()): ByteArray {
        val workbook = XSSFWorkbook()
        workbook.use { wb ->
            val headerStyle = createHeaderStyle(wb)
            val bodyStyle = createBodyStyle(wb, HorizontalAlignment.LEFT)
            val numStyle = createBodyStyle(wb, HorizontalAlignment.RIGHT)
            val boldStyle = createBoldStyle(wb, HorizontalAlignment.LEFT)
            val boldNumStyle = createBoldStyle(wb, HorizontalAlignment.RIGHT)

            writeSummarySheet(wb, view, exportedAt, headerStyle, bodyStyle, numStyle, boldStyle, boldNumStyle)
            writeMeetingsSheet(wb, view, headerStyle, bodyStyle, numStyle, boldStyle, boldNumStyle)
            writeMaterialsSheet(wb, view, headerStyle, bodyStyle, numStyle, boldStyle, boldNumStyle)

            val out = ByteArrayOutputStream()
            wb.write(out)
            return out.toByteArray()
        }
    }

    private fun writeSummarySheet(
        wb: XSSFWorkbook,
        view: SettlementStatementView,
        exportedAt: Instant,
        headerStyle: XSSFCellStyle,
        bodyStyle: XSSFCellStyle,
        numStyle: XSSFCellStyle,
        boldStyle: XSSFCellStyle,
        boldNumStyle: XSSFCellStyle
    ) {
        val sheet = wb.createSheet("结算汇总")
        val header = sheet.createRow(0)
        listOf("项目", "内容 / 金额").forEachIndexed { idx, title ->
            header.createCell(idx).apply {
                setCellValue(title)
                cellStyle = headerStyle
            }
        }

        val rows: List<Pair<String, Any>> = listOf(
            "结算员工" to "${view.roleDisplayName} (${view.roleCode})",
            "结算周期" to view.periodLabel,
            "周期类型" to if (view.periodType == "MONTHLY") "按月" else "按周",
            "账单状态" to view.statusLabel,
            "有效会议场次" to view.meetingCount,
            "会议费单价 (元/场)" to view.meetingUnitFee,
            "会议费小计 (元)" to view.meetingTotal,
            "材料提成计费人数" to view.materialCount,
            "材料提成小计 (元)" to view.materialTotal,
            "应付总额 (元)" to view.grandTotal,
            "本期顺延条数" to view.rolloverCount,
            "确认人 / 时间" to listOfNotNull(view.confirmedBy, view.confirmedAt).joinToString(" / ").ifBlank { "-" },
            "打款人 / 时间" to listOfNotNull(view.paidBy, view.paidAt).joinToString(" / ").ifBlank { "-" },
            "账单备注" to (view.note ?: "-"),
            "导出时间 (北京时间)" to exportedAt.atZone(SettlementPeriodWindow.BEIJING).format(BEIJING_FMT)
        )

        rows.forEachIndexed { i, (label, value) ->
            val r = sheet.createRow(i + 1)
            val isTotal = label == "应付总额 (元)"
            r.createCell(0).apply {
                setCellValue(label)
                cellStyle = if (isTotal) boldStyle else bodyStyle
            }
            r.createCell(1).apply {
                if (value is Number) {
                    setCellValue(value.toDouble())
                    cellStyle = if (isTotal) boldNumStyle else numStyle
                } else {
                    setCellValue(value.toString())
                    cellStyle = if (isTotal) boldStyle else bodyStyle
                }
            }
        }

        sheet.setColumnWidth(0, 26 * 256)
        sheet.setColumnWidth(1, 44 * 256)
    }

    private fun writeMeetingsSheet(
        wb: XSSFWorkbook,
        view: SettlementStatementView,
        headerStyle: XSSFCellStyle,
        bodyStyle: XSSFCellStyle,
        numStyle: XSSFCellStyle,
        boldStyle: XSSFCellStyle,
        boldNumStyle: XSSFCellStyle
    ) {
        val sheet = wb.createSheet("会议费明细")
        val headers = listOf("序号", "专家姓名", "专家邮箱", "会议时间 (北京时间)", "是否有纪要", "顺延来源", "计费状态", "单价 (元)", "应付金额 (元)", "备注")
        val hRow = sheet.createRow(0)
        headers.forEachIndexed { idx, title ->
            hRow.createCell(idx).apply {
                setCellValue(title)
                cellStyle = headerStyle
            }
        }

        view.meetings.forEachIndexed { i, item ->
            val r = sheet.createRow(i + 1)
            r.createCell(0).apply { setCellValue((i + 1).toDouble()); cellStyle = numStyle }
            r.createCell(1).apply { setCellValue(item.expertName); cellStyle = bodyStyle }
            r.createCell(2).apply { setCellValue(item.expertEmail); cellStyle = bodyStyle }
            r.createCell(3).apply { setCellValue("${item.meetingStartsAtBeijing} ~ ${item.meetingEndsAtBeijing.takeLast(5)}"); cellStyle = bodyStyle }
            r.createCell(4).apply { setCellValue(if (item.hasMeetingMinutes) "有纪要" else "无"); cellStyle = bodyStyle }
            r.createCell(5).apply { setCellValue(item.rolledOverFromPeriod ?: "-"); cellStyle = bodyStyle }
            r.createCell(6).apply { setCellValue(item.decisionLabel); cellStyle = bodyStyle }
            r.createCell(7).apply { setCellValue(item.unitFee.toDouble()); cellStyle = numStyle }
            r.createCell(8).apply { setCellValue(item.payableAmount.toDouble()); cellStyle = numStyle }
            r.createCell(9).apply { setCellValue(item.note ?: ""); cellStyle = bodyStyle }
        }

        val totalRow = sheet.createRow(view.meetings.size + 1)
        totalRow.createCell(0).apply { setCellValue("合计"); cellStyle = boldStyle }
        for (c in 1..7) totalRow.createCell(c).apply { cellStyle = boldStyle }
        totalRow.createCell(6).apply { setCellValue("有效 ${view.meetingCount} 场"); cellStyle = boldStyle }
        totalRow.createCell(8).apply { setCellValue(view.meetingTotal.toDouble()); cellStyle = boldNumStyle }
        totalRow.createCell(9).apply { cellStyle = boldStyle }

        val widths = intArrayOf(8, 20, 30, 26, 12, 14, 14, 12, 14, 30)
        widths.forEachIndexed { idx, w -> sheet.setColumnWidth(idx, w * 256) }
    }

    private fun writeMaterialsSheet(
        wb: XSSFWorkbook,
        view: SettlementStatementView,
        headerStyle: XSSFCellStyle,
        bodyStyle: XSSFCellStyle,
        numStyle: XSSFCellStyle,
        boldStyle: XSSFCellStyle,
        boldNumStyle: XSSFCellStyle
    ) {
        val sheet = wb.createSheet("材料提成明细")
        val headers = listOf(
            "序号", "专家姓名", "专家邮箱", "是否开过会", "已提交材料",
            "参考档位", "确认档位", "档位总额 (元)", "历史已结 (元)",
            "顺延来源", "本期状态", "本期应付 (元)", "备注"
        )
        val hRow = sheet.createRow(0)
        headers.forEachIndexed { idx, title ->
            hRow.createCell(idx).apply {
                setCellValue(title)
                cellStyle = headerStyle
            }
        }

        view.materials.forEachIndexed { i, item ->
            val r = sheet.createRow(i + 1)
            r.createCell(0).apply { setCellValue((i + 1).toDouble()); cellStyle = numStyle }
            r.createCell(1).apply { setCellValue(item.expertName); cellStyle = bodyStyle }
            r.createCell(2).apply { setCellValue(item.expertEmail); cellStyle = bodyStyle }
            r.createCell(3).apply { setCellValue(if (item.hasMeeting) "已开会" else "未开会"); cellStyle = bodyStyle }
            r.createCell(4).apply { setCellValue(item.materialLabels.joinToString("、").ifBlank { "-" }); cellStyle = bodyStyle }
            r.createCell(5).apply { setCellValue(item.suggestedTierLabel); cellStyle = bodyStyle }
            r.createCell(6).apply { setCellValue(item.confirmedTierLabel); cellStyle = bodyStyle }
            r.createCell(7).apply { setCellValue(item.tierAmount.toDouble()); cellStyle = numStyle }
            r.createCell(8).apply { setCellValue(item.previouslySettledAmount.toDouble()); cellStyle = numStyle }
            r.createCell(9).apply { setCellValue(item.rolledOverFromPeriod ?: "-"); cellStyle = bodyStyle }
            r.createCell(10).apply { setCellValue(if (item.included) "计入本期" else "排除顺延"); cellStyle = bodyStyle }
            r.createCell(11).apply { setCellValue(item.payableAmount.toDouble()); cellStyle = numStyle }
            r.createCell(12).apply { setCellValue(item.note ?: ""); cellStyle = bodyStyle }
        }

        val totalRow = sheet.createRow(view.materials.size + 1)
        totalRow.createCell(0).apply { setCellValue("合计"); cellStyle = boldStyle }
        for (c in 1..10) totalRow.createCell(c).apply { cellStyle = boldStyle }
        totalRow.createCell(10).apply { setCellValue("计费 ${view.materialCount} 人"); cellStyle = boldStyle }
        totalRow.createCell(11).apply { setCellValue(view.materialTotal.toDouble()); cellStyle = boldNumStyle }
        totalRow.createCell(12).apply { cellStyle = boldStyle }

        val widths = intArrayOf(8, 20, 30, 12, 34, 20, 20, 14, 14, 14, 12, 14, 30)
        widths.forEachIndexed { idx, w -> sheet.setColumnWidth(idx, w * 256) }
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

    private fun createBoldStyle(wb: XSSFWorkbook, align: HorizontalAlignment): XSSFCellStyle = wb.createCellStyle().apply {
        val font = wb.createFont().apply { bold = true }
        setFont(font)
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
