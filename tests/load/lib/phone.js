// The scripted phone for the load tests (stage W, ADR-0051): the same enrolment and signed
// approval as tests/e2e/milestone1_test.go, written for k6 (and Node, for its unit tests). It
// uses only WebCrypto, which both give as the global `crypto`; k6 has no TextEncoder or Buffer,
// so UTF-8 and base64url are done here. Synthetic IDs and scores only: never a face.

const B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_';
const CROCKFORD = '0123456789ABCDEFGHJKMNPQRSTVWXYZ';

export function utf8(s) {
  const out = [];
  for (const ch of s) {
    let c = ch.codePointAt(0);
    if (c < 0x80) out.push(c);
    else if (c < 0x800) out.push(0xc0 | (c >> 6), 0x80 | (c & 63));
    else if (c < 0x10000) out.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 63), 0x80 | (c & 63));
    else out.push(0xf0 | (c >> 18), 0x80 | ((c >> 12) & 63), 0x80 | ((c >> 6) & 63), 0x80 | (c & 63));
  }
  return new Uint8Array(out);
}

export function b64url(input) {
  const b = input instanceof Uint8Array ? input : new Uint8Array(input);
  let s = '';
  for (let i = 0; i < b.length; i += 3) {
    const n = (b[i] << 16) | ((b[i + 1] || 0) << 8) | (b[i + 2] || 0);
    s += B64[(n >> 18) & 63] + B64[(n >> 12) & 63];
    if (i + 1 < b.length) s += B64[(n >> 6) & 63];
    if (i + 2 < b.length) s += B64[n & 63];
  }
  return s;
}

export function fromB64url(s) {
  const out = [];
  let n = 0;
  let bits = 0;
  for (const ch of s) {
    n = (n << 6) | B64.indexOf(ch);
    bits += 6;
    if (bits >= 8) {
      bits -= 8;
      out.push((n >> bits) & 255);
    }
  }
  return new Uint8Array(out);
}

/**
 * A P-256 JWK member as RFC 7518 wants it: exactly 32 bytes. k6's WebCrypto drops leading zero
 * bytes (about one key in 256), which the FPID vault rightly refuses.
 */
export function pad32(member) {
  const b = fromB64url(member);
  if (b.length >= 32) return member;
  const out = new Uint8Array(32);
  out.set(b, 32 - b.length);
  return b64url(out);
}

const json64 = (v) => b64url(utf8(JSON.stringify(v)));
const sha256 = async (bytes) => new Uint8Array(await crypto.subtle.digest('SHA-256', bytes));

/** A phone of one load customer (sim/seed LoadPopulation): a P-256 key made now. */
export async function newPhone(customer) {
  const keys = await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, true, ['sign', 'verify']);
  const pub = await crypto.subtle.exportKey('jwk', keys.publicKey);
  const jwk = { x: pad32(pub.x), y: pad32(pub.y) };
  // RFC 7638: the members in lexicographic order, no spaces.
  const keyId = b64url(await sha256(utf8(`{"crv":"P-256","kty":"EC","x":"${jwk.x}","y":"${jwk.y}"}`)));
  return { customer, token: `acct_tok_${customer}_1`, privateKey: keys.privateKey, jwk, keyId, deviceId: '', fpid: '' };
}

/**
 * A phone as JSON, to pass from k6's setup() to the VUs (setup data is copied as JSON). The
 * private key is made at test time and lives only in the k6 process.
 */
export async function exportPhone(p) {
  const priv = await crypto.subtle.exportKey('jwk', p.privateKey);
  for (const k of ['x', 'y', 'd']) priv[k] = pad32(priv[k]);
  return { customer: p.customer, token: p.token, jwk: p.jwk, keyId: p.keyId, deviceId: p.deviceId, fpid: p.fpid, priv };
}

export async function importPhone(o) {
  const privateKey = await crypto.subtle.importKey('jwk', o.priv, { name: 'ECDSA', namedCurve: 'P-256' }, false, ['sign']);
  return { customer: o.customer, token: o.token, jwk: o.jwk, keyId: o.keyId, deviceId: o.deviceId, fpid: o.fpid, privateKey };
}

/** The liveness evidence record of one face scan: scores only (base64url JSON). */
export function evidence(match = 0.97, deepfake = 0.02) {
  return json64({
    check_id: 'fc_01JF8Q2K9D4X7M5N3P2R6S8T0D',
    scores: { match, liveness: 0.99, rppg: 0.81, deepfake },
    camera_integrity: 'real',
    attestation: 'passed',
    model_version: 'facereader-0.1.0-mock',
    sdk_version: '1.0.0',
    device: { model: 'Pixel 9', os_version: '15', rooted: false },
    durations_ms: { capture: 400, match: 120, signing: 30 },
  });
}

