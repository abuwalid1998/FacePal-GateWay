// k6 latency test for the risk engine (stage S, ADR-0023): p95 under 100 ms at 1,000 payments
// per second per cell. Every request is a scoreRisk call (risk-v1) as the payment request service
// makes it: a new payment of one of POOL customers, so Redis holds real histories.
//
//   k6 run -e RISK_ENGINE_URL=http://risk-engine.cell-01:8080 tests/load/risk-engine.js
//   RATE=1000 DURATION=5m (defaults) for the stage gate; tests/load/run-risk.sh runs it locally.
//
// Synthetic IDs only: no customer data, no face data.
import http from 'k6/http';
import { check } from 'k6';

const BASE = __ENV.RISK_ENGINE_URL || 'http://localhost:8100';
const RATE = parseInt(__ENV.RATE || '1000', 10);
const POOL = parseInt(__ENV.POOL || '20000', 10);
const P95_MS = parseInt(__ENV.P95_MS || '100', 10);

export const options = {
  discardResponseBodies: false,
  scenarios: {
    payments: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: __ENV.DURATION || '5m',
      preAllocatedVUs: Math.max(50, Math.ceil(RATE / 5)),
      maxVUs: Math.max(200, RATE * 2),
    },
  },
  thresholds: {
    'http_req_duration{name:scoreRisk}': [`p(95)<${P95_MS}`],
    http_req_failed: ['rate<0.001'],
    checks: ['rate>0.999'],
    dropped_iterations: ['count<' + Math.ceil(RATE * 0.001 * 60)],
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

const CROCKFORD = '0123456789ABCDEFGHJKMNPQRSTVWXYZ';
const TENANTS = ['sbka', 'sbkb', 'sbkc'];
const CHANNELS = ['pos_nfc_qr', 'pos_nfc_qr', 'pos_push', 'online'];

function pick(a) {
  return a[Math.floor(Math.random() * a.length)];
}

function ulid() {
  let s = '';
  for (let i = 0; i < 26; i++) s += CROCKFORD[Math.floor(Math.random() * 32)];
  return s;
}

// Mostly everyday amounts, a few large ones: a decimal string, never a float on the wire.
function amount() {
  const r = Math.random();
  const major = r < 0.9 ? 5 + Math.floor(Math.random() * 300) : 300 + Math.floor(Math.random() * 2500);
  const minor = Math.floor(Math.random() * 100);
  return `${major}.${minor < 10 ? '0' : ''}${minor}`;
}

export default function () {
  const customer = Math.floor(Math.random() * POOL);
  const body = {
    payment_id: `pay_${ulid()}`,
    tenant_id: TENANTS[customer % TENANTS.length],
    merchant_id: `mer_${String(1 + Math.floor(Math.random() * 400)).padStart(3, '0')}`,
    amount: amount(),
    currency: 'ILS',
    channel: pick(CHANNELS),
    fpid: `fp_load_${customer}`,
    device_id: `dev_load_${customer}`,
    step_up: false,
    face_check: { match_score: 0.9 + Math.random() * 0.1, deepfake_score: Math.random() * 0.08 },
  };
  const res = http.post(`${BASE}/internal/v1/risk/assessments`, JSON.stringify(body), {
    headers: { 'Content-Type': 'application/json', 'Idempotency-Key': `load-${body.payment_id}` },
    tags: { name: 'scoreRisk' },
  });
  check(res, {
    'scored (201)': (r) => r.status === 201,
    'a band and at most five reasons': (r) => {
      if (r.status !== 201) return false;
      const a = r.json();
      return ['LOW', 'MEDIUM', 'HIGH', 'CRITICAL'].includes(a.band) && a.reasons.length <= 5;
    },
  });
}
