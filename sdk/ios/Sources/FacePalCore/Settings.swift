import Foundation

/// Face check thresholds, decimal and compared exactly.
public struct Thresholds: Equatable {
    public let minMatch: Decimal
    public let minLiveness: Decimal
    public let minRppg: Decimal
    public let maxDeepfake: Decimal

    /// Built into the SDK; no setting goes below them.
    public static let builtIn = Thresholds(minMatch: 0.85, minLiveness: 0.85, minRppg: 0.50, maxDeepfake: 0.20)

    public init(minMatch: Decimal, minLiveness: Decimal, minRppg: Decimal, maxDeepfake: Decimal) {
        self.minMatch = minMatch
        self.minLiveness = minLiveness
        self.minRppg = minRppg
        self.maxDeepfake = maxDeepfake
    }

    /// The stricter of the two on every score: remote settings tighten, never loosen.
    public func atLeast(_ floor: Thresholds) -> Thresholds {
        Thresholds(minMatch: max(minMatch, floor.minMatch), minLiveness: max(minLiveness, floor.minLiveness),
                   minRppg: max(minRppg, floor.minRppg), maxDeepfake: min(maxDeepfake, floor.maxDeepfake))
    }

    public func passes(match: Double, liveness: Double, rppg: Double, deepfake: Double) -> Bool {
        let d = EvidenceRecord.decimal
        return d(match) >= minMatch && d(liveness) >= minLiveness && d(rppg) >= minRppg && d(deepfake) <= maxDeepfake
    }
}

public struct DevicePolicy: Equatable {
    public var blockRooted: Bool
    public var requireAttestation: Bool
    public var blockEmulators: Bool

    public static let strict = DevicePolicy(blockRooted: true, requireAttestation: true, blockEmulators: true)
    public static let none = DevicePolicy(blockRooted: false, requireAttestation: false, blockEmulators: false)

    public func atLeast(_ floor: DevicePolicy) -> DevicePolicy {
        DevicePolicy(blockRooted: blockRooted || floor.blockRooted, requireAttestation: requireAttestation || floor.requireAttestation,
                     blockEmulators: blockEmulators || floor.blockEmulators)
    }
}

public struct SettingsRefused: Error, Equatable { public let reason: String }

/// The bank's settings as FacePal signed them (contracts/sdk-settings.schema.json).
public struct SdkSettings: Equatable {
    public enum Fallback: Equatable { case bankConfirmation, none }

    public static let type = "facepal-settings+jws"
    private static let skew: Int64 = 300

    public let tenantId: String
    public let issuedAt: Int64
    public let expiresAt: Int64
    public let enabled: Bool
    public let rolloutPercent: Int
    /// Cohorts offered FacePal whatever `rolloutPercent` says (ADR-0058); empty when the settings name none.
    public let cohorts: Set<String>
    public let minSdkVersion: String
    public let fallback: Fallback
    public let devicePolicy: DevicePolicy
    public let thresholds: Thresholds
    /// Which approved rollout change these settings carry (ADR-0062), echoed in the evidence; nil from
    /// a server that does not sign one.
    public var rolloutVersion: Int? = nil
    public let jws: String

    /// Verifies and reads settings; anything older than `held` is refused (no replay after a kill switch).
    public static func verify(_ jws: String, tenantId: String, keys: KeySource, now: Int64, held: SdkSettings?) throws -> SdkSettings {
        let p: JWS
        do { p = try JWS.parse(jws, type: type) } catch { throw SettingsRefused(reason: "not a FacePal settings JWS") }
        guard let key = keys.key(p.kid), p.isSigned(by: key) else { throw SettingsRefused(reason: "signature does not verify") }
        let c = p.payload
        guard c.int("ver") == 1 else { throw SettingsRefused(reason: "unknown settings version") }
        guard c.str("tenant_id") == tenantId else { throw SettingsRefused(reason: "settings are for another bank") }
        guard let iat = c.int("iat"), let exp = c.int("exp") else { throw SettingsRefused(reason: "no times") }
        if now >= exp { throw SettingsRefused(reason: "settings have expired") }
        if iat > now + skew { throw SettingsRefused(reason: "settings are from the future") }
        if let held, iat < held.issuedAt { throw SettingsRefused(reason: "settings are older than the copy held") }
        guard let policy = c.object("device_policy"), let face = c.object("face_check") else { throw SettingsRefused(reason: "incomplete settings") }
        func score(_ k: String) throws -> Decimal {
            guard let s = face.str(k), let d = Decimal(string: s, locale: Locale(identifier: "en_US_POSIX")), d >= 0, d <= 1,
                  s.range(of: "^[0-9](\\.[0-9]+)?$", options: .regularExpression) != nil else {
                throw SettingsRefused(reason: "threshold \(k) is not a decimal string between 0 and 1")
            }
            return d
        }
        guard let rollout = c.int("rollout_percent"), (0...100).contains(rollout) else { throw SettingsRefused(reason: "bad rollout") }
        guard let min = c.str("min_sdk_version"), SemVer.parse(min) != nil else { throw SettingsRefused(reason: "bad minimum version") }
        guard let enabled = c.bool("enabled") else { throw SettingsRefused(reason: "no kill switch") }
        let cohorts = try readCohorts(c.raw["cohorts"])
        var rolloutVersion: Int? = nil
        if c.raw["rollout_version"] != nil {
            guard let v = c.int("rollout_version"), v >= 0, v <= Int64(Int32.max) else {
                throw SettingsRefused(reason: "rollout version must be a whole number from 0")
            }
            rolloutVersion = Int(v)
        }
        let fallback: Fallback
        switch c.str("fallback") {
        case "bank_confirmation": fallback = .bankConfirmation
        case "none": fallback = .none
        default: throw SettingsRefused(reason: "unknown fallback")
        }
        return SdkSettings(
            tenantId: tenantId, issuedAt: iat, expiresAt: exp, enabled: enabled, rolloutPercent: Int(rollout), cohorts: cohorts, minSdkVersion: min,
            fallback: fallback,
            devicePolicy: DevicePolicy(blockRooted: policy.bool("block_rooted") ?? true, requireAttestation: policy.bool("require_attestation") ?? true,
                                       blockEmulators: policy.bool("block_emulators") ?? true),
            thresholds: Thresholds(minMatch: try score("min_match"), minLiveness: try score("min_liveness"),
                                   minRppg: try score("min_rppg"), maxDeepfake: try score("max_deepfake")),
            rolloutVersion: rolloutVersion,
            jws: jws
        )
    }
}

