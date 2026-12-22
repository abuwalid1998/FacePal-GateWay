package example.facepal.dashboardbff.reports

import com.ibm.icu.text.ArabicShaping
import com.ibm.icu.text.Bidi
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDType0Font
import java.io.ByteArrayOutputStream
import java.util.Calendar
import java.util.TimeZone

/**
 * A report as a PDF, A4 landscape (ADR-0072): the title, period and headings on every page, and
 * the watermark with the page number at the foot of every page (RP-F3). Text is drawn with the
 * DejaVu fonts embedded in the file; Arabic is joined and put in visual order first, and an Arabic
 * report's columns run from the right. A long cell wraps, nothing is cut.
 */
object PdfFile {
    const val MEDIA_TYPE = "application/pdf"

    /** Hundreds of pages are nobody's report: a longer run is read as Excel or CSV. */
    const val MAX_ROWS = 20_000
    private const val MARGIN = 36f
    private const val PAD = 3f
    private const val FOOT = 26f
    private const val MIN_COLUMN = 24f
    private val SHAPER = ArabicShaping(ArabicShaping.LETTERS_SHAPE or ArabicShaping.TEXT_DIRECTION_LOGICAL)

    private class Face(val font: PDType0Font) {
        private val known = HashMap<Int, Boolean>()

        /** What the font can draw; a character it lacks becomes "?" rather than failing the file. */
        fun drawable(v: String): String = buildString {
            v.codePoints().forEach { c ->
                val ok = known.getOrPut(c) { runCatching { font.encode(String(Character.toChars(c))) }.isSuccess }
                if (ok) appendCodePoint(c) else append('?')
            }
        }

        fun width(v: String, size: Float) = font.getStringWidth(v) / 1000 * size
    }

    fun render(doc: ReportDocument): ByteArray = PDDocument().use { pdf ->
        val face = Face(load(pdf, "DejaVuSans.ttf"))
        val bold = Face(load(pdf, "DejaVuSans-Bold.ttf"))
        pdf.documentInformation.apply {
            title = "FacePal ${doc.title}"
            producer = "FacePal"
            creationDate = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        }
        pdf.documentCatalog.language = if (doc.rightToLeft) "ar" else "en"
        val size = PDRectangle(PDRectangle.A4.height, PDRectangle.A4.width)
        val usable = size.width - 2 * MARGIN
        val font = if (doc.headings.size > 9) 6.5f else 8f
        val widths = widths(doc, face, bold, font, usable)
        Painter(pdf, doc, face, bold, size, widths, font).run()
        ByteArrayOutputStream().also { pdf.save(it) }.toByteArray()
    }

    /** As wide as its longest cell among the first rows; shrunk together when the page is too narrow. */
    private fun widths(doc: ReportDocument, face: Face, bold: Face, font: Float, usable: Float): List<Float> {
        val want =
            doc.headings.mapIndexed { i, h ->
                fun shown(v: String?) = if (v == null) 0f else face.width(face.drawable(visual(v, false)), font)
                val cells = doc.rows.take(300).maxOfOrNull { shown(it[i]) } ?: 0f
                maxOf(cells, bold.width(bold.drawable(visual(h, false)), font).coerceAtMost(90f)) + 2 * PAD
            }
        val total = want.sum()
        if (total <= usable) return want.map { it + (usable - total) / want.size }
        // The narrow columns keep their width; the wide ones share what is left.
        val fair = usable / want.size
        val narrow = want.filter { it <= fair }.sum()
        val wide = want.filter { it > fair }.sum()
        return want.map { if (it <= fair) it else maxOf(MIN_COLUMN, it * (usable - narrow) / wide) }
    }

