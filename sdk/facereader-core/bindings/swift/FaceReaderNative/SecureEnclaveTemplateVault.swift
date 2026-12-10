#if canImport(Security) && (os(iOS) || os(macOS))
import Foundation
import Security

/// The template sealed by a Secure Enclave key (stage R.5, ADR-0022, decision 4).
///
/// The key is a P-256 private key created inside the Secure Enclave. It cannot be exported, it
/// works only on this device, and it is usable only while the phone is unlocked. The template is
/// encrypted to its public key with ECIES (cofactor, variable IV, X9.63 SHA-256, AES-GCM). Only
/// the enclave can decrypt it. The file has complete data protection. If no Secure Enclave key can
/// be made, nothing is stored: the reader fails closed and the SDK falls back. Security review:
/// crypto code.
public final class SecureEnclaveTemplateVault: TemplateVault {
    private let tag: Data
    private let file: URL
    private static let algorithm = SecKeyAlgorithm.eciesEncryptionCofactorVariableIVX963SHA256AESGCM
    private static let magic = Data("FRS2".utf8)

    public init(file: URL, tag: String = "example.facepal.facereader.template") {
        self.file = file
        self.tag = Data(tag.utf8)
    }

    private var query: [String: Any] {
        [kSecClass as String: kSecClassKey,
         kSecAttrApplicationTag as String: tag,
         kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom]
    }

    private func existingKey() -> SecKey? {
        var q = query
        q[kSecReturnRef as String] = true
        var item: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &item) == errSecSuccess, let item else { return nil }
        return (item as! SecKey) // swiftlint:disable:this force_cast
    }

    private func key() -> SecKey? {
        if let k = existingKey() { return k }
        guard let access = SecAccessControlCreateWithFlags(nil, kSecAttrAccessibleWhenUnlockedThisDeviceOnly, .privateKeyUsage, nil) else {
            return nil
        }
        let attributes: [String: Any] = [
            kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom,
            kSecAttrKeySizeInBits as String: 256,
            kSecAttrTokenID as String: kSecAttrTokenIDSecureEnclave,
            kSecPrivateKeyAttrs as String: [
                kSecAttrIsPermanent as String: true,
                kSecAttrApplicationTag as String: tag,
                kSecAttrAccessControl as String: access,
            ],
        ]
        return SecKeyCreateRandomKey(attributes as CFDictionary, nil)
    }

    public func save(_ plain: [UInt8]) -> Bool {
        guard let priv = key(), let pub = SecKeyCopyPublicKey(priv),
              SecKeyIsAlgorithmSupported(pub, .encrypt, Self.algorithm),
              let sealed = SecKeyCreateEncryptedData(pub, Self.algorithm, Data(plain) as CFData, nil) else { return false }
        var options: Data.WritingOptions = [.atomic]
        #if os(iOS)
        options.insert(.completeFileProtection)
        #endif
        do {
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try (Self.magic + (sealed as Data)).write(to: file, options: options)
            return true
        } catch {
            return false
        }
    }

    public func load() -> [UInt8]? {
        guard let blob = try? Data(contentsOf: file), blob.starts(with: Self.magic), let priv = existingKey(),
              let plain = SecKeyCreateDecryptedData(priv, Self.algorithm, blob.dropFirst(Self.magic.count) as CFData, nil)
        else { return nil }
        return [UInt8](plain as Data)
    }

    public func erase() -> Bool {
        if let size = (try? FileManager.default.attributesOfItem(atPath: file.path))?[.size] as? Int {
            try? Data(count: size).write(to: file)
            try? FileManager.default.removeItem(at: file)
        }
        let status = SecItemDelete(query as CFDictionary)
        return status == errSecSuccess || status == errSecItemNotFound
    }
}
#endif
