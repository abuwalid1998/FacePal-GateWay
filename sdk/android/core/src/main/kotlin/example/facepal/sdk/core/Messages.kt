package example.facepal.sdk.core

/**
 * Plain words for every outcome (customer journey, "When something goes wrong"): the customer is
 * told what happened and what to do next. Codes map to string keys; the words, in Arabic and
 * English, are in sdk/strings/facepal-strings.json, generated into Android and iOS resources.
 */
object Messages {
    private val byCode = mapOf(
        // The link or the request.
        "LINK_MALFORMED" to "facepal_error_link_invalid",
        "LINK_NOT_FACEPAL" to "facepal_error_link_invalid",
        "LINK_SIGNATURE_INVALID" to "facepal_error_link_invalid",
        "REQUEST_MISMATCH" to "facepal_error_link_invalid",
        "REQUEST_EXPIRED" to "facepal_error_expired",
        "EXPIRED" to "facepal_error_expired",
        "REQUEST_NOT_FOUND" to "facepal_error_expired",
        "REQUEST_NOT_PENDING" to "facepal_error_already_done",
        "REPLAY" to "facepal_error_already_done",
        // The device.
        "DEVICE_REVOKED" to "facepal_error_device_revoked",
        "DEVICE_UNKNOWN" to "facepal_error_device_revoked",
        // The bank blocked FacePal, or asked the customer to enrol again (ADR-0043): enrol a new key.
        "FACEPAL_BLOCKED" to "facepal_error_blocked",
        "REENROLMENT_REQUIRED" to "facepal_error_reenrol",
        "SIGNATURE_INVALID" to "facepal_error_try_again",
        "CLOCK_SKEW" to "facepal_error_clock",
        "ACCOUNT_UNKNOWN" to "facepal_error_try_again",
        // FacePal not available here.
        "FACEPAL_UNAVAILABLE" to "facepal_error_unavailable",
        // Setup.
        "CONSENT_REQUIRED" to "facepal_setup_consent_required",
        "IDENTITY_NOT_VERIFIED" to "facepal_setup_identity",
        "LIMITS_ABOVE_BANK_CAPS" to "facepal_setup_limits",
        "DEVICE_ROOTED" to "facepal_setup_device_unsafe",
        "DEVICE_EMULATOR" to "facepal_setup_device_unsafe",
        "ATTESTATION_UNAVAILABLE" to "facepal_setup_device_unsafe",
        "ATTESTATION_FAILED" to "facepal_setup_device_unsafe",
        "KEY_NOT_IN_HARDWARE" to "facepal_setup_device_unsafe",
        "FACE_SCAN_FAILED" to "facepal_setup_face_failed",
        "FACE_CHECK_UNAVAILABLE" to "facepal_error_face_unavailable",
        "DEVICE_ALREADY_ENROLLED" to "facepal_setup_already",
    )

    /** Fallback reasons: the bank's own confirmation takes over. */
    private val fallback = mapOf(
        "FACE_CHECK_FAILED" to "facepal_fallback_face_failed",
        "FACE_CHECK_UNAVAILABLE" to "facepal_error_face_unavailable",
        "OFFLINE" to "facepal_fallback_offline",
    )

    fun forCode(code: String): String = byCode[code] ?: when {
        code.startsWith("EVIDENCE_") -> "facepal_error_face_failed"
        code.startsWith("RISK_") || code.startsWith("LIMIT_") -> "facepal_error_declined_by_bank"
        else -> "facepal_error_generic"
    }

    fun forFallback(reason: String): String = fallback[reason] ?: "facepal_fallback_generic"

    /** Every key the SDK may show; all must exist in both languages (tested). */
    val ALL: Set<String> = byCode.values.toSet() + fallback.values + setOf(
        "facepal_error_face_failed",
        "facepal_error_declined_by_bank",
        "facepal_error_generic",
        "facepal_fallback_generic",
    )
}
