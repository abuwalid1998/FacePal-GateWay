// FacePal payments under load (stage W, W.1, ADR-0051): the in-store flow, the online flow and
// refunds, as k6 constant-arrival-rate scenarios, with the targets of design 4.12 as thresholds.
//
//   in_store  the POS asks for a payment, the phone reads and approves it through the edge, the
//             POS polls the payment until APPROVED (tap_to_approved)
//   online    the merchant asks through merchant-v1, the phone approves, the merchant long-polls
//             the result
//   refunds   an in-store payment, then the merchant refunds it in full through merchant-v1
//
// RATE (payments a second, all scenarios together), DURATION (2m), MIX (70,25,5). The phones are
// enrolled in setup(): one per load customer (the bank simulator's LOAD_CUSTOMERS), each paying
// at most twice in 10 minutes. tests/load/run-payments.sh runs this against the local stack;
// in staging set the URLs below and EDGE_ONLY=1 (see tests/load/README.md).
//
// Synthetic payers, sandbox attestations and scores only: no customer data, no face data.
import http from 'k6/http';
import exec from 'k6/execution';
import { check, sleep } from 'k6';
import { Counter, Trend, Rate } from 'k6/metrics';
import {
  newPhone, enrolmentBody, approvalBody, deviceProof, exportPhone, importPhone, amountFor, idempotencyKey,
} from './lib/phone.js';
import { plan, seconds } from './lib/plan.js';

const E = __ENV;
const RATE = parseFloat(E.RATE || '10');
const DURATION = E.DURATION || '2m';
const VUS_PER_RATE = Number(E.VUS_PER_RATE || 15); // VUs per payment a second: covers a 15 s tap to result
const PLAN = plan(RATE, E.MIX || '70,25,5', seconds(DURATION));
const CUSTOMERS = parseInt(E.LOAD_CUSTOMERS || '0', 10);
const OFFSET = parseInt(E.CUSTOMER_OFFSET || '0', 10);

// Where each party reaches FacePal. Locally the POS and merchant calls go to the services with
// the headers the cell router sets after it authenticated them (as tests/e2e does); the phones
// always go through the edge with device proofs.
const PHONE_URL = E.PHONE_URL || 'https://127.0.0.1:8445';
const ENROL_URL = E.ENROL_URL || 'http://127.0.0.1:18081/local';
const POS_URL = E.POS_URL || 'http://127.0.0.1:8097';
const ENGINE_URL = E.ENGINE_URL || 'http://127.0.0.1:8098';
const MERCHANT_URL = E.MERCHANT_URL || 'http://127.0.0.1:8099';
const EDGE_ONLY = E.EDGE_ONLY === '1';
const PAYER_BANK = E.PAYER_BANK || 'sbkb';
const MERCHANT_BANK = E.MERCHANT_BANK || 'sbka';
const MERCHANT_ID = E.MERCHANT_ID || 'mer_001';
const TERMINAL_ID = E.TERMINAL_ID || 'term_001_01';
const MERCHANT_CLIENT = `mer.${MERCHANT_BANK}.${MERCHANT_ID}`;

const tapToApproved = new Trend('tap_to_approved', true);
const gatewayWork = new Trend('gateway_work', true);
const refundAccept = new Trend('refund_accept', true);
const approved = new Counter('payments_approved');
const notApproved = new Counter('payments_not_approved');
const refunds = new Counter('refunds_accepted');
const stepUps = new Counter('step_ups');
const paymentOk = new Rate('payment_ok');

const scenarios = {};
for (const [name, s] of Object.entries(PLAN.scenarios)) {
  scenarios[name] = {
    executor: 'constant-arrival-rate',
    exec: name,
    rate: s.perMinute,
    timeUnit: '1m',
    duration: DURATION,
    // Starting a VU mid-run copies every phone and can drop an iteration, so most are started up front.
    preAllocatedVUs: Math.max(10, Math.ceil((s.perMinute / 60) * 8)),
    // Each VU holds a copy of every phone, so VUs are capped: a run that needs more shows as
    // dropped_iterations rather than taking the machine down (the 50/s local run, ADR-0051).
    maxVUs: Math.max(50, Math.ceil((s.perMinute / 60) * VUS_PER_RATE)),
  };
}

