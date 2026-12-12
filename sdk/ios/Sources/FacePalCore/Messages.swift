import Foundation

/// Plain words for every outcome: codes map to string keys whose Arabic and English text is in
/// sdk/strings/facepal-strings.json. The same mapping as the Android core's Messages (tested).
public enum Messages {
    static let byCode: [String: String] = [
        "LINK_MALFORMED": "facepal_error_link_invalid",
        "LINK_NOT_FACEPAL": "facepal_error_link_invalid",
        "LINK_SIGNATURE_INVALID": "facepal_error_link_invalid",
        "REQUEST_MISMATCH": "facepal_error_link_invalid",
        "REQUEST_EXPIRED": "facepal_error_expired",
        "EXPIRED": "facepal_error_expired",
        "REQUEST_NOT_FOUND": "facepal_error_expired",
        "REQUEST_NOT_PENDING": "facepal_error_already_done",
        "REPLAY": "facepal_error_already_done",
        "DEVICE_REVOKED": "facepal_error_device_revoked",
        "DEVICE_UNKNOWN": "facepal_error_device_revoked",
        "FACEPAL_BLOCKED": "facepal_error_blocked",
        "REENROLMENT_REQUIRED": "facepal_error_reenrol",
        "SIGNATURE_INVALID": "facepal_error_try_again",
        "CLOCK_SKEW": "facepal_error_clock",
        "ACCOUNT_UNKNOWN": "facepal_error_try_again",
        "FACEPAL_UNAVAILABLE": "facepal_error_unavailable",
        "CONSENT_REQUIRED": "facepal_setup_consent_required",
        "IDENTITY_NOT_VERIFIED": "facepal_setup_identity",
        "LIMITS_ABOVE_BANK_CAPS": "facepal_setup_limits",
        "DEVICE_ROOTED": "facepal_setup_device_unsafe",
        "DEVICE_EMULATOR": "facepal_setup_device_unsafe",
        "ATTESTATION_UNAVAILABLE": "facepal_setup_device_unsafe",
        "ATTESTATION_FAILED": "facepal_setup_device_unsafe",
        "KEY_NOT_IN_HARDWARE": "facepal_setup_device_unsafe",
        "FACE_SCAN_FAILED": "facepal_setup_face_failed",
        "FACE_CHECK_UNAVAILABLE": "facepal_error_face_unavailable",
        "DEVICE_ALREADY_ENROLLED": "facepal_setup_already",
    ]

    static let fallback: [String: String] = [
        "FACE_CHECK_FAILED": "facepal_fallback_face_failed",
        "FACE_CHECK_UNAVAILABLE": "facepal_error_face_unavailable",
        "OFFLINE": "facepal_fallback_offline",
    ]

    public static func forCode(_ code: String) -> String {
        if let k = byCode[code] { return k }
        if code.hasPrefix("EVIDENCE_") { return "facepal_error_face_failed" }
        if code.hasPrefix("RISK_") || code.hasPrefix("LIMIT_") { return "facepal_error_declined_by_bank" }
        return "facepal_error_generic"
    }

    public static func forFallback(_ reason: String) -> String { fallback[reason] ?? "facepal_fallback_generic" }

    /// Every key the SDK may show; all must exist in both languages.
    public static let all: Set<String> = Set(byCode.values).union(fallback.values).union(["facepal_error_face_failed", "facepal_error_declined_by_bank", "facepal_error_generic", "facepal_fallback_generic"])
}
