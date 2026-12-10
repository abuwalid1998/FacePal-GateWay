package example.facepal.facereader.core

import example.facepal.facereader.CameraIntegrity
import example.facepal.facereader.CaptureHost
import example.facepal.facereader.FaceCheckResult
import example.facepal.facereader.FaceReader
import example.facepal.facereader.FailureReason
import example.facepal.facereader.LivenessEvidence
import example.facepal.facereader.UnavailableReason

/**
 * The real FaceReader: the C++ core (sdk/facereader-core/core) through JNI.
 *
 * [models] is null when no model package passed [ModelPackage.open]: every check is then
 * Unavailable(MODEL_INVALID) and the SDK offers the bank's fallback. Thresholds come from the
 * bank's signed SDK settings; the core never goes below its built-in floors. One check at a time.
 */
class NativeFaceReader(
    private val models: FaceModels?,
    private val vault: TemplateVault,
    private val camera: Camera,
    settings: Settings = Settings(),
) : FaceReader,
    AutoCloseable {
    data class Settings(
        val captureMs: Int = 1200,
        val timeoutMs: Int = 8000,
        val minMatch: Float = 0.90f,
        val minLiveness: Float = 0.90f,
        val minRppg: Float = 0.60f,
        val maxDeepfake: Float = 0.10f,
    )

    override val modelVersion: String = models?.version ?: "none"

    private val callbacks = Callbacks(models, vault)
    private var handle: Long =
        Native.create(
            callbacks,
            models != null,
            models?.version ?: "",
            models?.embeddingSize ?: 0,
            models?.matchScale ?: 0f,
            models?.matchOffset ?: 0f,
            intArrayOf(settings.captureMs, settings.timeoutMs),
            floatArrayOf(settings.minMatch, settings.minLiveness, settings.minRppg, settings.maxDeepfake),
        ).also { check(it != 0L) { "the FaceReader core did not start" } }

    override fun enrol(host: CaptureHost): FaceCheckResult = check(host, ENROL, false)

    override fun verify(host: CaptureHost, stepUp: Boolean): FaceCheckResult = check(host, VERIFY, stepUp)

    @Synchronized
    override fun hasTemplate(): Boolean = Native.hasTemplate(live())

    @Synchronized
    override fun deleteTemplate() {
        check(Native.deleteTemplate(live()) == 0) { "the template could not be erased" }
    }

    @Synchronized
    override fun close() {
        if (handle != 0L) Native.destroy(handle)
        handle = 0L
    }

    private fun live(): Long = handle.also { check(it != 0L) { "the reader is closed" } }

    @Synchronized
    private fun check(host: CaptureHost, mode: Int, stepUp: Boolean): FaceCheckResult {
        val h = live()
        val session =
            when (val opened = camera.open(host)) {
                CameraOpen.NoCamera -> return FaceCheckResult.Unavailable(UnavailableReason.NO_CAMERA)
                CameraOpen.PermissionDenied -> return FaceCheckResult.Unavailable(UnavailableReason.PERMISSION_DENIED)
                is CameraOpen.Opened -> opened.session
            }
        session.use { s ->
            val physical =
                when (s.physical) {
                    true -> 1
                    false -> 0
                    null -> -1
                }
            var status = Native.begin(h, mode, stepUp, physical)
            while (status != DONE) {
                val frame = s.next()
                if (frame == null) {
                    Native.cancel(h)
                    break
                }
                status =
                    Native.push(h, frame, frame.data, frame.width, frame.height, frame.stride, frame.format.code, frame.timestampNs)
                s.show(HINTS.getOrElse(status) { Hint.NONE })
            }
        }
        val ints = IntArray(4)
        val scores = FloatArray(4)
        val durations = LongArray(5)
        val checkId = Native.finish(h, ints, scores, durations) ?: error("no check to finish")
        return result(checkId, ints, scores, durations)
    }

    private fun result(checkId: String, ints: IntArray, scores: FloatArray, durations: LongArray): FaceCheckResult {
        val (outcome, reason, hasEvidence, integrity) = ints
        val evidence =
            if (hasEvidence == 1) {
                LivenessEvidence(
                    checkId = checkId,
                    match = exact(scores[0]),
                    liveness = exact(scores[1]),
                    rppg = exact(scores[2]),
                    deepfake = exact(scores[3]),
                    cameraIntegrity =
                    when (integrity) {
                        0 -> CameraIntegrity.REAL
                        1 -> CameraIntegrity.VIRTUAL
                        else -> CameraIntegrity.UNKNOWN
                    },
                    modelVersion = modelVersion,
                    durationsMs = STEPS.zip(durations.toList()).toMap(),
                )
            } else {
                null
            }
        return when (outcome) {
            0 -> FaceCheckResult.Passed(evidence ?: error("a pass without evidence"))
            1 ->
                FaceCheckResult.Failed(
                    when (reason) {
                        1 -> FailureReason.NO_MATCH
                        2 -> FailureReason.NOT_LIVE
                        3 -> FailureReason.POOR_LIGHT
                        4 -> FailureReason.FACE_NOT_CENTRED
                        else -> FailureReason.TIMED_OUT
                    },
                    evidence,
                )
            2 ->
                FaceCheckResult.Unavailable(
                    when (reason) {
                        10 -> UnavailableReason.NO_CAMERA
                        11 -> UnavailableReason.VIRTUAL_CAMERA
                        12 -> UnavailableReason.NO_TEMPLATE
                        14 -> UnavailableReason.PERMISSION_DENIED
                        else -> UnavailableReason.MODEL_INVALID
                    },
                )
            else -> FaceCheckResult.Cancelled
        }
    }

    private companion object {
        const val ENROL = 0
        const val VERIFY = 1
        const val DONE = 1
        val HINTS = listOf(Hint.NONE, Hint.NONE, Hint.CENTRE, Hint.CLOSER, Hint.MORE_LIGHT, Hint.ONE_FACE, Hint.HOLD_STILL)
        val STEPS = listOf("capture", "geometry", "rppg", "deepfake", "match")

        /** The float's shortest decimal form, so 0.95f is 0.95 in the evidence, not 0.949999988. */
        fun exact(f: Float): Double = f.toString().toDouble()
    }
}

