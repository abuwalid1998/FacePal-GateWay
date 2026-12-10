import Crypto
import Foundation

/// What a verified payment link binds (payment-request `LinkSigner`).
public struct VerifiedLink: Equatable {
    public let requestId: String
    public let tenantId: String
    public let merchantId: String
    public let terminalId: String
    public let money: Money
    public let expiresAt: Int64
}

public struct LinkRefused: Error, Equatable { public let code: String }

/// Where FacePal's public keys come from: the JWKS, refreshed when a key ID is unknown.
public protocol KeySource { func key(_ kid: String?) -> P256.Signing.PublicKey? }

public struct StaticKeys: KeySource {
    let keys: [String: P256.Signing.PublicKey]
    public init(_ keys: [String: P256.Signing.PublicKey]) { self.keys = keys }
    public func key(_ kid: String?) -> P256.Signing.PublicKey? { kid.flatMap { keys[$0] } }
}

/// Checks a payment link (`https://<link host>/r/<id>?sig=<jws>`) before any payment screen opens.
public struct LinkVerifier {
    public static let type = "facepal-link+jws"
    static let requestId = try! NSRegularExpression(pattern: "^rq_[0-9A-HJKMNP-TV-Z]{26}$")
    private static let skew: Int64 = 60

    let linkHost: String
    let keys: KeySource
    let now: () -> Int64

    public init(linkHost: String, keys: KeySource, now: @escaping () -> Int64) {
        self.linkHost = linkHost
        self.keys = keys
        self.now = now
    }

    public func verify(_ link: String) throws -> VerifiedLink {
        guard let url = URLComponents(string: link) else { throw LinkRefused(code: "LINK_MALFORMED") }
        guard url.scheme == "https", url.host == linkHost, url.port == nil, url.user == nil, url.password == nil else {
            throw LinkRefused(code: "LINK_NOT_FACEPAL")
        }
        let path = url.percentEncodedPath
        guard path.hasPrefix("/r/") else { throw LinkRefused(code: "LINK_MALFORMED") }
        let id = String(path.dropFirst(3))
        guard LinkVerifier.requestId.matches(id) else { throw LinkRefused(code: "LINK_MALFORMED") }
        let items = url.percentEncodedQueryItems ?? []
        guard items.count == 1, items[0].name == "sig", let sigText = items[0].value?.removingPercentEncoding else {
            throw LinkRefused(code: "LINK_MALFORMED")
        }
        let jws: JWS
        do { jws = try JWS.parse(sigText, type: LinkVerifier.type) } catch { throw LinkRefused(code: "LINK_SIGNATURE_INVALID") }
        guard let key = keys.key(jws.kid), jws.isSigned(by: key) else { throw LinkRefused(code: "LINK_SIGNATURE_INVALID") }
        let c = jws.payload
        guard c.str("request_id") == id else { throw LinkRefused(code: "LINK_SIGNATURE_INVALID") }
        guard let exp = c.int("exp"), let iat = c.int("iat") else { throw LinkRefused(code: "LINK_MALFORMED") }
        let t = now()
        if t >= exp { throw LinkRefused(code: "REQUEST_EXPIRED") }
        if iat > t + LinkVerifier.skew { throw LinkRefused(code: "LINK_SIGNATURE_INVALID") }
        guard let money = Money(amount: c.str("amount") ?? "", currency: c.str("currency") ?? ""),
              let tenant = c.str("tenant_id"), let merchant = c.str("merchant_id"), let terminal = c.str("terminal_id") else {
            throw LinkRefused(code: "LINK_MALFORMED")
        }
        return VerifiedLink(requestId: id, tenantId: tenant, merchantId: merchant, terminalId: terminal, money: money, expiresAt: exp)
    }
}
