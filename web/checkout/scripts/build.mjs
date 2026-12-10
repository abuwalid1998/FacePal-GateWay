// Builds dist/checkout.js (minified, no framework), checks the 30 KB budget and writes the
// subresource integrity hash the merchant pins (ADR-0021).
//   node scripts/build.mjs           build
//   node scripts/build.mjs --check   build to memory and compare with dist/ (CI: dist is current)
import { build } from "esbuild";
import { createHash } from "node:crypto";
import { readFileSync, writeFileSync, mkdirSync, existsSync } from "node:fs";
import { gzipSync } from "node:zlib";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const BUDGET = 30 * 1024;
const version = JSON.parse(readFileSync(join(root, "package.json"), "utf8")).version;

const out = await build({
  entryPoints: [join(root, "src/index.ts")],
  bundle: true,
  minify: true,
  format: "iife",
  target: ["es2020"],
  legalComments: "none",
  charset: "utf8",
  define: { __VERSION__: JSON.stringify(version) },
  banner: { js: `/*! FacePal checkout.js ${version} */` },
  write: false,
});
const js = out.outputFiles[0].contents;
const integrity = "sha384-" + createHash("sha384").update(js).digest("base64");
const manifest = {
  version,
  file: "checkout.js",
  path: `/checkout/${version}/checkout.js`,
  integrity,
  bytes: js.length,
  gzip_bytes: gzipSync(js).length,
  budget_bytes: BUDGET,
};

if (js.length >= BUDGET) {
  console.error(`checkout.js is ${js.length} bytes; the budget is under ${BUDGET}`);
  process.exit(1);
}

const dist = join(root, "dist");
if (process.argv.includes("--check")) {
  const file = join(dist, "checkout.js");
  if (!existsSync(file) || !Buffer.from(js).equals(readFileSync(file))) {
    console.error("dist/checkout.js is not what the sources build; run npm run build");
    process.exit(1);
  }
  console.log(`checkout.js ${js.length} bytes (gzip ${manifest.gzip_bytes}), ${integrity}: current`);
} else {
  mkdirSync(dist, { recursive: true });
  writeFileSync(join(dist, "checkout.js"), js);
  writeFileSync(join(dist, "checkout.js.sri"), integrity + "\n");
  writeFileSync(join(dist, "manifest.json"), JSON.stringify(manifest, null, 2) + "\n");
  console.log(`checkout.js ${js.length} bytes (gzip ${manifest.gzip_bytes}), ${integrity}`);
}
