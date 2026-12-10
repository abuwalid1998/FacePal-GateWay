// A QR encoder for checkout.js (ADR-0021): byte mode, error correction M, versions 1 to 40, the
// best of the eight masks by the standard penalty rules (ISO/IEC 18004). Behind QrEncoder so a
// PMA "Quick" encoder can replace it. Tested by decoding every symbol with an independent decoder.

export interface QrMatrix {
  readonly size: number;
  /** True for a dark module. */
  get(x: number, y: number): boolean;
}

export interface QrEncoder {
  encode(text: string): QrMatrix;
}

// Error correction M, index = version.
const ECC_PER_BLOCK = [0, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26, 26, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28];
const BLOCKS = [0, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16, 17, 17, 18, 20, 21, 23, 25, 26, 28, 29, 31, 33, 35, 37, 38, 40, 43, 45, 47, 49];
const FORMAT_M = 0;

function rawModules(v: number): number {
  let r = (16 * v + 128) * v + 64;
  if (v >= 2) {
    const n = Math.floor(v / 7) + 2;
    r -= (25 * n - 10) * n - 55;
    if (v >= 7) r -= 36;
  }
  return r;
}

/** Data codewords a version holds at error correction M. */
export function dataCodewords(v: number): number {
  return Math.floor(rawModules(v) / 8) - ECC_PER_BLOCK[v] * BLOCKS[v];
}

/** The most bytes a version holds in byte mode at error correction M. */
export function byteCapacity(v: number): number {
  return Math.floor((dataCodewords(v) * 8 - 4 - (v < 10 ? 8 : 16)) / 8);
}

function gfMul(x: number, y: number): number {
  let z = 0;
  for (let i = 7; i >= 0; i--) {
    z = (z << 1) ^ ((z >>> 7) * 0x11d);
    z ^= ((y >>> i) & 1) * x;
  }
  return z;
}

function rsDivisor(degree: number): number[] {
  const r = new Array<number>(degree).fill(0);
  r[degree - 1] = 1;
  let root = 1;
  for (let i = 0; i < degree; i++) {
    for (let j = 0; j < degree; j++) {
      r[j] = gfMul(r[j], root);
      if (j + 1 < degree) r[j] ^= r[j + 1];
    }
    root = gfMul(root, 2);
  }
  return r;
}

function rsRemainder(data: number[], div: number[]): number[] {
  const r = new Array<number>(div.length).fill(0);
  for (const b of data) {
    const f = b ^ (r.shift() as number);
    r.push(0);
    div.forEach((d, i) => (r[i] ^= gfMul(d, f)));
  }
  return r;
}

function codewords(bytes: Uint8Array): { version: number; words: number[] } {
  let version = 1;
  while (bytes.length > byteCapacity(version)) {
    if (++version > 40) throw new RangeError("text too long for a QR code");
  }
  const bits: number[] = [];
  const put = (val: number, len: number) => {
    for (let i = len - 1; i >= 0; i--) bits.push((val >>> i) & 1);
  };
  put(4, 4);
  put(bytes.length, version < 10 ? 8 : 16);
  bytes.forEach((b) => put(b, 8));
  const cap = dataCodewords(version) * 8;
  put(0, Math.min(4, cap - bits.length));
  put(0, (8 - (bits.length % 8)) % 8);
  for (let pad = 0xec; bits.length < cap; pad ^= 0xec ^ 0x11) put(pad, 8);
  const data: number[] = [];
  for (let i = 0; i < bits.length; i += 8) data.push(parseInt(bits.slice(i, i + 8).join(""), 2));

  const n = BLOCKS[version];
  const eccLen = ECC_PER_BLOCK[version];
  const raw = Math.floor(rawModules(version) / 8);
  const shortBlocks = n - (raw % n);
  const shortLen = Math.floor(raw / n);
  const div = rsDivisor(eccLen);
  const blocks: number[][] = [];
  for (let i = 0, k = 0; i < n; i++) {
    const d = data.slice(k, k + shortLen - eccLen + (i < shortBlocks ? 0 : 1));
    k += d.length;
    const ecc = rsRemainder(d, div);
    if (i < shortBlocks) d.push(0);
    blocks.push(d.concat(ecc));
  }
  const words: number[] = [];
  for (let i = 0; i < blocks[0].length; i++) {
    blocks.forEach((b, j) => {
      if (i !== shortLen - eccLen || j >= shortBlocks) words.push(b[i]);
    });
  }
  return { version, words };
}

