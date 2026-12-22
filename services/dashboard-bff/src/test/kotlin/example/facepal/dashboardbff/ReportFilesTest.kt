package example.facepal.dashboardbff

import example.facepal.dashboardbff.reports.PdfFile
import example.facepal.dashboardbff.reports.ReportDocument
import example.facepal.dashboardbff.reports.XlsxFile
import example.facepal.dashboardbff.support.BffTest
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

/** RP-F3 to RP-F5 (ADR-0072): a run as Excel and PDF, in English and Arabic, watermarked, hashed and kept. */
class ReportFilesTest : BffTest() {
    @Autowired lateinit var jdbc: JdbcClient

    private val rp07 =
        """{"columns":["month","channel","funding_source","currency","payments","share_of_month","credited_value"],
            "rows":[["2026-11","in_store","account","ILS","1200","0.7500","10250.40"],["2026-11","online","card","JOD","400","0.2500","99.125"],
                    ["2026-11","=cmd()","card","ILS","1",null,"1234567890123456.78"]]}"""

    private fun hash(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun sheet(xlsx: ByteArray): Element {
        val parts = HashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(xlsx)).use { z -> generateSequence { z.nextEntry }.forEach { parts[it.name] = z.readBytes() } }
        assertEquals(
            setOf(
                "[Content_Types].xml",
                "_rels/.rels",
                "xl/workbook.xml",
                "xl/_rels/workbook.xml.rels",
                "xl/styles.xml",
                "xl/worksheets/sheet1.xml",
            ),
            parts.keys,
        )
        parts.values.forEach { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(it)) }
        return DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(ByteArrayInputStream(parts.getValue("xl/worksheets/sheet1.xml"))).documentElement
    }

    private fun cell(sheet: Element, ref: String): Element? {
        val cells = sheet.getElementsByTagName("c")
        return (0 until cells.length).map { cells.item(it) as Element }.firstOrNull { it.getAttribute("r") == ref }
    }

    private fun text(pdf: ByteArray, page: Int? = null): String = Loader.loadPDF(pdf).use { doc ->
        PDFTextStripper().apply {
            page?.let {
                startPage = it
                endPage = it
            }
        }.getText(doc)
    }

    @Test
    fun `RP-F3 RP-F4 a run downloads as Excel and PDF, the same bytes every time, each with its own hash`() {
        val user = signIn("u_ops_files", "OPS")
        gateway.answer("/reports/RP-07", 200, rp07)
        val run =
            user.post(
                "/api/reports/runs",
                """{"report_id":"RP-07","from":"2026-11-01","to":"2026-11-30","time_zone":"UTC"}""",
                key = "files",
            )
                .andReturn().response.contentAsString
        val id = Regex("\"id\":\"(rpr_[0-9a-f]+)\"").find(run)!!.groupValues[1]

        for ((format, type) in listOf("xlsx" to XlsxFile.MEDIA_TYPE, "pdf" to PdfFile.MEDIA_TYPE)) {
            val first = user.get("/api/reports/runs/$id/file?format=$format&lang=en").andExpect { status { isOk() } }.andReturn().response
            assertEquals(type, first.contentType)
            assertTrue(first.getHeader("Content-Disposition")!!.contains("${id}_en.$format"))
            assertEquals(hash(first.contentAsByteArray), first.getHeader("X-Content-SHA256"))
            val again = user.get("/api/reports/runs/$id/file?format=$format&lang=en").andReturn().response
            assertArrayEquals(first.contentAsByteArray, again.contentAsByteArray, "served as stored")
        }
        assertEquals(2, jdbc.sql("SELECT count(*) FROM report_files WHERE run_id = :id").param("id", id).query(Int::class.java).single())

        val xlsx = sheet(user.get("/api/reports/runs/$id/file?format=xlsx").andReturn().response.contentAsByteArray)
        assertEquals("FacePal RP-07 Channel and funding mix", cell(xlsx, "A1")!!.textContent)
        val watermark = cell(xlsx, "A2")!!.textContent
        assertTrue(watermark.startsWith("Requested by Test u_ops_files (u_ops_files) at "), watermark)
        assertEquals(watermark, cell(xlsx, "A8")!!.textContent, "the last row too")
        assertTrue(xlsx.getElementsByTagName("oddFooter").item(0).textContent.contains("u_ops_files"), "and every printed page")
        assertEquals("Payments", cell(xlsx, "E4")!!.textContent)
        assertEquals("10250.40", cell(xlsx, "G5")!!.getElementsByTagName("v").item(0).textContent, "a number, digit for digit")
        assertEquals("inlineStr", cell(xlsx, "G7")!!.getAttribute("t"), "Excel would round 18 digits, so they stay text")
        assertEquals("=cmd()", cell(xlsx, "B7")!!.textContent)
        assertEquals("inlineStr", cell(xlsx, "B7")!!.getAttribute("t"), "text, never a formula")
        assertEquals(0, xlsx.getElementsByTagName("f").length)
        assertEquals(null, cell(xlsx, "F7"), "no value, no cell")

        val pdf = text(user.get("/api/reports/runs/$id/file?format=pdf").andReturn().response.contentAsByteArray)
        assertTrue(listOf("FacePal RP-07 Channel and funding mix", "10250.40", "Requested by Test u_ops_files").all { it in pdf }, pdf)

        val refused = signIn("u_ops_files2", "OPS")
        refused.get("/api/reports/runs/$id/file?format=pdf").andExpect { status { isNotFound() } }
        user.get("/api/reports/runs/$id/file?format=docx").andExpect { jsonPath("$.code") { value("INVALID_REQUEST") } }
        user.get("/api/reports/runs/$id/file?format=pdf&lang=fr").andExpect { jsonPath("$.code") { value("INVALID_REQUEST") } }
    }

    @Test
    fun `RP-F3 the Arabic files read from the right, with Arabic headings and joined letters`() {
        val user = signIn("u_ops_ar", "OPS")
        gateway.answer("/reports/RP-07", 200, rp07)
        val run =
            user.post("/api/reports/runs", """{"report_id":"RP-07","from":"2026-11-01","to":"2026-11-30","time_zone":"UTC"}""", key = "ar")
                .andReturn().response.contentAsString
        val id = Regex("\"id\":\"(rpr_[0-9a-f]+)\"").find(run)!!.groupValues[1]
        val xlsx = sheet(user.get("/api/reports/runs/$id/file?format=xlsx&lang=ar").andReturn().response.contentAsByteArray)
        assertEquals("1", (xlsx.getElementsByTagName("sheetView").item(0) as Element).getAttribute("rightToLeft"))
        assertTrue(cell(xlsx, "E4")!!.textContent.any { it in '\u0600'..'\u06FF' })
        val pdf = user.get("/api/reports/runs/$id/file?format=pdf&lang=ar").andReturn().response.contentAsByteArray
        assertFalse("?" in text(pdf), "the embedded font has every letter")
    }

    @Test
    fun `RP-F3 every page of a long PDF has the watermark and the headings, and nothing is cut`() {
        val long = "x".repeat(80)
        val doc =
            ReportDocument(
                "RP-32",
                "RP-32 Audit log extract",
                "2026-11-01 to 2026-11-30 (UTC)",
                "Requested by Lina (u_1) at 09:00",
                listOf("event", "object"),
                (1..400).map { listOf("row-$it", if (it == 200) "$long $long $long $long" else "obj") },
                "none",
                false,
            )
        val pdf = PdfFile.render(doc)
        val pages = Loader.loadPDF(pdf).use { it.numberOfPages }
        assertTrue(pages > 5, "$pages pages")
        (1..pages).forEach { p ->
            val t = text(pdf, p)
            assertTrue("Requested by Lina (u_1)" in t && "object" in t && "RP-32 Audit log extract" in t, "page $p: $t")
        }
        val all = text(pdf)
        (1..400).forEach { assertTrue("row-$it" in all, "row $it") }
        assertEquals(320, Regex("x+").findAll(all).filter { it.value.length > 5 }.sumOf { it.value.length })
    }

    @Test
    fun `RP-F3 mixed text is drawn in visual order and an unknown character does not stop the file`() {
        assertEquals("abc 12", PdfFile.visual("abc 12", false))
        assertEquals("\uFE8F\uFE8E\uFE91", PdfFile.visual("\u0628\u0627\u0628", true), "beh, alef, beh: joined, from the right")
        val dated = PdfFile.visual("\u0628 \u200E2026-11-30\u200E", true)
        assertEquals("2026-11-30 \uFE8F", dated, "a date marked left to right keeps its order, and the marks are not drawn")
        val doc = ReportDocument("RP-31", "RP-31 x", "p", "w", listOf("name"), listOf(listOf("\u4E2D\u6587 ok")), "none", false)
        assertTrue("?? ok" in text(PdfFile.render(doc)))
        val none = ReportDocument("RP-31", "RP-31 x", "p", "w", listOf("name"), emptyList(), "No rows for this period.", false)
        assertTrue("No rows for this period." in text(PdfFile.render(none)))
        assertEquals("No rows for this period.", cell(sheet(XlsxFile.render(none)), "A5")!!.textContent)
    }
}
