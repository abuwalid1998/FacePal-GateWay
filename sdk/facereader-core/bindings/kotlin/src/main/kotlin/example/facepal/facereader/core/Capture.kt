package example.facepal.facereader.core

import example.facepal.facereader.CaptureHost

/** One upright camera frame (the platform applies the sensor rotation). */
class Frame(
    val data: ByteArray,
    val width: Int,
    val height: Int,
    /** Bytes per row of the first plane. */
    val stride: Int,
    val format: PixelFormat,
    /** Sensor time, monotonic. */
    val timestampNs: Long,
)

enum class PixelFormat(internal val code: Int) { RGBA(1), BGRA(2), NV21(3) }

/** What to show the customer while the camera runs. */
enum class Hint { NONE, CENTRE, CLOSER, MORE_LIGHT, ONE_FACE, HOLD_STILL }

/**
 * The camera, as the platform opens it for a [CaptureHost]: CameraX on Android, AVFoundation on
 * iOS. The reader pulls frames one at a time and shows hints; it never keeps a frame.
 */
fun interface Camera {
    fun open(host: CaptureHost): CameraOpen
}

sealed interface CameraOpen {
    data class Opened(val session: CameraSession) : CameraOpen

    data object NoCamera : CameraOpen

    data object PermissionDenied : CameraOpen
}

interface CameraSession : AutoCloseable {
    /** True for a physical camera, false for a virtual one, null when the platform cannot tell. */
    val physical: Boolean?

    /** The next frame, or null when the customer closed the camera. */
    fun next(): Frame?

    fun show(hint: Hint) {}

    override fun close() {}
}

/** The aligned face handed to the models: 112 x 112 RGB, 3 bytes a pixel. */
const val ALIGNED_SIZE = 112

data class Point(val x: Float, val y: Float)

/**
 * A face the detection model found. Landmarks in this order: eye on the image's left, eye on the
 * image's right, nose tip, mouth corner on the image's left, mouth corner on the image's right.
 */
data class DetectedFace(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val confidence: Float,
    val landmarks: List<Point>,
) {
    init {
        require(landmarks.size == 5) { "five landmarks" }
    }
}

/**
 * The learned models, run on the phone's own runtime (TensorFlow Lite here) from a verified
 * [ModelPackage]. The core does everything else (ADR-0022).
 */
interface FaceModels {
    val version: String
    val embeddingSize: Int
    val matchScale: Float
    val matchOffset: Float

    fun detect(frame: Frame): List<DetectedFace>

    fun embed(aligned: ByteArray): FloatArray

    /** Presentation attack model: the probability the face is live. */
    fun live(aligned: ByteArray): Float

    /** The probability the sequence is generated or replayed. */
    fun deepfake(aligned: List<ByteArray>): Float
}