/** createEnrolment as the bank sends it (payment-v1), with a sandbox attestation. */
export function enrolmentBody(p, now) {
  return {
    customer_ref: `${p.customer}-${p.keyId.slice(0, 8)}`,
    idplus_verified: true,
    device: {
      platform: 'android', model: 'Pixel 9', os_version: '15', sdk_version: '1.0.0',
      public_key: { kty: 'EC', crv: 'P-256', x: p.jwk.x, y: p.jwk.y },
      key_storage: 'strongbox',
      attestation: { type: 'sandbox', token: 'sandbox.' + p.keyId },
    },
    liveness_evidence: evidence(),
    consent: { accepted_at: now, wording_version: 'consent-ar-en-1.0', app_version: '5.12.0' },
    accounts: [{ type: 'account_token', reference: p.token, default: true }],
    limits: { per_payment: '500.00', per_day: '2000.00', currency: 'ILS' },
  };
}

/** The approval the SDK sends after the face check: the request as read, signed (ES256, r||s). */
export async function approvalBody(p, rq, signedAt) {
  const ev = evidence();
  const challenge = {
    ver: 1, request_id: rq.id, tenant_id: rq.tenant_id, amount: rq.amount, currency: rq.currency,
    merchant_id: rq.merchant.id, merchant_name: rq.merchant.name, terminal_id: rq.terminal_id,
    source_account_ref: p.token, nonce: rq.nonce, issued_at: rq.issued_at, signed_at: signedAt,
    device_id: p.deviceId, key_id: p.keyId, liveness_evidence_sha256: b64url(await sha256(fromB64url(ev))),
  };
  if (rq.step_up_required) challenge.step_up = true;
  const input = json64({ alg: 'ES256', kid: p.keyId, typ: 'facepal-approval+jws' }) + '.' + json64(challenge);
  const sig = await crypto.subtle.sign({ name: 'ECDSA', hash: 'SHA-256' }, p.privateKey, utf8(input));
  return { approval_jws: input + '.' + b64url(sig), liveness_evidence: ev };
}

/** What the SDK puts in X-FacePal-App-Attestation for one call through the edge (ADR-0020). */
export async function deviceProof(p, tenant, method, path, iat) {
  const jti = b64url(crypto.getRandomValues(new Uint8Array(16)));
  const input = json64({ alg: 'ES256', typ: 'facepal-device+jws', kid: p.keyId }) + '.' +
    json64({ tenant_id: tenant, htm: method, htu: path, iat, jti });
  const sig = await crypto.subtle.sign({ name: 'ECDSA', hash: 'SHA-256' }, p.privateKey, utf8(input));
  return input + '.' + b64url(sig);
}

/**
 * Phones needed for `rate` payments a second over `seconds`, round robin, so that no phone pays
 * more than `perTenMinutes` times in 10 minutes. The risk engine adds points from the third
 * payment of a device in 10 minutes (rules.velocity_max_10m); a load test must not trip it.
 */
export function fleetSize(rate, seconds, perTenMinutes = 2) {
  return Math.ceil((rate * Math.min(seconds, 600)) / perTenMinutes);
}

export const phoneFor = (iteration, fleet) => iteration % fleet;

/** Everyday amounts from 1.00 to 9.99, as decimal strings made from integer minor units. */
export function amountFor(i) {
  const minor = 100 + (i % 900);
  return `${Math.floor(minor / 100)}.${String(minor % 100).padStart(2, '0')}`;
}

/** Sums decimal strings with two places exactly (BigInt minor units). */
export function addAmounts(list) {
  let sum = 0n;
  for (const a of list) {
    if (!/^\d+\.\d{2}$/.test(a)) throw new Error(`not an amount with two places: ${a}`);
    sum += BigInt(a.replace('.', ''));
  }
  const s = sum.toString().padStart(3, '0');
  return `${s.slice(0, -2)}.${s.slice(-2)}`;
}

/** A fresh Idempotency-Key: the prefix and a random ULID-shaped tail. */
export function idempotencyKey(prefix) {
  const r = crypto.getRandomValues(new Uint8Array(26));
  let s = '';
  for (const b of r) s += CROCKFORD[b & 31];
  return `${prefix}-${s}`;
}
