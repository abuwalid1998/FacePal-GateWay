#if os(iOS)
import CryptoKit
import DeviceCheck
import FacePalCore
import Foundation
import Security

/// The device key in the Secure Enclave: generated there, never exportable. The Keychain keeps only
/// the enclave's wrapped handle (`dataRepresentation`), usable on this device alone.
final class SecureEnclaveDeviceKey: DeviceKey {
    private let key: SecureEnclave.P256.Signing.PrivateKey

    init(_ key: SecureEnclave.P256.Signing.PrivateKey) { self.key = key }

    var publicKey: P256.Signing.PublicKey { key.publicKey }

    func sign(_ input: Data) throws -> Data { try key.signature(for: input).rawRepresentation }
}

/// A software key for the simulator, sandbox configurations only (the vault refuses it elsewhere).
final class SandboxSoftwareKey: DeviceKey {
    private let key: P256.Signing.PrivateKey

    init(_ key: P256.Signing.PrivateKey) { self.key = key }

    var publicKey: P256.Signing.PublicKey { key.publicKey }

    func sign(_ input: Data) throws -> Data { try key.signature(for: input).rawRepresentation }
}

/// Where the key handle lives: the Keychain, this device only, never in backups.
enum KeyVault {
    static func save(_ data: Data, account: String, software: Bool) throws {
        delete(account: account)
        var q = query(account)
        q[kSecValueData as String] = data
        q[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        q[kSecAttrLabel as String] = software ? "software" : "enclave"
        guard SecItemAdd(q as CFDictionary, nil) == errSecSuccess else { throw KeyCreationFailed(code: "KEY_NOT_IN_HARDWARE") }
    }

    static func load(account: String) -> DeviceKey? {
        var q = query(account)
        q[kSecReturnData as String] = true
        q[kSecReturnAttributes as String] = true
        var out: AnyObject?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let item = out as? [String: Any],
              let data = item[kSecValueData as String] as? Data else { return nil }
        if (item[kSecAttrLabel as String] as? String) == "software" {
            return (try? P256.Signing.PrivateKey(rawRepresentation: data)).map(SandboxSoftwareKey.init)
        }
        return (try? SecureEnclave.P256.Signing.PrivateKey(dataRepresentation: data)).map(SecureEnclaveDeviceKey.init)
    }

    static func delete(account: String) { SecItemDelete(query(account) as CFDictionary) }

    private static func query(_ account: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: "example.facepal.sdk.keys", kSecAttrAccount as String: account]
    }
}

/// Makes the enrolment key (customer journey A.6, ADR-0020): in the Secure Enclave, attested with
/// App Attest over clientDataHash = SHA-256("facepal-enrol-v1." + key ID). Fails closed: no enclave
/// or no App Attest stops setup, unless this is a sandbox configuration (simulator).
struct EnclaveKeyMaker: KeyMaker {
    let account: String
    let sandbox: Bool

    func create() throws -> EnrolmentKey {
        KeyVault.delete(account: account)
        if SecureEnclave.isAvailable {
            var error: Unmanaged<CFError>?
            guard let access = SecAccessControlCreateWithFlags(nil, kSecAttrAccessibleWhenUnlockedThisDeviceOnly, .privateKeyUsage, &error) else {
                throw KeyCreationFailed(code: "KEY_NOT_IN_HARDWARE")
            }
            let enclave: SecureEnclave.P256.Signing.PrivateKey
            do { enclave = try SecureEnclave.P256.Signing.PrivateKey(accessControl: access) } catch {
                throw KeyCreationFailed(code: "KEY_NOT_IN_HARDWARE")
            }
            try KeyVault.save(enclave.dataRepresentation, account: account, software: false)
            let key = SecureEnclaveDeviceKey(enclave)
            do {
                return EnrolmentKey(key: key, keyStorage: "secure_enclave", attestation: try attest(key))
            } catch {
                KeyVault.delete(account: account)
                throw error
            }
        }
        guard sandbox else { throw KeyCreationFailed(code: "KEY_NOT_IN_HARDWARE") }
        let soft = P256.Signing.PrivateKey()
        try KeyVault.save(soft.rawRepresentation, account: account, software: true)
        let key = SandboxSoftwareKey(soft)
        return EnrolmentKey(key: key, keyStorage: "software_sandbox", attestation: Attestation(type: "sandbox", token: AttestationTokens.sandbox(keyId: key.keyId))!)
    }

    private func attest(_ key: DeviceKey) throws -> Attestation {
        if sandbox { return Attestation(type: "sandbox", token: AttestationTokens.sandbox(keyId: key.keyId))! }
        let service = DCAppAttestService.shared
        guard service.isSupported else { throw KeyCreationFailed(code: "ATTESTATION_UNAVAILABLE") }
        let wait = DispatchSemaphore(value: 0)
        var appKeyId: String?
        service.generateKey { id, _ in
            appKeyId = id
            wait.signal()
        }
        wait.wait()
        guard let appKeyId, let appKeyBytes = Data(base64Encoded: appKeyId) else { throw KeyCreationFailed(code: "ATTESTATION_UNAVAILABLE") }
        var object: Data?
        service.attestKey(appKeyId, clientDataHash: AttestationTokens.iosClientDataHash(keyId: key.keyId)) { data, _ in
            object = data
            wait.signal()
        }
        wait.wait()
        guard let object else { throw KeyCreationFailed(code: "ATTESTATION_UNAVAILABLE") }
        return Attestation(type: "app_attest", token: AttestationTokens.appAttest(appAttestKeyId: appKeyBytes, attestationObject: object))!
    }
}
#endif
