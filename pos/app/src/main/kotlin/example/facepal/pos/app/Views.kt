package example.facepal.pos.app

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.widget.Button
import android.widget.TextView
import example.facepal.pos.QrMatrix

/** The QR with its four-module quiet zone, [scale] pixels a module, drawn without smoothing. */
fun QrMatrix.toBitmap(scale: Int = 8): Bitmap {
    val q = 4
    val side = (size + 2 * q) * scale
    val px = IntArray(side * side) { Color.WHITE }
    for (y in 0 until size) {
        for (x in 0 until size) {
            if (!this[x, y]) continue
            for (dy in 0 until scale) {
                val row = ((y + q) * scale + dy) * side
                for (dx in 0 until scale) px[row + (x + q) * scale + dx] = Color.BLACK
            }
        }
    }
    return Bitmap.createBitmap(px, side, side, Bitmap.Config.ARGB_8888)
}

fun Activity.button(text: String, tag: String, onClick: () -> Unit) = Button(this).apply {
    this.text = text
    this.tag = tag
    setOnClickListener { onClick() }
}

fun Activity.label(tag: String, size: Float = 16f, bold: Boolean = false) = TextView(this).apply {
    this.tag = tag
    textSize = size
    if (bold) typeface = Typeface.DEFAULT_BOLD
}

/** The slip on screen in a monospaced face, as the printer would print it. */
fun Activity.slipView(tag: String) = TextView(this).apply {
    this.tag = tag
    typeface = Typeface.MONOSPACE
    textSize = 12f
    visibility = View.GONE
}