export const options = {
  scenarios,
  setupTimeout: E.SETUP_TIMEOUT || '15m',
  thresholds: {
    tap_to_approved: [`med<${E.TAP_MEDIAN_MS || 6000}`],
    gateway_work: [`p(95)<${E.GATEWAY_P95_MS || 300}`],
    payment_ok: [`rate>${E.OK_RATE || 0.999}`],
    http_req_failed: [`rate<${E.FAILED_RATE || 0.001}`],
    // Every planned payment was started: a run short of VUs did not reach its rate.
    dropped_iterations: ['count==0'],
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  // The edge's certificate comes from the run's CA (SSL_CERT_FILE); never skip verification.
  insecureSkipTLSVerify: false,
};
// In staging the POS reaches the edge with its terminal certificate (mTLS).
if (E.TERMINAL_CERT) options.tlsAuth = [{ cert: open(E.TERMINAL_CERT), key: open(E.TERMINAL_KEY) }];

const json = { 'Content-Type': 'application/json' };
const writeHeaders = (extra) => Object.assign({ 'Idempotency-Key': idempotencyKey('load') }, json, extra);
const pos = () => (EDGE_ONLY ? {} : { 'X-FacePal-Tenant': MERCHANT_BANK });
const merchant = () => (EDGE_ONLY ? { Authorization: `Bearer ${E.MERCHANT_TOKEN}` } : {
  'X-FacePal-Tenant': MERCHANT_BANK, 'X-FacePal-Caller': 'merchant', 'X-FacePal-Client': MERCHANT_CLIENT,
});
// A step-up answers the approval 403 STEP_UP_REQUIRED: expected, not a failed request.
const approvalStatuses = http.expectedStatuses(202, 403);

export async function setup() {
  if (PLAN.phones > CUSTOMERS) {
    throw new Error(`this run needs ${PLAN.phones} phones; start the bank simulator with LOAD_CUSTOMERS >= ${PLAN.phones}`);
  }
  if (!EDGE_ONLY && E.WEBHOOK_URL) {
    // Sandbox keys for the merchant, with webhooks to a sink: the online flow needs a client.
    const r = http.post(`${MERCHANT_URL}/internal/v1/sandbox/merchants/${MERCHANT_ID}/keys`,
      JSON.stringify({ webhook_url: E.WEBHOOK_URL }), { headers: writeHeaders({}) });
    if (r.status !== 201) throw new Error(`sandbox keys: ${r.status}`);
  }
  const phones = [];
  const started = Date.now();
  for (let i = 0; i < PLAN.phones; i += 25) {
    const batch = [];
    for (let j = i; j < Math.min(i + 25, PLAN.phones); j++) {
      batch.push(await newPhone(`cus_load_${String(OFFSET + j + 1).padStart(5, '0')}`));
    }
    const now = new Date().toISOString().replace(/\.\d+Z$/, 'Z');
    // Each enrolment keeps its Idempotency-Key; one refused with 429 is sent again after
    // Retry-After, as the bank's connector would.
    const reqs = batch.map((p) => ['POST', `${ENROL_URL}/v1/enrolments`, JSON.stringify(enrolmentBody(p, now)),
      { headers: writeHeaders({}), tags: { name: 'enrol' }, responseCallback: http.expectedStatuses(201, 429) }]);
    const done = new Array(batch.length).fill(null);
    for (let attempt = 0; attempt < 10 && done.includes(null); attempt++) {
      const todo = done.map((d, k) => (d ? -1 : k)).filter((k) => k >= 0);
      const res = http.batch(todo.map((k) => reqs[k]));
      let wait = 0;
      res.forEach((r, n) => {
        if (r.status === 201) done[todo[n]] = r.json();
        else if (r.status === 429) wait = Math.max(wait, parseInt(r.headers['Retry-After'] || '1', 10));
        else throw new Error(`enrolment ${i + todo[n]}: ${r.status} ${r.body}`);
      });
      if (wait) sleep(wait);
    }
    for (let k = 0; k < batch.length; k++) {
      if (!done[k]) throw new Error(`enrolment ${i + k}: still refused after 10 attempts`);
      batch[k].fpid = done[k].fpid;
      batch[k].deviceId = done[k].device.id;
      phones.push(await exportPhone(batch[k]));
    }
  }
  console.log(`enrolled ${phones.length} phones in ${Math.round((Date.now() - started) / 1000)} s`);
  return { phones };
}

// Each VU imports a phone's key once (setup data reaches the VUs as JSON).
const imported = {};
async function phoneOf(data, scenario) {
  const s = PLAN.scenarios[scenario];
  const i = s.firstPhone + (exec.scenario.iterationInTest % s.phones);
  if (!imported[i]) imported[i] = await importPhone(data.phones[i]);
  return imported[i];
}

async function phoneCall(p, method, path, body, params) {
  const proof = await deviceProof(p, PAYER_BANK, method, path, Math.floor(Date.now() / 1000));
  const headers = Object.assign(method === 'GET' ? {} : writeHeaders({}), { 'X-FacePal-App-Attestation': proof });
  return http.request(method, PHONE_URL + path, body === null ? null : JSON.stringify(body), Object.assign({ headers }, params));
}

// The phone reads the request and approves it, again after a step-up. Returns the server time
// spent and when the customer tapped (the first read), or null.
async function approve(p, requestId) {
  let work = 0;
  let tapped = 0;
  for (let attempt = 0; attempt < 2; attempt++) {
    const read = await phoneCall(p, 'GET', `/v1/payment-requests/${requestId}`, null, { tags: { name: 'readRequest' } });
    if (!tapped) tapped = Date.now() - read.timings.duration;
    work += read.timings.duration;
    if (!check(read, { 'phone reads the request': (r) => r.status === 200 })) return null;
    const body = await approvalBody(p, read.json(), new Date().toISOString().replace(/\.\d+Z$/, 'Z'));
    const res = await phoneCall(p, 'POST', `/v1/payment-requests/${requestId}/approval`, body,
      { tags: { name: 'approve' }, responseCallback: approvalStatuses });
    work += res.timings.duration;
    if (res.status === 202) return { work, tapped };
    if (res.status === 403 && res.json('code') === 'STEP_UP_REQUIRED') {
      stepUps.add(1);
      continue;
    }
    check(res, { 'approval accepted': () => false });
    return null;
  }
  return null;
}

function settle(ok, tapped, work) {
  paymentOk.add(ok);
  if (ok) {
    approved.add(1);
    tapToApproved.add(Date.now() - tapped);
    gatewayWork.add(work);
  } else {
    notApproved.add(1);
  }
}

// The in-store flow. Returns the payment ID once the POS has seen APPROVED.
async function inStorePayment(data, scenario) {
  const p = await phoneOf(data, scenario);
  const amount = amountFor(exec.scenario.iterationInTest);
  const created = http.post(`${POS_URL}/v1/payment-requests`, JSON.stringify({
    merchant_id: MERCHANT_ID, terminal_id: TERMINAL_ID, amount, currency: 'ILS', channel: 'pos_nfc_qr',
  }), { headers: writeHeaders(pos()), tags: { name: 'createRequest' } });
  if (!check(created, { 'POS request created': (r) => r.status === 201 })) return settle(false) || null;
  const { id, payment_id: paymentId } = created.json();
  const a = await approve(p, id);
  if (!a) return settle(false) || null;
  const deadline = Date.now() + 30000;
  while (Date.now() < deadline) {
    const r = http.get(`${ENGINE_URL}/v1/payments/${paymentId}`, { headers: pos(), tags: { name: 'pollPayment' } });
    const result = r.status === 200 ? r.json('pos_result') : '';
    if (result === 'APPROVED') {
      settle(true, a.tapped, a.work + created.timings.duration);
      return { paymentId, amount };
    }
    if (result === 'DECLINED' || result === 'FAILED') break;
    sleep(0.2);
  }
  settle(false);
  return null;
}

export async function in_store(data) {
  await inStorePayment(data, 'in_store');
}

export async function online(data) {
  const p = await phoneOf(data, 'online');
  const amount = amountFor(exec.scenario.iterationInTest);
  const created = http.post(`${MERCHANT_URL}/v1/payment-requests`, JSON.stringify({
    terminal_id: TERMINAL_ID, amount, currency: 'ILS', order_reference: `load-${exec.scenario.iterationInTest}`,
  }), { headers: writeHeaders(merchant()), tags: { name: 'createRequest' } });
  if (!check(created, { 'merchant request created': (r) => r.status === 201 })) return settle(false);
  const a = await approve(p, created.json('id'));
  if (!a) return settle(false);
  const deadline = Date.now() + 60000;
  while (Date.now() < deadline) {
    const r = http.get(`${MERCHANT_URL}/v1/payment-requests/${created.json('id')}/result?wait=30`,
      { headers: merchant(), tags: { name: 'longPollResult' }, timeout: '40s' });
    const result = r.status === 200 ? r.json('pos_result') : '';
    if (result === 'APPROVED') return settle(true, a.tapped, a.work + created.timings.duration);
    if (result === 'DECLINED' || result === 'FAILED') break;
  }
  settle(false);
}

export async function refunds_(data) {
  const paid = await inStorePayment(data, 'refunds');
  if (!paid) return;
  const r = http.post(`${MERCHANT_URL}/v1/refunds`, JSON.stringify({ payment_id: paid.paymentId, amount: paid.amount, currency: 'ILS' }),
    { headers: writeHeaders(merchant()), tags: { name: 'refund' } });
  if (check(r, { 'refund accepted': (x) => x.status === 201 })) {
    refunds.add(1);
    refundAccept.add(r.timings.duration);
  }
}
export { refunds_ as refunds };
