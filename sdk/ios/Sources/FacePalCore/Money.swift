import Foundation

/// Money is a decimal string plus an ISO 4217 code (CLAUDE.md). Never a float, not even for display.
public struct Money: Equatable {
    public let amount: String
    public let currency: String

    static let amountPattern = try! NSRegularExpression(pattern: "^(0|[1-9][0-9]{0,11})\\.[0-9]{2}$")
    static let currencyPattern = try! NSRegularExpression(pattern: "^[A-Z]{3}$")

    public init?(amount: String, currency: String) {
        guard Money.amountPattern.matches(amount), Money.currencyPattern.matches(currency) else { return nil }
        self.amount = amount
        self.currency = currency
    }

    public var value: Decimal { Decimal(string: amount, locale: Locale(identifier: "en_US_POSIX"))! }

    /// For screens only, per locale; Arabic screens get Arabic-Indic digits.
    public func display(locale: Locale) -> String {
        let f = NumberFormatter()
        f.locale = locale
        f.numberStyle = .currency
        f.currencyCode = currency
        f.minimumFractionDigits = 2
        f.maximumFractionDigits = 2
        return f.string(from: NSDecimalNumber(string: amount, locale: Locale(identifier: "en_US_POSIX"))) ?? "\(amount) \(currency)"
    }
}

extension NSRegularExpression {
    func matches(_ s: String) -> Bool { firstMatch(in: s, range: NSRange(s.startIndex..., in: s)) != nil }
}

enum Time {
    private static let plain: ISO8601DateFormatter = {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime]
        return f
    }()

    private static let fractional: ISO8601DateFormatter = {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return f
    }()

    static func parse(_ s: String) -> Date? { plain.date(from: s) ?? fractional.date(from: s) }

    /// Whole seconds, UTC, `Z`.
    static func format(_ d: Date) -> String { plain.string(from: Date(timeIntervalSince1970: d.timeIntervalSince1970.rounded(.down))) }
}
