// Unit tests for the k6 phone library (stage W, ADR-0051), run with Node's own test runner:
//   node --test 'tests/load/lib/*.test.js'
// k6 and Node 22 both give the library WebCrypto, so the signatures checked here are the ones
// the load tests send. Test names start with the design target (4.12) or the rule they prove.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createHash, createPublicKey, verify } from 'node:crypto';
import {
  utf8, b64url, fromB64url, newPhone, enrolmentBody, evidence, approvalBody,
  fleetSize, phoneFor, amountFor, addAmounts, idempotencyKey, deviceProof, exportPhone, importPhone, pad32,
} from './phone.js';

test('enrolment: the key ID is the RFC 7638 thumbprint of the public key', async () => {
  const p = await newPhone('cus_load_00001');
  const canonical = `{"crv":"P-256","kty":"EC","x":"${p.jwk.x}","y":"${p.jwk.y}"}`;
  assert.equal(p.keyId, createHash('sha256').update(canonical).digest('base64url'));
  assert.equal(p.token, 'acct_tok_cus_load_00001_1');
});

test('enrolment: the body carries public key members only, scores only, and limits as decimal strings', async () => {
  const p = await newPhone('cus_load_00002');
  const body = enrolmentBody(p, '2026-12-18T10:00:00Z');
  assert.deepEqual(Object.keys(body.device.public_key).sort(), ['crv', 'kty', 'x', 'y']);
  assert.equal(body.device.attestation.token, 'sandbox.' + p.keyId);
  assert.equal(body.accounts[0].reference, p.token);
  assert.equal(body.limits.per_payment, '500.00');
  assert.equal(typeof body.limits.per_day, 'string');
  assert.match(body.customer_ref, /^cus_load_00002-/);
  const ev = JSON.parse(Buffer.from(body.liveness_evidence, 'base64url').toString());
  assert.deepEqual(Object.keys(ev.scores).sort(), ['deepfake', 'liveness', 'match', 'rppg']);
  const names = [];
  const walk = (o) => Object.entries(o).forEach(([k, v]) => (names.push(k), v && typeof v === 'object' && walk(v)));
  walk(body);
  for (const n of names) assert.doesNotMatch(n, /image|face|template|frame|photo|video/, n);
});

test('approval: the JWS is ES256 over the request as read, and verifies with the enrolled key', async () => {
  const p = await newPhone('cus_load_00003');
  p.deviceId = 'dev_01JTEST';
  const rq = {
    id: 'prq_1', tenant_id: 'sbka', merchant: { id: 'mer_001', name: 'Sandbox Shop' }, terminal_id: 'term_001_01',
    amount: '12.34', currency: 'ILS', nonce: 'n0', issued_at: '2026-12-18T10:00:00Z', step_up_required: false,
  };
  const body = await approvalBody(p, rq, '2026-12-18T10:00:01Z');
  const [h, pl, sig] = body.approval_jws.split('.');
  assert.deepEqual(JSON.parse(Buffer.from(h, 'base64url')), { alg: 'ES256', kid: p.keyId, typ: 'facepal-approval+jws' });
  const claims = JSON.parse(Buffer.from(pl, 'base64url'));
  assert.equal(claims.amount, '12.34');
  assert.equal(claims.request_id, 'prq_1');
  assert.equal(claims.source_account_ref, p.token);
  assert.equal(claims.device_id, 'dev_01JTEST');
  assert.equal(claims.step_up, undefined);
  const evSum = createHash('sha256').update(Buffer.from(body.liveness_evidence, 'base64url')).digest('base64url');
  assert.equal(claims.liveness_evidence_sha256, evSum);
  const key = createPublicKey({ key: { kty: 'EC', crv: 'P-256', x: p.jwk.x, y: p.jwk.y }, format: 'jwk' });
  const ok = verify('sha256', Buffer.from(h + '.' + pl), { key, dsaEncoding: 'ieee-p1363' }, Buffer.from(sig, 'base64url'));
  assert.ok(ok, 'the signature does not verify');
});

test('approval: after a step-up the phone signs step_up: true', async () => {
  const p = await newPhone('cus_load_00004');
  const body = await approvalBody(p, { id: 'prq_2', merchant: {}, step_up_required: true }, '2026-12-18T10:00:01Z');
  const claims = JSON.parse(Buffer.from(body.approval_jws.split('.')[1], 'base64url'));
  assert.equal(claims.step_up, true);
});

