// k6 run against an isolated evaluation deployment. One unit and one attempt per distinct user.
import http from 'k6/http';
import exec from 'k6/execution';
import { Counter, Rate, Trend } from 'k6/metrics';
import { sleep } from 'k6';

const base = (__ENV.BASE_URL || 'http://127.0.0.1:8080').replace(/\/+$/, '');
const stock = Number(__ENV.STOCK || 12);
const buyers = Number(__ENV.BUYERS || 240);
const vus = Number(__ENV.VUS || 24);
if (![stock, buyers, vus].every(n => Number.isInteger(n) && n > 0) ||
    buyers > 50000 || stock > buyers || vus > buyers) {
  throw new Error('Require positive integers, STOCK and VUS <= BUYERS <= 50000');
}

const attempts = new Counter('reserve_attempts');
const accepted = new Counter('reservations');
const paid = new Counter('confirmed_orders');
const soldOut = new Counter('sold_out');
const shed = new Counter('shed');
const errors = new Rate('unexpected_response');
const latency = new Trend('reservation_ms', true);
const reserveStatuses = http.expectedStatuses(200, 409, 429);
const headers = {'Content-Type': 'application/json'};

export const options = {
  scenarios: {sale: {executor: 'shared-iterations', vus, iterations: buyers, maxDuration: '2m'}},
  thresholds: {
    reserve_attempts: ['count==' + buyers],
    reservations: ['count==' + stock],
    confirmed_orders: ['count==' + stock],
    unexpected_response: ['rate==0'],
    http_req_failed: ['rate==0'],
  },
  summaryTrendStats: ['avg', 'p(95)', 'max'],
};

function read(res) {
  try { return res.json() || {}; } catch (_) { return {}; }
}

export function setup() {
  const item = {store_id: 'k6-' + Date.now(), product_id: 'REGULAR'};
  const response = http.post(base + '/api/eval/setup', JSON.stringify({...item, stock, users: buyers}),
    {headers, timeout: '65s', redirects: 0});
  const users = read(response).users;
  const ok = response.status === 200 && Array.isArray(users) && users.length === buyers &&
    users.every(u => u && u.id && u.token) && new Set(users.map(u => u.id)).size === buyers;
  errors.add(!ok);
  if (!ok) throw new Error('Invalid seed response, HTTP ' + response.status);
  console.log('Test store ' + item.store_id);
  return {item, tokens: users.map(u => u.token)};
}

export default function (data) {
  const index = exec.scenario.iterationInTest;
  const auth = {...headers, Authorization: 'Bearer ' + data.tokens[index]};
  const key = data.item.store_id + '-' + index;
  accepted.add(0);
  paid.add(0);
  soldOut.add(0);
  shed.add(0);
  attempts.add(1);
  const res = http.post(base + '/api/cart/reserve', JSON.stringify({...data.item, qty: 1}), {
    headers: {...auth, 'Idempotency-Key': 'cart-' + key},
    responseCallback: reserveStatuses, timeout: '10s', redirects: 0,
  });
  latency.add(res.timings.duration);
  const hold = read(res);
  if (res.status === 409 && hold.code === 'SOLD_OUT') {
    soldOut.add(1);
    errors.add(false);
    return;
  }
  if (res.status === 429 && /^[1-9]\d*$/.test(res.headers['Retry-After'] || '')) {
    shed.add(1);
    errors.add(false);
    return;
  }
  if (res.status !== 200 || !hold.reservation_id) {
    errors.add(true);
    return;
  }
  accepted.add(1);
  errors.add(false);
  const response = http.post(base + '/api/checkout', JSON.stringify({reservation_id: hold.reservation_id}), {
    headers: {...auth, 'Idempotency-Key': 'pay-' + key}, timeout: '10s', redirects: 0,
  });
  const order = read(response);
  if (response.status !== 200 || !order.id || !order.status) {
    errors.add(true);
    return;
  }
  errors.add(false);
  const deadline = Date.now() + 30000;
  // Avoid inflating RPS with tight polling while the lab's delayed mock payment runs.
  sleep(4.5);
  do {
    const reply = http.get(base + '/api/orders/' + order.id, {
      headers: auth, timeout: '8s', redirects: 0, tags: {name: 'GET /api/orders/:id'},
    });
    const current = read(reply);
    const ok = reply.status === 200 && current.id === order.id &&
      ['PENDING_PAYMENT', 'CONFIRMING', 'CONFIRMED'].includes(current.status);
    errors.add(!ok);
    if (!ok) return;
    if (current.status === 'CONFIRMED') {
      paid.add(1);
      return;
    }
    sleep(0.5);
  } while (Date.now() < deadline);
  // A missing confirmation also fails the exact confirmed_orders threshold.
}

export function handleSummary(data) {
  const m = data.metrics;
  const value = (key, field = 'count') => m[key]?.values[field] ?? null;
  const round = n => n == null ? null : Number(n.toFixed(3));
  const attempted = value('reserve_attempts');
  const held = value('reservations');
  const confirmed = value('confirmed_orders');
  const badRate = value('unexpected_response', 'rate');
  const passed = attempted === buyers && held === stock && confirmed === stock &&
    badRate === 0 && value('http_req_failed', 'rate') === 0;
  const report = {
    result: passed ? 'K6 PASSED' : 'K6 FAILED', stock, buyers, vus,
    attempts: attempted, reserved: held, confirmed,
    sold_out_409: value('sold_out'), shed_429: value('shed'),
    oversell_count: held === null ? null : Math.max(held - stock, 0),
    http_requests: value('http_reqs'), http_rps: round(value('http_reqs', 'rate')),
    p95_ms: round(value('http_req_duration', 'p(95)')),
    reserve_p95_ms: round(value('reservation_ms', 'p(95)')),
    unexpected_error_percent: badRate == null ? null : round(100 * badRate),
  };
  return {stdout: JSON.stringify(report, null, 2) + '\n'};
}
