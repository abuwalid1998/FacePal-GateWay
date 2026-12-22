// The BFF's Excel and PDF files use the same words as the screen (ADR-0072). The labels are this
// app's texts: when this fails, run `node scripts/report-labels.mjs` after changing them.
import { expect, it } from "vitest";
import stored from "../../../services/dashboard-bff/src/main/resources/report-labels.json";
import { TEXTS } from "../src/i18n";
import { reportLabels } from "../src/reports";

it("RP-F3 the report files' labels are the dashboard's own, in both languages", () => {
  expect(stored).toEqual({ en: reportLabels(TEXTS.en), ar: reportLabels(TEXTS.ar) });
});
