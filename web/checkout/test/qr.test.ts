import { test } from "node:test";
import assert from "node:assert/strict";
import jsQR from "jsqr";
import { byteCapacity, qrEncoder, type QrMatrix } from "../src/qr.ts";

/** Draws the symbol with its quiet zone and decodes it with jsQR, an independent decoder. */
function scan(m: QrMatrix, scale = 3): string | null {
  const side = (m.size + 8) * scale;
  const px = new Uint8ClampedArray(side * side * 4).fill(255);
  for (let y = 0; y < m.size; y++) {
    for (let x = 0; x < m.size; x++) {
      if (!m.get(x, y)) continue;
      for (let dy = 0; dy < scale; dy++) {
        for (let dx = 0; dx < scale; dx++) {
          const o = (((y + 4) * scale + dy) * side + (x + 4) * scale + dx) * 4;
          px[o] = px[o + 1] = px[o + 2] = 0;
        }
      }
    }
  }
  return jsQR(px, side, side, { inversionAttempts: "dontInvert" })?.data ?? null;
}

const link =
  "https://pay.sandbox.facepal.example/r/rq_01JF8Q2K9D4X7M5N3P2R6S8T0A?sig=" +
  "eyJhbGciOiJFUzI1NiIsInR5cCI6ImZhY2VwYWwtbGluaytqd3MiLCJraWQiOiJsaW5rLWtleS0xIn0." +
  "x".repeat(300) +
  "." +
  "y".repeat(86);

test("a signed link scans back exactly", () => {
  const m = qrEncoder.encode(link);
  assert.equal(scan(m), link);
});

test("capacities at error correction M match the standard", () => {
  // ISO/IEC 18004 table 7, byte mode, level M.
  assert.deepEqual([1, 2, 5, 10, 20, 40].map(byteCapacity), [14, 26, 84, 213, 666, 2331]);
});

test("every version from 1 to 40 encodes and decodes", () => {
  for (let v = 1; v <= 40; v++) {
    const n = byteCapacity(v);
    const text = Array.from({ length: n }, (_, i) => "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~"[(i * 7 + v) % 39]).join("");
    const m = qrEncoder.encode(text);
    assert.equal(m.size, v * 4 + 17, `version ${v}`);
    assert.equal(scan(m, v > 25 ? 2 : 3), text, `version ${v}`);
  }
});

test("UTF-8 text survives", () => {
  const text = "فيس بال https://pay.facepal.example/r/x";
  assert.equal(scan(qrEncoder.encode(text)), text);
});

test("too much text is refused", () => {
  assert.throws(() => qrEncoder.encode("x".repeat(byteCapacity(40) + 1)), RangeError);
});