class Grid implements QrMatrix {
  readonly size: number;
  readonly dark: boolean[];
  readonly fixed: boolean[];
  constructor(size: number) {
    this.size = size;
    this.dark = new Array<boolean>(size * size).fill(false);
    this.fixed = new Array<boolean>(size * size).fill(false);
  }
  get(x: number, y: number): boolean {
    return this.dark[y * this.size + x];
  }
  set(x: number, y: number, on: boolean): void {
    this.dark[y * this.size + x] = on;
    this.fixed[y * this.size + x] = true;
  }
}

function functionPatterns(g: Grid, version: number): void {
  const s = g.size;
  for (let i = 0; i < s; i++) {
    g.set(6, i, i % 2 === 0);
    g.set(i, 6, i % 2 === 0);
  }
  for (const [cx, cy] of [[3, 3], [s - 4, 3], [3, s - 4]]) {
    for (let dy = -4; dy <= 4; dy++) {
      for (let dx = -4; dx <= 4; dx++) {
        const d = Math.max(Math.abs(dx), Math.abs(dy));
        const x = cx + dx;
        const y = cy + dy;
        if (x >= 0 && x < s && y >= 0 && y < s) g.set(x, y, d !== 2 && d !== 4);
      }
    }
  }
  const pos = alignment(version, s);
  const last = pos.length - 1;
  pos.forEach((x, i) =>
    pos.forEach((y, j) => {
      if ((i === 0 && j === 0) || (i === 0 && j === last) || (i === last && j === 0)) return;
      for (let dy = -2; dy <= 2; dy++) {
        for (let dx = -2; dx <= 2; dx++) g.set(x + dx, y + dy, Math.max(Math.abs(dx), Math.abs(dy)) !== 1);
      }
    }),
  );
  format(g, 0);
  if (version >= 7) {
    let r = version;
    for (let i = 0; i < 12; i++) r = (r << 1) ^ ((r >>> 11) * 0x1f25);
    const bits = (version << 12) | r;
    for (let i = 0; i < 18; i++) {
      const on = ((bits >>> i) & 1) !== 0;
      const a = s - 11 + (i % 3);
      const b = Math.floor(i / 3);
      g.set(a, b, on);
      g.set(b, a, on);
    }
  }
}

function alignment(version: number, size: number): number[] {
  if (version === 1) return [];
  const n = Math.floor(version / 7) + 2;
  const step = Math.floor((version * 8 + n * 3 + 5) / (n * 4 - 4)) * 2;
  const out = [6];
  for (let p = size - 7; out.length < n; p -= step) out.splice(1, 0, p);
  return out;
}

function format(g: Grid, mask: number): void {
  const data = (FORMAT_M << 3) | mask;
  let r = data;
  for (let i = 0; i < 10; i++) r = (r << 1) ^ ((r >>> 9) * 0x537);
  const bits = ((data << 10) | r) ^ 0x5412;
  const bit = (i: number) => ((bits >>> i) & 1) !== 0;
  const s = g.size;
  for (let i = 0; i <= 5; i++) g.set(8, i, bit(i));
  g.set(8, 7, bit(6));
  g.set(8, 8, bit(7));
  g.set(7, 8, bit(8));
  for (let i = 9; i < 15; i++) g.set(14 - i, 8, bit(i));
  for (let i = 0; i < 8; i++) g.set(s - 1 - i, 8, bit(i));
  for (let i = 8; i < 15; i++) g.set(8, s - 15 + i, bit(i));
  g.set(8, s - 8, true);
}

