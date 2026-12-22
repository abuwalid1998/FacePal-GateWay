// Writes the BFF's report-labels.json from this app's texts (ADR-0072): node scripts/report-labels.mjs
import { writeFileSync } from "node:fs";
import { createServer } from "vite";

const server = await createServer({ server: { middlewareMode: true }, appType: "custom", logLevel: "error" });
try {
  const { TEXTS } = await server.ssrLoadModule("/src/i18n.ts");
  const { reportLabels } = await server.ssrLoadModule("/src/reports.ts");
  const labels = { en: reportLabels(TEXTS.en), ar: reportLabels(TEXTS.ar) };
  writeFileSync(new URL("../../../services/dashboard-bff/src/main/resources/report-labels.json", import.meta.url), JSON.stringify(labels, null, 1) + "\n");
} finally {
  await server.close();
}
