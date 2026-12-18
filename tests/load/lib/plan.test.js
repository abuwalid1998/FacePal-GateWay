// The load plan (stage W, ADR-0051): node --test 'tests/load/lib/*.test.js'
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { plan, seconds } from './plan.js';

test('4.12 throughput: RATE is the total, split 70/25/5 by default, per minute so small rates keep their mix', () => {
  const p = plan(2000, '70,25,5', 600);
  assert.equal(p.scenarios.in_store.perMinute, 84000);
  assert.equal(p.scenarios.online.perMinute, 30000);
  assert.equal(p.scenarios.refunds.perMinute, 6000);
  const small = plan(10, '70,25,5', 120);
  assert.equal(small.scenarios.in_store.perMinute, 420);
  assert.equal(small.scenarios.refunds.perMinute, 30);
});

test('4.12 throughput: each scenario gets its own phones, enough to stay under the velocity rule', () => {
  const p = plan(10, '70,25,5', 120);
  const s = p.scenarios;
  assert.deepEqual([s.in_store.firstPhone, s.online.firstPhone, s.refunds.firstPhone], [0, s.in_store.phones, s.in_store.phones + s.online.phones]);
  // 7/s for 120 s, two payments a phone: 420 phones.
  assert.equal(s.in_store.phones, 420);
  assert.equal(p.phones, s.in_store.phones + s.online.phones + s.refunds.phones);
});

test('plan: a scenario at 0% is left out, and a bad mix is refused', () => {
  const p = plan(10, '100,0,0', 60);
  assert.deepEqual(Object.keys(p.scenarios), ['in_store']);
  assert.throws(() => plan(10, '70,20,5', 60), /add up to 100/);
  assert.throws(() => plan(10, '70,25', 60), /three/);
  assert.throws(() => plan(0, '70,25,5', 60), /RATE/);
});

test('plan: DURATION is read as k6 writes it', () => {
  assert.equal(seconds('90s'), 90);
  assert.equal(seconds('2m'), 120);
  assert.equal(seconds('1h'), 3600);
  assert.throws(() => seconds('2 minutes'), /DURATION/);
});
