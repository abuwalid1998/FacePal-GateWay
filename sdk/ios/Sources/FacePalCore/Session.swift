import Crypto
import Foundation

/// Small persistent store the platform provides (iOS: the Keychain, this device only).
public protocol CoreStore: AnyObject {
    func get(_ name: String) -> String?
    func put(_ name: String, _ value: String?)
}

/// The SDK's state for one bank: FacePal's keys, the bank's signed settings, the enrolled device.
/// Platform code wraps it; every rule lives here (the Swift twin of the Android FacePalCore).
public final class FacePalSession: KeySource {
    public let env: FacePalEnvironment
    public let tenantId: String
    public let api: FacePalAPI
    let store: CoreStore
    public let sdkVersion: String
    public let deviceFacts: DeviceFacts
    let now: () -> Int64
    private let lock = NSLock()
    private var jwks: JWKS?
    private var jwksFetchedAt: Int64 = 0
    private var cohortName: String?

    static let installIdName = "install_id", settingsName = "settings_jws", deviceIdName = "device_id", fpidName = "fpid", accountsName = "accounts"

    public init(env: FacePalEnvironment, tenantId: String, api: FacePalAPI, store: CoreStore, sdkVersion: String, deviceFacts: DeviceFacts,
                now: @escaping () -> Int64) {
        self.env = env
        self.tenantId = tenantId
        self.api = api
        self.store = store
        self.sdkVersion = sdkVersion
        self.deviceFacts = deviceFacts
        self.now = now
    }

    /// FacePal's keys; an unknown key ID refetches the JWKS at most once a minute (rotation).
    public func key(_ kid: String?) -> P256.Signing.PublicKey? {
        lock.lock()
        defer { lock.unlock() }
        if let k = jwks?.key(kid) { return k }
        if jwks != nil && now() - jwksFetchedAt < 60 { return nil }
        guard let fresh = try? api.jwks() else { return nil }
        jwks = fresh
        jwksFetchedAt = now()
        return fresh.key(kid)
    }

    public var installId: String {
        if let id = store.get(FacePalSession.installIdName) { return id }
        var g = SystemRandomNumberGenerator()
        let id = B64.url(Data((0..<16).map { _ in UInt8.random(in: 0...255, using: &g) }))
        store.put(FacePalSession.installIdName, id)
        return id
    }

    /// The held settings, re-verified on read so a tampered store is noticed.
    public func settings() -> SdkSettings? {
        guard let jws = store.get(FacePalSession.settingsName) else { return nil }
        return try? SdkSettings.verify(jws, tenantId: tenantId, keys: self, now: now(), held: nil)
    }

    /// Fetches the bank's settings; keeps the held copy if the new one is refused or unreachable.
    @discardableResult
    public func refreshSettings() -> SdkSettings? {
        let held = settings()
        guard let jws = try? api.sdkSettings(tenantId: tenantId),
              let fresh = try? SdkSettings.verify(jws, tenantId: tenantId, keys: self, now: now(), held: held) else { return held }
        store.put(FacePalSession.settingsName, fresh.jws)
        return fresh
    }

    /// The cohort the bank's app names for the customer signed in now, such as staff; nil for none.
    /// Kept in memory only, so it never outlives the bank's own sign-in (ADR-0058).
    public var cohort: String? {
        lock.lock()
        defer { lock.unlock() }
        return cohortName
    }

    public func setCohort(_ name: String?) throws {
        if let name, !Cohort.isValid(name) { throw CohortInvalid(name: name) }
        lock.lock()
        cohortName = name
        lock.unlock()
    }

    public func availability() -> Availability {
        let c = cohort
        return Availability.of(settings(), now: now(), sdkVersion: sdkVersion, installId: installId, floors: env.floors, cohort: c)
    }

    public func links() -> LinkVerifier { LinkVerifier(linkHost: env.linkHost, keys: self, now: now) }

    public var deviceId: String? {
        get { store.get(FacePalSession.deviceIdName) }
        set { store.put(FacePalSession.deviceIdName, newValue) }
    }

    public var fpid: String? {
        get { store.get(FacePalSession.fpidName) }
        set { store.put(FacePalSession.fpidName, newValue) }
    }

    public var accounts: [AccountLink] {
        get {
            guard let s = store.get(FacePalSession.accountsName),
                  let list = try? JSONSerialization.jsonObject(with: Data(s.utf8)) as? [[String: Any]] else { return [] }
            return list.compactMap { o in
                AccountLink(type: o["type"] as? String ?? "", reference: o["reference"] as? String ?? "", label: o["label"] as? String,
                            isDefault: (o["default"] as? Bool) ?? false)
            }
        }
        set {
            let s = newValue.map { a in
                "{\"type\":\(quote(a.type)),\"reference\":\(quote(a.reference)),\"label\":\(a.label.map(quote) ?? "null"),\"default\":\(a.isDefault)}"
            }.joined(separator: ",")
            store.put(FacePalSession.accountsName, "[\(s)]")
        }
    }

    /// Switch-off on the phone; the platform deletes the key and the template.
    public func forget() {
        [FacePalSession.deviceIdName, FacePalSession.fpidName, FacePalSession.accountsName].forEach { store.put($0, nil) }
    }
}
