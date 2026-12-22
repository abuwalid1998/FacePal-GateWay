package example.facepal.dashboardbff.reports

import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A report as an Excel workbook (Office Open XML), one sheet (ADR-0072). Written by hand: a sheet
 * of text and numbers needs six small files, and nothing here can carry a macro, a link or a
 * formula. The watermark is the second row, the last row, and the foot of every printed page
 * (RP-F3). A whole or decimal number of up to 15 digits is a number cell, written digit for digit;
 * a longer one stays text, because Excel would round it.
 */
object XlsxFile {
    const val MEDIA_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    private val NUMBER = Regex("^-?(0|[1-9][0-9]*)(\\.([0-9]+))?$")

    fun render(doc: ReportDocument): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun add(name: String, xml: String) {
                zip.putNextEntry(ZipEntry(name).apply { timeLocal = LocalDateTime.of(1980, 1, 1, 0, 0) })
                zip.write("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n$xml".toByteArray())
                zip.closeEntry()
            }
            add(
                "[Content_Types].xml",
                """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""" +
                    """<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>""" +
                    """<Default Extension="xml" ContentType="application/xml"/>""" +
                    """<Override PartName="/xl/workbook.xml" ContentType="$SPREADSHEET.sheet.main+xml"/>""" +
                    """<Override PartName="/xl/styles.xml" ContentType="$SPREADSHEET.styles+xml"/>""" +
                    """<Override PartName="/xl/worksheets/sheet1.xml" ContentType="$SPREADSHEET.worksheet+xml"/></Types>""",
            )
            add(
                "_rels/.rels",
                """<Relationships xmlns="$PACKAGE_RELS"><Relationship Id="rId1" Type="$RELS/officeDocument" Target="xl/workbook.xml"/>""" +
                    "</Relationships>",
            )
            add(
                "xl/_rels/workbook.xml.rels",
                """<Relationships xmlns="$PACKAGE_RELS"><Relationship Id="rId1" Type="$RELS/worksheet" Target="worksheets/sheet1.xml"/>""" +
                    """<Relationship Id="rId2" Type="$RELS/styles" Target="styles.xml"/></Relationships>""",
            )
            add(
                "xl/workbook.xml",
                """<workbook xmlns="$MAIN" xmlns:r="$RELS"><sheets><sheet name="${doc.reportId}" sheetId="1" r:id="rId1"/></sheets>""" +
                    """<definedNames><definedName name="_xlnm.Print_Titles" localSheetId="0">""" +
                    "'${doc.reportId}'!${'$'}4:${'$'}4</definedName>" +
                    "</definedNames></workbook>",
            )
            add("xl/styles.xml", STYLES)
            add("xl/worksheets/sheet1.xml", sheet(doc))
        }
        return out.toByteArray()
    }

    private fun sheet(doc: ReportDocument): String {
        val b = StringBuilder()
        var row = 0
        fun line(cells: List<String?>, style: Int?, numbers: Boolean = false) {
            row++
            b.append("<row r=\"").append(row).append("\">")
            cells.forEachIndexed { i, v -> if (v != null) cell(b, ref(i, row), v, style, numbers) }
            b.append("</row>")
        }
        line(listOf("FacePal ${doc.title}"), BOLD)
        line(listOf(doc.watermark), null)
        line(listOf(doc.period), null)
        line(doc.headings, HEAD)
        doc.rows.forEach { line(it, null, numbers = true) }
        if (doc.rows.isEmpty()) line(listOf(doc.empty), null)
        line(listOf(doc.watermark), null)

        val rtl = if (doc.rightToLeft) " rightToLeft=\"1\"" else ""
        val widths =
            doc.headings.mapIndexed { i, h ->
                val longest = maxOf(h.length, doc.rows.take(500).maxOfOrNull { it[i]?.length ?: 0 } ?: 0)
                """<col min="${i + 1}" max="${i + 1}" width="${(longest + 2).coerceIn(8, 60)}" customWidth="1"/>"""
            }.joinToString("")
        // In a page's foot & is a code, so a literal one is doubled; Excel takes 255 characters.
        val foot = xml(doc.watermark.replace("&", "&&").take(240))
        return """<worksheet xmlns="$MAIN"><sheetPr><pageSetUpPr fitToPage="1"/></sheetPr>""" +
            """<sheetViews><sheetView workbookViewId="0"$rtl>""" +
            """<pane ySplit="4" topLeftCell="A5" activePane="bottomLeft" state="frozen"/></sheetView></sheetViews>""" +
            "<cols>$widths</cols><sheetData>$b</sheetData>" +
            """<pageSetup paperSize="9" orientation="landscape" fitToWidth="1" fitToHeight="0"/>""" +
            "<headerFooter><oddFooter>&amp;C$foot</oddFooter></headerFooter></worksheet>"
    }

    private fun cell(b: StringBuilder, ref: String, v: String, style: Int?, numbers: Boolean) {
        val m = if (numbers && v.count(Char::isDigit) <= 15) NUMBER.matchEntire(v) else null
        if (m != null) {
            val s = when (m.groupValues[3].length) {
                0 -> WHOLE
                in 1..2 -> TWO
                3 -> THREE
                else -> FOUR
            }
            b.append("<c r=\"").append(ref).append("\" s=\"").append(s).append("\"><v>").append(v).append("</v></c>")
        } else {
            b.append("<c r=\"").append(ref).append("\" t=\"inlineStr\"").append(if (style != null) " s=\"$style\"" else "")
            b.append("><is><t xml:space=\"preserve\">").append(xml(v)).append("</t></is></c>")
        }
    }

    private fun ref(column: Int, row: Int): String {
        var n = column + 1
        var letters = ""
        while (n > 0) {
            letters = ('A' + (n - 1) % 26) + letters
            n = (n - 1) / 26
        }
        return letters + row
    }

    /** Escaped for XML 1.0, without the control characters it cannot hold. */
    private fun xml(v: String): String = v.filter { it >= ' ' || it in "\t\n\r" }
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private const val MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    private const val RELS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val PACKAGE_RELS = "http://schemas.openxmlformats.org/package/2006/relationships"
    private const val SPREADSHEET = "application/vnd.openxmlformats-officedocument.spreadsheetml"
    private const val BOLD = 1
    private const val HEAD = 2
    private const val WHOLE = 3
    private const val TWO = 4
    private const val THREE = 5
    private const val FOUR = 6
    private const val STYLES =
        """<styleSheet xmlns="$MAIN"><numFmts count="2"><numFmt numFmtId="164" formatCode="#,##0.000"/>""" +
            """<numFmt numFmtId="165" formatCode="0.0000"/></numFmts><fonts count="2"><font><sz val="11"/><name val="Calibri"/></font>""" +
            """<font><b/><sz val="11"/><name val="Calibri"/></font></fonts>""" +
            """<fills count="3"><fill><patternFill patternType="none"/></fill>""" +
            """<fill><patternFill patternType="gray125"/></fill>""" +
            """<fill><patternFill patternType="solid"><fgColor rgb="FFE8EEF4"/></patternFill>""" +
            """</fill></fills><borders count="1"><border/></borders><cellStyleXfs count="1"><xf/></cellStyleXfs><cellXfs count="7">""" +
            """<xf xfId="0"/><xf xfId="0" fontId="1" applyFont="1"/><xf xfId="0" fontId="1" fillId="2" applyFont="1" applyFill="1"/>""" +
            """<xf xfId="0" numFmtId="1" applyNumberFormat="1"/><xf xfId="0" numFmtId="4" applyNumberFormat="1"/>""" +
            """<xf xfId="0" numFmtId="164" applyNumberFormat="1"/><xf xfId="0" numFmtId="165" applyNumberFormat="1"/></cellXfs></styleSheet>"""
}