function place(g: Grid, words: number[]): void {
  const s = g.size;
  let i = 0;
  for (let right = s - 1; right >= 1; right -= 2) {
    if (right === 6) right = 5;
    for (let v = 0; v < s; v++) {
      for (let j = 0; j < 2; j++) {
        const x = right - j;
        const y = ((right + 1) & 2) === 0 ? s - 1 - v : v;
        if (!g.fixed[y * s + x] && i < words.length * 8) {
          g.dark[y * s + x] = ((words[i >>> 3] >>> (7 - (i & 7))) & 1) !== 0;
          i++;
        }
      }
    }
  }
}

const MASKS: ((x: number, y: number) => boolean)[] = [
  (x, y) => (x + y) % 2 === 0,
  (_x, y) => y % 2 === 0,
  (x) => x % 3 === 0,
  (x, y) => (x + y) % 3 === 0,
  (x, y) => (Math.floor(x / 3) + Math.floor(y / 2)) % 2 === 0,
  (x, y) => ((x * y) % 2) + ((x * y) % 3) === 0,
  (x, y) => (((x * y) % 2) + ((x * y) % 3)) % 2 === 0,
  (x, y) => (((x + y) % 2) + ((x * y) % 3)) % 2 === 0,
];

function applyMask(g: Grid, m: number): void {
  const s = g.size;
  for (let y = 0; y < s; y++) {
    for (let x = 0; x < s; x++) {
      if (!g.fixed[y * s + x] && MASKS[m](x, y)) g.dark[y * s + x] = !g.dark[y * s + x];
    }
  }
}

function penalty(g: Grid): number {
  const s = g.size;
  let score = 0;
  let dark = 0;
  const finder = [true, false, true, true, true, false, true];
  for (let pass = 0; pass < 2; pass++) {
    for (let a = 0; a < s; a++) {
      const line: boolean[] = [];
      for (let b = 0; b < s; b++) line.push(pass === 0 ? g.get(b, a) : g.get(a, b));
      let run = 1;
      for (let b = 1; b <= s; b++) {
        if (b < s && line[b] === line[b - 1]) {
          run++;
        } else {
          if (run >= 5) score += run - 2;
          run = 1;
        }
      }
      // 1:1:3:1:1 with four light modules on one side (outside the symbol counts as light).
      for (let b = 0; b + 7 <= s; b++) {
        if (!finder.every((f, k) => line[b + k] === f)) continue;
        const lightBefore = [1, 2, 3, 4].every((k) => b - k < 0 || !line[b - k]);
        const lightAfter = [0, 1, 2, 3].every((k) => b + 7 + k >= s || !line[b + 7 + k]);
        if (lightBefore || lightAfter) score += 40;
      }
    }
  }
  for (let y = 0; y < s; y++) {
    for (let x = 0; x < s; x++) {
      const c = g.get(x, y);
      if (c) dark++;
      if (x + 1 < s && y + 1 < s && c === g.get(x + 1, y) && c === g.get(x, y + 1) && c === g.get(x + 1, y + 1)) score += 3;
    }
  }
  const total = s * s;
  score += (Math.ceil(Math.abs(dark * 20 - total * 10) / total) - 1) * 10;
  return score;
}

/** Byte mode, error correction M, smallest version, lowest-penalty mask. */
export const qrEncoder: QrEncoder = {
  encode(text: string): QrMatrix {
    const { version, words } = codewords(new TextEncoder().encode(text));
    const size = version * 4 + 17;
    let best: Grid | null = null;
    let bestScore = Infinity;
    for (let m = 0; m < 8; m++) {
      const g = new Grid(size);
      functionPatterns(g, version);
      place(g, words);
      applyMask(g, m);
      format(g, m);
      const sc = penalty(g);
      if (sc < bestScore) {
        best = g;
        bestScore = sc;
      }
    }
    return best as Grid;
  },
};
