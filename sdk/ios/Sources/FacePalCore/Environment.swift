import Foundation

public struct EnvironmentRefused: Error { public let reason: String }

/// Where the SDK talks to and whom it trusts. Certificate pins are part of the build, never of
/// remote settings (ADR-0020): SPKI SHA-256 pins, at least two per host (current and backup key).
public struct FacePalEnvironment {
    public let name: String
    public let apiBase: URL
    public let linkHost: String
    /// `sha256/<base64>` SPKI pins for `apiBase`'s host; empty only for a test stack with its own trust.
    public let pins: [String]
    public let floors: Floors
    public let sandboxAttestation: Bool

    public static let productionFloors = Floors(thresholds: .builtIn, devicePolicy: .strict)
    public static let sandboxFloors = Floors(thresholds: .builtIn, devicePolicy: .none)

    static let pinPattern = try! NSRegularExpression(pattern: "^sha256/[A-Za-z0-9+/]{43}=$")

    init(name: String, apiBase: URL, linkHost: String, pins: [String], floors: Floors, sandboxAttestation: Bool) throws {
        guard apiBase.scheme == "https" else { throw EnvironmentRefused(reason: "FacePal is reached over HTTPS only") }
        guard pins.allSatisfy(FacePalEnvironment.pinPattern.matches) else { throw EnvironmentRefused(reason: "pins are sha256/<base64>") }
        self.name = name
        self.apiBase = apiBase
        self.linkHost = linkHost
        self.pins = pins
        self.floors = floors
        self.sandboxAttestation = sandboxAttestation
    }

    /// The published environments; a build without pins refuses to start.
    public static func production() throws -> FacePalEnvironment {
        try published("production", "https://api.facepal.example", "pay.facepal.example", productionFloors, false, Pins.production)
    }

    public static func sandbox() throws -> FacePalEnvironment {
        try published("sandbox", "https://sandbox.api.facepal.example", "pay.sandbox.facepal.example", sandboxFloors, true, Pins.sandbox)
    }

    /// A local or test stack with its own certificate authority.
    public static func custom(apiBase: String, linkHost: String, pins: [String] = [], sandboxAttestation: Bool = true) throws -> FacePalEnvironment {
        guard let url = URL(string: apiBase) else { throw EnvironmentRefused(reason: "bad URL") }
        return try FacePalEnvironment(name: "custom", apiBase: url, linkHost: linkHost, pins: pins, floors: sandboxFloors, sandboxAttestation: sandboxAttestation)
    }

    static func published(_ name: String, _ api: String, _ link: String, _ floors: Floors, _ sandbox: Bool, _ pins: [String]) throws -> FacePalEnvironment {
        guard pins.count >= 2 else { throw EnvironmentRefused(reason: "this build has no certificate pins for \(name): refusing to start") }
        return try FacePalEnvironment(name: name, apiBase: URL(string: api)!, linkHost: link, pins: pins, floors: floors, sandboxAttestation: sandbox)
    }
}

/// Filled from the platform team's certificate inventory at release (as the Android pins.properties).
enum Pins {
    static let production: [String] = []
    static let sandbox: [String] = []
}
