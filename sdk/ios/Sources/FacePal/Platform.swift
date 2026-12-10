#if os(iOS)
import CryptoKit
import FacePalCore
import Foundation
import Security
import UIKit

/// The SDK's state in the Keychain (this device only, never in backups).
final class KeychainStore: CoreStore {
    private let service: String

    init(tenantId: String) { service = "example.facepal.sdk.\(tenantId)" }

    func get(_ name: String) -> String? {
        var q = query(name)
        q[kSecReturnData as String] = true
        var out: AnyObject?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let data = out as? Data else { return nil }
        return String(data: data, encoding: .utf8)
    }

    func put(_ name: String, _ value: String?) {
        SecItemDelete(query(name) as CFDictionary)
        guard let value else { return }
        var q = query(name)
        q[kSecValueData as String] = Data(value.utf8)
        q[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        SecItemAdd(q as CFDictionary, nil)
    }

    private func query(_ name: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: name]
    }
}

/// URLSession with SPKI pinning (ADR-0020): the chain must be trusted by the system and one of its
/// keys must match a pin built into the SDK. No redirects. Blocking; call off the main thread.
final class PinnedTransport: NSObject, Transport, URLSessionDelegate, URLSessionTaskDelegate {
    private let pins: Set<String>
    private lazy var session: URLSession = {
        let c = URLSessionConfiguration.ephemeral
        c.timeoutIntervalForRequest = 10
        c.urlCache = nil
        return URLSession(configuration: c, delegate: self, delegateQueue: nil)
    }()

    init(pins: [String]) { self.pins = Set(pins) }

    func send(_ request: HTTPRequest) throws -> HTTPResponse {
        var r = URLRequest(url: request.url)
        r.httpMethod = request.method
        request.headers.forEach { r.setValue($1, forHTTPHeaderField: $0) }
        r.httpBody = request.body
        let wait = DispatchSemaphore(value: 0)
        var result: HTTPResponse?
        session.dataTask(with: r) { data, response, _ in
            if let http = response as? HTTPURLResponse { result = HTTPResponse(status: http.statusCode, body: data ?? Data()) }
            wait.signal()
        }.resume()
        wait.wait()
        guard let result else { throw NetworkError() }
        return result
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }

    func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        guard challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust,
              let trust = challenge.protectionSpace.serverTrust else { return completionHandler(.performDefaultHandling, nil) }
        if pins.isEmpty { return completionHandler(.performDefaultHandling, nil) } // custom test stacks only
        guard SecTrustEvaluateWithError(trust, nil),
              let chain = SecTrustCopyCertificateChain(trust) as? [SecCertificate],
              chain.contains(where: { PinnedTransport.pin(of: $0).map(pins.contains) ?? false }) else {
            return completionHandler(.cancelAuthenticationChallenge, nil)
        }
        completionHandler(.useCredential, URLCredential(trust: trust))
    }

    /// `sha256/<base64>` of the certificate's SubjectPublicKeyInfo.
    static func pin(of cert: SecCertificate) -> String? {
        guard let key = SecCertificateCopyKey(cert), let raw = SecKeyCopyExternalRepresentation(key, nil) as Data?,
              let attrs = SecKeyCopyAttributes(key) as? [String: Any], let type = attrs[kSecAttrKeyType as String] as? String,
              let bits = attrs[kSecAttrKeySizeInBits as String] as? Int else { return nil }
        let header: [UInt8]
        switch (type, bits) {
        case (kSecAttrKeyTypeECSECPrimeRandom as String, 256):
            header = [0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x02, 0x01, 0x06, 0x08, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00]
        case (kSecAttrKeyTypeRSA as String, 2048):
            header = [0x30, 0x82, 0x01, 0x22, 0x30, 0x0D, 0x06, 0x09, 0x2A, 0x86, 0x48, 0x86, 0xF7, 0x0D, 0x01, 0x01, 0x01, 0x05, 0x00, 0x03, 0x82, 0x01, 0x0F, 0x00]
        case (kSecAttrKeyTypeRSA as String, 4096):
            header = [0x30, 0x82, 0x02, 0x22, 0x30, 0x0D, 0x06, 0x09, 0x2A, 0x86, 0x48, 0x86, 0xF7, 0x0D, 0x01, 0x01, 0x01, 0x05, 0x00, 0x03, 0x82, 0x02, 0x0F, 0x00]
        default: return nil
        }
        return "sha256/" + Data(SHA256.hash(data: Data(header) + raw)).base64EncodedString()
    }
}

/// Cheap on-phone signals for the setup checks; the assurance is App Attest, verified by the vault.
enum DeviceSignals {
    static func facts() -> DeviceFacts {
        var info = utsname()
        uname(&info)
        let model = withUnsafeBytes(of: &info.machine) { String(decoding: $0.prefix(while: { $0 != 0 }), as: UTF8.self) }
        return DeviceFacts(model: String(model.prefix(64)), osVersion: String(UIDevice.current.systemVersion.prefix(20)), rooted: jailbroken(), platform: "ios")
    }

    static func simulator() -> Bool {
        #if targetEnvironment(simulator)
        return true
        #else
        return false
        #endif
    }

    static func jailbroken() -> Bool {
        if simulator() { return false }
        let paths = ["/Applications/Cydia.app", "/bin/bash", "/usr/sbin/sshd", "/etc/apt", "/private/var/lib/apt/", "/var/jb"]
        return paths.contains(where: FileManager.default.fileExists(atPath:))
    }
}
#endif