extension SdkSettings {
    /// Absent or null names no cohort; anything but a short list of distinct cohort names is refused.
    static func readCohorts(_ value: Any?) throws -> Set<String> {
        if value == nil || value is NSNull { return [] }
        guard let list = value as? [Any] else { throw SettingsRefused(reason: "cohorts must be a list") }
        let names = try list.map { item -> String in
            guard let s = item as? String, Cohort.isValid(s) else { throw SettingsRefused(reason: "cohorts must be names") }
            return s
        }
        guard names.count <= Cohort.maxCount, Set(names).count == names.count else {
            throw SettingsRefused(reason: "cohorts must be at most \(Cohort.maxCount) different names")
        }
        return Set(names)
    }
}

/// A cohort the bank's app names for its signed-in customer, such as staff (ADR-0058).
public enum Cohort {
    public static let maxCount = 8

    public static func isValid(_ name: String) -> Bool {
        name.range(of: "^[a-z][a-z0-9_]{1,19}$", options: .regularExpression) != nil
    }
}

/// The bank's app named something that can never be a cohort: a mistake for its developer.
public struct CohortInvalid: Error, Equatable { public let name: String }

/// The minimums built into this build of the SDK, per environment.
public struct Floors: Equatable {
    public let thresholds: Thresholds
    public let devicePolicy: DevicePolicy
}

/// Whether FacePal may run on this installation now, and if not, why.
public enum Availability: Equatable {
    public enum Reason: String { case noSettings = "NO_SETTINGS", settingsExpired = "SETTINGS_EXPIRED", switchedOff = "SWITCHED_OFF",
                                      notInRollout = "NOT_IN_ROLLOUT", sdkTooOld = "SDK_TOO_OLD" }

    /// The third value is the settings' rollout version, for the evidence (ADR-0062).
    case available(Thresholds, DevicePolicy, Int?)
    case unavailable(Reason, SdkSettings.Fallback)

    /// `cohort` is what the bank's app names for its signed-in customer; one the settings list lets
    /// the installation in whatever the percentage (ADR-0058). The kill switch and version still apply.
    public static func of(_ settings: SdkSettings?, now: Int64, sdkVersion: String, installId: String, floors: Floors,
                          cohort: String? = nil) -> Availability {
        guard let s = settings else { return .unavailable(.noSettings, .bankConfirmation) }
        if now >= s.expiresAt { return .unavailable(.settingsExpired, s.fallback) }
        if !s.enabled { return .unavailable(.switchedOff, s.fallback) }
        if SemVer.compare(sdkVersion, s.minSdkVersion) < 0 { return .unavailable(.sdkTooOld, s.fallback) }
        let inCohort = cohort.map { s.cohorts.contains($0) } ?? false
        if bucket(tenantId: s.tenantId, installId: installId) >= s.rolloutPercent && !inCohort { return .unavailable(.notInRollout, s.fallback) }
        return .available(s.thresholds.atLeast(floors.thresholds), s.devicePolicy.atLeast(floors.devicePolicy), s.rolloutVersion)
    }

    /// The same bucket the Android SDK computes, so a bank's rollout means the same on both.
    public static func bucket(tenantId: String, installId: String) -> Int {
        let h = digestSHA256("facepal-rollout.\(tenantId).\(installId)")
        return ((Int(h[0]) << 8) | Int(h[1])) % 100
    }
}

public enum SemVer {
    static func parse(_ v: String) -> [Int]? {
        let parts = v.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 3, parts.allSatisfy({ !$0.isEmpty && $0.allSatisfy(\.isASCII) && $0.allSatisfy(\.isNumber) }) else { return nil }
        return parts.compactMap { Int($0) }
    }

    /// Negative, zero or positive; an unreadable version sorts lowest (it is never "new enough").
    public static func compare(_ a: String, _ b: String) -> Int {
        guard let x = parse(a) else { return -1 }
        guard let y = parse(b) else { return 1 }
        for i in 0..<3 where x[i] != y[i] { return x[i] < y[i] ? -1 : 1 }
        return 0
    }
}