/** What the core calls back into, shaped for JNI. Every failure is a code, never an exception. */
internal class Callbacks(private val models: FaceModels?, private val vault: TemplateVault) {
    fun detect(frame: Frame, out: FloatArray): Int = runCatching {
        val faces = models!!.detect(frame)
        faces.take(out.size / 15).forEachIndexed { i, f ->
            val o = i * 15
            out[o] = f.left
            out[o + 1] = f.top
            out[o + 2] = f.right
            out[o + 3] = f.bottom
            out[o + 4] = f.confidence
            f.landmarks.forEachIndexed { k, p ->
                out[o + 5 + 2 * k] = p.x
                out[o + 6 + 2 * k] = p.y
            }
        }
        faces.size
    }.getOrDefault(-1)

    fun embed(aligned: ByteArray, out: FloatArray): Int = runCatching {
        val e = models!!.embed(aligned)
        if (e.size != out.size) return -1
        e.copyInto(out)
        e.fill(0f)
        0
    }.getOrDefault(-1)

    fun live(aligned: ByteArray): Float = runCatching { models!!.live(aligned) }.getOrDefault(Float.NaN)

    fun deepfake(aligned: Array<ByteArray>): Float = runCatching { models!!.deepfake(aligned.toList()) }.getOrDefault(Float.NaN)

    fun save(plain: ByteArray): Int = runCatching { vault.save(plain) }.fold({ 0 }, { -1 })

    fun load(): ByteArray? = runCatching { vault.load() }.getOrNull()

    fun erase(): Int = runCatching { vault.erase() }.fold({ 0 }, { -1 })
}

internal object Native {
    init {
        System.loadLibrary("facereader_jni")
    }

    @JvmStatic external fun create(
        callbacks: Callbacks,
        hasModels: Boolean,
        version: String,
        embeddingSize: Int,
        matchScale: Float,
        matchOffset: Float,
        timing: IntArray,
        thresholds: FloatArray,
    ): Long

    @JvmStatic external fun destroy(handle: Long)

    @JvmStatic external fun hasTemplate(handle: Long): Boolean

    @JvmStatic external fun deleteTemplate(handle: Long): Int

    @JvmStatic external fun begin(handle: Long, mode: Int, stepUp: Boolean, physical: Int): Int

    @JvmStatic external fun push(
        handle: Long,
        frame: Frame,
        data: ByteArray,
        width: Int,
        height: Int,
        stride: Int,
        format: Int,
        timestampNs: Long,
    ): Int

    @JvmStatic external fun cancel(handle: Long)

    /** Fills outcome, reason, has-evidence and integrity; four scores; five durations. Returns the check ID. */
    @JvmStatic external fun finish(handle: Long, ints: IntArray, scores: FloatArray, durations: LongArray): String?
}
