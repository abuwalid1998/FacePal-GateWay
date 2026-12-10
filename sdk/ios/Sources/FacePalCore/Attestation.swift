import Foundation

/// The enrolment attestation tokens the FPID vault verifies (ADR-0020). The binding strings must
/// match `PlatformAttestation` on the server; contracts/examples/attestation-binding.vectors.json
/// holds the shared vectors.
public enum AttestationTokens {
    static let binding = "facepal-enrol-v1."

    /// The Play Integrity nonce (Android), here for the shared vectors.
    public static func androidNonce(keyId: String, challenge: Data) -> String {
        B64.url(digestSHA256("\(binding)\(keyId).\(B64.url(challenge))"))
    }

    /// The `clientDataHash` passed to App Attest for device key `keyId`.
    public static func iosClientDataHash(keyId: String) -> Data { digestSHA256("\(binding)\(keyId)") }

    public static func appAttest(appAttestKeyId: Data, attestationObject: Data) -> String {
        B64.url("{\"key_id\":\(quote(B64.std(appAttestKeyId))),\"attestation\":\(quote(B64.std(attestationObject)))}")
    }

    /// Sandbox banks in sandbox deployments only; the vault refuses it anywhere else.
    public static func sandbox(keyId: String) -> String { "sandbox.\(keyId)" }
}

/// An attestation as the enrolment carries it (payment-v1 Attestation).
public struct Attestation: Equatable {
    public let type: String
    public let token: String

    public init?(type: String, token: String) {
        guard ["play_integrity", "app_attest", "sandbox"].contains(type), token.count <= 16384 else { return nil }
        self.type = type
        self.token = token
    }
}