test('4.12 throughput: the fleet keeps each phone under the risk engine velocity rule', () => {
  // 3 payments a device in 10 minutes is the rule (rules.velocity_max_10m); the fleet allows 2.
  assert.equal(fleetSize(20, 120), 1200);
  assert.equal(fleetSize(2000, 3600), 600000);
  assert.equal(fleetSize(1, 10), 5);
  const n = fleetSize(50, 300);
  const uses = new Map();
  for (let i = 0; i < 50 * 300; i++) uses.set(phoneFor(i, n), (uses.get(phoneFor(i, n)) || 0) + 1);
  assert.equal(uses.size, n);
  assert.ok(Math.max(...uses.values()) <= 2);
});

test('money: amounts are decimal strings and add up with integers, never floats', () => {
  const a = Array.from({ length: 1000 }, (_, i) => amountFor(i));
  for (const s of a) assert.match(s, /^\d+\.\d{2}$/);
  assert.equal(amountFor(0), '1.00');
  assert.equal(amountFor(898), '9.98');
  assert.equal(addAmounts(['0.10', '0.20', '0.30']), '0.60');
  assert.equal(addAmounts(['99999999999999.99', '0.01']), '100000000000000.00');
  assert.equal(addAmounts([]), '0.00');
  assert.throws(() => addAmounts(['1.5']));
});

test('idempotency: every write gets its own key', () => {
  const keys = new Set(Array.from({ length: 1000 }, () => idempotencyKey('load')));
  assert.equal(keys.size, 1000);
  for (const k of keys) assert.match(k, /^load-[0-9A-Z]{26}$/);
});

test('encoding: base64url and UTF-8 round-trip without TextEncoder (k6 has none)', () => {
  const s = 'Sandbox متجر ✓';
  assert.deepEqual(Buffer.from(utf8(s)), Buffer.from(s, 'utf8'));
  const bytes = new Uint8Array(256).map((_, i) => i);
  assert.equal(b64url(bytes), Buffer.from(bytes).toString('base64url'));
  assert.deepEqual(Buffer.from(fromB64url(b64url(bytes))), Buffer.from(bytes));
});

test('edge: the device proof binds the tenant, method, path and time, signed by the device key (ADR-0020)', async () => {
  const p = await newPhone('cus_load_00005');
  const a = await deviceProof(p, 'sbkb', 'GET', '/v1/payment-requests/prq_1', 1766052000);
  const b = await deviceProof(p, 'sbkb', 'GET', '/v1/payment-requests/prq_1', 1766052000);
  const [h, pl, sig] = a.split('.');
  assert.deepEqual(JSON.parse(Buffer.from(h, 'base64url')), { alg: 'ES256', typ: 'facepal-device+jws', kid: p.keyId });
  const claims = JSON.parse(Buffer.from(pl, 'base64url'));
  assert.deepEqual({ ...claims, jti: undefined }, { tenant_id: 'sbkb', htm: 'GET', htu: '/v1/payment-requests/prq_1', iat: 1766052000, jti: undefined });
  assert.notEqual(claims.jti, JSON.parse(Buffer.from(b.split('.')[1], 'base64url')).jti, 'a proof is used once');
  const key = createPublicKey({ key: { kty: 'EC', crv: 'P-256', x: p.jwk.x, y: p.jwk.y }, format: 'jwk' });
  assert.ok(verify('sha256', Buffer.from(h + '.' + pl), { key, dsaEncoding: 'ieee-p1363' }, Buffer.from(sig, 'base64url')));
});

test('setup: a phone passed to the VUs as JSON signs as the original did', async () => {
  const p = await newPhone('cus_load_00006');
  p.deviceId = 'dev_X';
  p.fpid = 'fpid_X';
  const copy = await importPhone(JSON.parse(JSON.stringify(await exportPhone(p))));
  assert.equal(copy.keyId, p.keyId);
  assert.equal(copy.deviceId, 'dev_X');
  assert.equal(copy.token, p.token);
  const proof = await deviceProof(copy, 'sbkb', 'GET', '/x', 1);
  const [h, pl, sig] = proof.split('.');
  const key = createPublicKey({ key: { kty: 'EC', crv: 'P-256', x: p.jwk.x, y: p.jwk.y }, format: 'jwk' });
  assert.ok(verify('sha256', Buffer.from(h + '.' + pl), { key, dsaEncoding: 'ieee-p1363' }, Buffer.from(sig, 'base64url')));
});

test('enrolment: a coordinate with a leading zero byte is sent as 32 bytes (k6 exports it short)', () => {
  const short = b64url(new Uint8Array(31).fill(7));
  const padded = pad32(short);
  assert.equal(padded.length, 43);
  assert.deepEqual([...fromB64url(padded)], [0, ...new Array(31).fill(7)]);
  const full = b64url(new Uint8Array(32).fill(9));
  assert.equal(pad32(full), full);
});
