// Payments at a fixed arrival rate. Open model: requests arrive on schedule whether or not the
// engine keeps up, as real customers do. (A closed loop would slow down together with the engine
// and hide the queue.)
import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';
import exec from 'k6/execution';

const RATE = Number(__ENV.RATE);
const run = __ENV.RUN;
const refused = new Counter('refused');
const failed = new Counter('failed');

http.setResponseCallback(http.expectedStatuses(201, 202, 503));

export const options = {
  discardResponseBodies: true,
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
  scenarios: {
    payments: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: `${__ENV.SECONDS}s`,
      preAllocatedVUs: Math.min(2000, Math.max(50, RATE)),
      maxVUs: 4000,
    },
  },
};

const METHODS = [
  ['card', () => '411111'],
  ['upi', (i) => `user${i}@arkb`],
  ['netbanking', () => 'BRLN'],
];

export default function () {
  const i = exec.scenario.iterationInTest;
  const [method, instrument] = METHODS[i % 3];
  const body = {
    amount_minor: 10000 + (i % 1000),
    currency: 'INR',
    method,
    instrument: instrument(i),
    customer_ref: `${run}-${i}`,
  };
  const res = http.post(`${__ENV.API}/v1/payments`, JSON.stringify(body), {
    headers: {
      'content-type': 'application/json',
      authorization: `Bearer ${__ENV.KEY}`,
      'idempotency-key': `${run}-${i}`,
    },
    tags: { name: 'pay' },
    timeout: '30s',
  });
  if (res.status === 503) refused.add(1);
  else if (!check(res, { accepted: (r) => r.status === 201 || r.status === 202 })) failed.add(1);
}
