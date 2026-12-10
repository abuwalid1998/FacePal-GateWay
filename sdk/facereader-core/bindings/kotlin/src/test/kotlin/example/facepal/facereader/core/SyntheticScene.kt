package example.facepal.facereader.core

import example.facepal.facereader.CaptureHost
import java.util.Random
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * A synthetic camera for the binding tests, the twin of core/tests/scene.cpp: a skin-coloured
 * oval with eyes, a mouth, a pulse and sensor noise, and stand-in models that report where it was
 * drawn. No real face and no real model.
 */
class SyntheticScene(var identity: Int = 3, var pulse: Double = 0.006, var brightness: Double = 1.0) {
    val width = 320
    val height = 240
    private val cx = 160.0
    private val cy = 120.0
    private val rx = 55.0
    private val ry = 70.0
    private val k = rx / 40

    fun face(): DetectedFace = DetectedFace(
        (cx - rx).toFloat(),
        (cy - ry).toFloat(),
        (cx + rx).toFloat(),
        (cy + ry).toFloat(),
        0.99f,
        REFERENCE.map { (u, v) -> point(u, v) },
    )

    private fun point(u: Double, v: Double) = Point((cx + (u - 56) * k).toFloat(), (cy + (v - 66) * k).toFloat())

    fun frame(seconds: Double, rng: Random): Frame {
        val rgba = ByteArray(width * height * 4) { -1 }
        val lm = face().landmarks
        val eyeR = 0.12 * hypot((lm[1].x - lm[0].x).toDouble(), (lm[1].y - lm[0].y).toDouble())
        val p0 = point(48.0, 76.0)
        val p1 = point(64.0, 86.0)
        val wave = sin(2 * PI * 1.2 * seconds)
        val skin = doubleArrayOf(190.0, 140.0, 120.0)
        val bg = doubleArrayOf(90.0, 110.0, 140.0)
        val pbv = doubleArrayOf(0.333, 0.777, 0.535)
        val c = DoubleArray(3)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val ex = (x - cx) / rx
                val ey = (y - cy) / ry
                var flat = false
                if (ex * ex + ey * ey <= 1) {
                    val tex = (((x * 73856093) xor (y * 19349663)).toUInt() % 25u).toDouble() - 12
                    for (i in 0..2) c[i] = skin[i] * (1 + pulse * pbv[i] * wave) + tex
                    for (e in 0..1) if (hypot(x - lm[e].x.toDouble(), y - lm[e].y.toDouble()) < eyeR) c.fill(30.0)
                    if (x >= p0.x && x <= p1.x && y >= p0.y && y <= p1.y) {
                        c[0] = 16 + 32.0 * identity
                        c[1] = 200.0
                        c[2] = 50.0
                        flat = true
                    }
                } else {
                    bg.copyInto(c)
                }
                val o = (y * width + x) * 4
                for (i in 0..2) {
                    val v = if (flat) c[i] else c[i] * brightness + rng.nextGaussian() * 2.0
                    rgba[o + i] = v.roundToInt().coerceIn(0, 255).toByte()
                }
            }
        }
        val jitter = (rng.nextDouble() - 0.5) * 0.0008
        return Frame(rgba, width, height, width * 4, PixelFormat.RGBA, 1_000_000_000L + ((seconds + jitter) * 1e9).toLong())
    }

    /** Stand-in models: the detector reports the drawn face, the embedder reads the identity patch. */
    inner class Models(override val version: String = "fr-test-1.0.0", var live: Float = 0.97f, var fake: Float = 0.03f) : FaceModels {
        override val embeddingSize = 128
        override val matchScale = 14f
        override val matchOffset = 0.55f
        var detectCalls = 0

        override fun detect(frame: Frame): List<DetectedFace> {
            detectCalls++
            return listOf(face())
        }

        override fun embed(aligned: ByteArray): FloatArray {
            var r = 0.0
            var n = 0
            for (y in 78..84) {
                for (x in 50..62) {
                    r += aligned[(y * ALIGNED_SIZE + x) * 3].toInt() and 0xff
                    n++
                }
            }
            var state = ((r / n - 16) / 32).roundToInt() * -1640531535 + 12345
            return FloatArray(embeddingSize) {
                state = state * 1664525 + 1013904223
                (state ushr 8).toFloat() / (1 shl 24) * 2f - 1f
            }
        }

        override fun live(aligned: ByteArray) = live

        override fun deepfake(aligned: List<ByteArray>) = fake
    }

    /** A camera that plays this scene at 30 frames a second. */
    inner class Cam(var physical: Boolean? = true, var stopAfter: Int = Int.MAX_VALUE) : Camera {
        val hints = mutableListOf<Hint>()
        var frames = 0

        override fun open(host: CaptureHost): CameraOpen = CameraOpen.Opened(
            object : CameraSession {
                private val rng = Random(42)
                private var k = 0
                override val physical: Boolean? get() = this@Cam.physical

                override fun next(): Frame? {
                    if (k >= stopAfter || k >= 400) return null
                    frames++
                    return frame(k++ / 30.0, rng)
                }

                override fun show(hint: Hint) {
                    hints += hint
                }
            },
        )
    }

    private companion object {
        val REFERENCE =
            listOf(38.2946 to 51.6963, 73.5318 to 51.5014, 56.0252 to 71.7366, 41.5493 to 92.3655, 70.7299 to 92.2041)
    }
}

object Host : CaptureHost {
    override val language = "en"
}
