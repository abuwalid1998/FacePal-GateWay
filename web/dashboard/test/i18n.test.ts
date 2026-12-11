import { describe, expect, it } from "vitest";
import { TEXTS, i18n } from "../src/i18n";
import { MODULES, groupKey, moduleKey } from "../src/modules";

describe("i18n", () => {
  it("CM-01 every text exists in English and Arabic, and Arabic is right to left", () => {
    const en = Object.keys(TEXTS.en).sort();
    expect(Object.keys(TEXTS.ar).sort()).toEqual(en);
    for (const k of en) expect(TEXTS.ar[k as keyof typeof TEXTS.ar].trim(), k).not.toBe("");
    for (const m of MODULES) {
      expect(TEXTS.en[moduleKey(m)]).toBeTruthy();
      expect(TEXTS.ar[groupKey(m.group)]).toBeTruthy();
    }
    expect(i18n("ar").dir).toBe("rtl");
    expect(i18n("en").dir).toBe("ltr");
  });

  it("fills in values", () => {
    expect(i18n("en").t("updatedAt", { time: "10:00" })).toBe("Updated 10:00");
  });
});