    private class Painter(
        private val pdf: PDDocument,
        private val doc: ReportDocument,
        private val face: Face,
        private val bold: Face,
        private val size: PDRectangle,
        private val widths: List<Float>,
        private val font: Float,
    ) {
        private val rtl = doc.rightToLeft
        private val leading = font * 1.35f
        private var stream: PDPageContentStream? = null
        private var y = 0f
        private var page = 0

        fun run() {
            next()
            if (doc.rows.isEmpty()) {
                text(face, doc.empty, 9f, y - 12f)
            } else {
                doc.rows.forEach { row(it, face, false) }
            }
            stream!!.close()
        }

        private fun next() {
            stream?.close()
            page++
            stream = PDPageContentStream(pdf, PDPage(size).also(pdf::addPage))
            val foot = "${doc.watermark}  $page"
            wrap(face, foot, 7f, size.width - 2 * MARGIN).forEachIndexed { i, l -> draw(face, l, 7f, start(face, l, 7f), FOOT - i * 9f) }
            y = size.height - MARGIN
            text(bold, "FacePal ${doc.title}", 11f, y - 11f)
            text(face, doc.period, 8f, y - 24f)
            y -= 34f
            row(doc.headings, bold, true)
        }

        private fun row(cells: List<String?>, f: Face, heading: Boolean) {
            val lines = cells.mapIndexed { i, v -> if (v.isNullOrEmpty()) emptyList() else wrap(f, v, font, widths[i] - 2 * PAD) }
            val height = maxOf(1, lines.maxOf { it.size }) * leading + 2 * PAD
            if (!heading && y - height < FOOT + 12f) next()
            val s = stream!!
            if (heading) {
                s.setNonStrokingColor(0.91f, 0.93f, 0.96f)
                s.addRect(MARGIN, y - height, size.width - 2 * MARGIN, height)
                s.fill()
                s.setNonStrokingColor(0f, 0f, 0f)
            }
            var x = if (rtl) size.width - MARGIN else MARGIN
            lines.forEachIndexed { i, cell ->
                cell.forEachIndexed { n, l ->
                    val at = if (rtl) x - PAD - f.width(l, font) else x + PAD
                    draw(f, l, font, at, y - PAD - font - n * leading)
                }
                x += if (rtl) -widths[i] else widths[i]
            }
            y -= height
            s.setStrokingColor(0.8f, 0.83f, 0.87f)
            s.setLineWidth(0.4f)
            s.moveTo(MARGIN, y)
            s.lineTo(size.width - MARGIN, y)
            s.stroke()
        }

        private fun text(f: Face, v: String, at: Float, baseline: Float) {
            val l = f.drawable(visual(v, rtl))
            draw(f, l, at, start(f, l, at), baseline)
        }

        private fun start(f: Face, l: String, at: Float) = if (rtl) size.width - MARGIN - f.width(l, at) else MARGIN

        /** [l] is already in visual order. */
        private fun draw(f: Face, l: String, at: Float, x: Float, baseline: Float) {
            stream!!.apply {
                beginText()
                setFont(f.font, at)
                newLineAtOffset(x, baseline)
                showText(l)
                endText()
            }
        }

        /** Lines in visual order: broken at spaces, or inside a word longer than the line. */
        private fun wrap(f: Face, v: String, at: Float, width: Float): List<String> {
            val out = ArrayList<String>()
            fun shown(s: String) = f.drawable(visual(s, rtl))
            fun fits(s: String) = f.width(shown(s), at) <= width
            var line = ""
            v.split(' ').forEach { word ->
                val joined = if (line.isEmpty()) word else "$line $word"
                if (fits(joined)) {
                    line = joined
                    return@forEach
                }
                if (line.isNotEmpty()) out += shown(line)
                var rest = word
                while (rest.length > 1 && !fits(rest)) {
                    var n = rest.length - 1
                    while (n > 1 && !fits(rest.take(n))) n--
                    out += shown(rest.take(n))
                    rest = rest.drop(n)
                }
                line = rest
            }
            if (line.isNotEmpty()) out += shown(line)
            return out
        }
    }

    /** The characters as they are drawn from left to right: Arabic letters joined, runs in visual order. */
    fun visual(v: String, rtl: Boolean): String {
        val clean = v.map { if (it.isISOControl()) ' ' else it }.joinToString("")
        if (!rtl && clean.none { it.code in 0x0590..0x08FF || it.code in 0xFB1D..0xFEFC }) return clean
        val level = if (rtl) Bidi.LEVEL_DEFAULT_RTL else Bidi.LEVEL_DEFAULT_LTR
        return Bidi(SHAPER.shape(clean), level.toInt()).writeReordered(Bidi.DO_MIRRORING.toInt() or Bidi.REMOVE_BIDI_CONTROLS.toInt())
    }

    private fun load(pdf: PDDocument, name: String) =
        PdfFile::class.java.getResourceAsStream("/fonts/$name")!!.use { PDType0Font.load(pdf, it, true) }
}
