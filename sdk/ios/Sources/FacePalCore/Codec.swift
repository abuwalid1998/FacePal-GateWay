import Crypto
import Foundation

enum B64 {
    static func url(_ data: Data) -> String {
        data.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    static func url(_ text: String) -> String { url(Data(text.utf8)) }

    /// Strict base64url: no padding, no other alphabet.
    static func decodeURL(_ s: String) -> Data? {
        guard !s.isEmpty, s.allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "-" || $0 == "_") }) else { return nil }
        var b = s.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while b.count % 4 != 0 { b += "=" }
        return Data(base64Encoded: b)
    }

    static func std(_ data: Data) -> String { data.base64EncodedString() }
}

func digestSHA256(_ data: Data) -> Data { Data(SHA256.hash(data: data)) }

func digestSHA256(_ text: String) -> Data { digestSHA256(Data(text.utf8)) }

/// A JSON string literal.
func quote(_ s: String) -> String {
    var out = "\""
    for u in s.unicodeScalars {
        switch u {
        case "\"": out += "\\\""
        case "\\": out += "\\\\"
        case "\n": out += "\\n"
        case "\r": out += "\\r"
        case "\t": out += "\\t"
        case _ where u.value < 0x20: out += String(format: "\\u%04x", u.value)
        default: out.unicodeScalars.append(u)
        }
    }
    return out + "\""
}

/// A parsed JSON object with typed, strict reads: a number is never read as a string or a bool.
struct JSONObject {
    let raw: [String: Any]

    init?(_ data: Data) {
        guard let o = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
        raw = o
    }

    init(raw: [String: Any]) { self.raw = raw }

    var keys: [String] { Array(raw.keys) }

    func str(_ k: String) -> String? { raw[k] as? String }

    func object(_ k: String) -> JSONObject? { (raw[k] as? [String: Any]).map(JSONObject.init(raw:)) }

    func array(_ k: String) -> [Any]? { raw[k] as? [Any] }

    func int(_ k: String) -> Int64? {
        guard let n = raw[k] as? NSNumber, !isBool(n) else { return nil }
        let d = n.doubleValue
        guard d.rounded() == d, abs(d) < 9.0e15 else { return nil }
        return n.int64Value
    }

    func bool(_ k: String) -> Bool? {
        guard let n = raw[k] as? NSNumber, isBool(n) else { return nil }
        return n.boolValue
    }

    private func isBool(_ n: NSNumber) -> Bool {
        #if canImport(Darwin)
        return CFGetTypeID(n) == CFBooleanGetTypeID()
        #else
        // swift-corelibs-foundation gives JSON booleans the objCType of a C char; numbers never get it.
        return String(cString: n.objCType) == "c"
        #endif
    }
}
