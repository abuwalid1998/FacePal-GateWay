// How a load run is shared out (stage W, ADR-0051): RATE payments a second in all, split by MIX
// (in-store, online, refunds, in percent) into k6 constant-arrival-rate scenarios counted per
// minute, and the phone fleet split so that each scenario has its own phones.
import { fleetSize } from './phone.js';

const NAMES = ['in_store', 'online', 'refunds'];

export function plan(rate, mix, seconds) {
  if (!(rate > 0)) throw new Error('RATE must be above zero');
  const parts = String(mix).split(',').map((x) => parseInt(x, 10));
  if (parts.length !== 3 || parts.some((x) => !(x >= 0))) throw new Error('MIX needs three percentages: in-store, online, refunds');
  if (parts.reduce((a, b) => a + b, 0) !== 100) throw new Error('MIX must add up to 100');
  const scenarios = {};
  let next = 0;
  NAMES.forEach((name, i) => {
    if (parts[i] === 0) return;
    const perSecond = (rate * parts[i]) / 100;
    const phones = fleetSize(perSecond, seconds);
    scenarios[name] = { perMinute: Math.round(perSecond * 60), firstPhone: next, phones };
    next += phones;
  });
  return { scenarios, phones: next };
}

/** k6's duration form (90s, 2m, 1h) in seconds. */
export function seconds(d) {
  const m = /^(\d+)(s|m|h)$/.exec(String(d));
  if (!m) throw new Error(`DURATION must look like 90s, 2m or 1h: ${d}`);
  return parseInt(m[1], 10) * { s: 1, m: 60, h: 3600 }[m[2]];
}
