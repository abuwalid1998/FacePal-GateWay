import { describe, expect, it } from "vitest";
import { formatAmount, percent } from "../src/money";
import { LOCALES } from "../src/i18n";

describe("money", () => {
  it("formats decimal strings without floats, in both languages", () => {
    expect(formatAmount("1234567.89", "ILS", LOCALES.en)).toBe("1,234,567.89 ILS");
    expect(formatAmount("999999999999999.99", "ILS", LOCALES.en)).toBe("999,999,999,999,999.99 ILS");
    expect(formatAmount("87.50", "ILS", LOCALES.ar)).toMatch(/^87.50 ILS$/);
    expect(formatAmount("87.5", "ILS", LOCALES.en)).toBe("87.5 ILS"); // not a contract amount: shown as given
  });

  it("OV-07 percentages are correct to one decimal place", () => {
    expect(percent(2, 3)).toBe("66.7%");
    expect(percent(1, 8)).toBe("12.5%");
    expect(percent(0, 0)).toBe("–");
  });
});
