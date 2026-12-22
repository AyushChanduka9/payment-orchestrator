import { randomUUID } from 'node:crypto';
import { z } from 'zod';

// After a deploy: does the system really take payments, and are its books right? Runs as a one-off
// task inside the network, because the internal addresses cannot be reached from outside.
// Usage: API=... WORKER=... KEY=... ADMIN_KEY=... node dist/smoke.js
const env = z
  .object({
    API: z.url(),
    WORKER: z.url(),
    DRIVE_API_KEY: z.string().min(1),
    ADMIN_KEY: z.string().min(1),
  })
  .parse(process.env);
const PAYMENTS = 20;
const DONE = new Set(['captured', 'failed', 'refunded']);
const paymentSchema = z.object({ id: z.string(), state: z.string() });
const reportSchema = z.object({ count: z.number() });

async function call(url: string, headers: Record<string, string>, body?: object): Promise<unknown> {
  const res = await fetch(url, {
    method: body === undefined ? 'GET' : 'POST',
    headers: { ...headers, 'content-type': 'application/json' },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    signal: AbortSignal.timeout(15_000),
  });
  if (!res.ok) throw new Error(`${url} answered ${String(res.status)}: ${await res.text()}`);
  return res.json();
}

async function pay(i: number): Promise<string> {
  const auth = { authorization: `Bearer ${env.DRIVE_API_KEY}` };
  const created = paymentSchema.parse(
    await call(
      `${env.API}/v1/payments`,
      { ...auth, 'idempotency-key': `smoke-${randomUUID()}` },
      {
        amount_minor: 10_000 + i,
        currency: 'INR',
        method: 'card',
        instrument: '411111',
        customer_ref: `smoke-${String(i)}`,
      },
    ),
  );
  for (let tries = 0; tries < 90; tries++) {
    const now = paymentSchema.parse(await call(`${env.API}/v1/payments/${created.id}`, auth));
    if (DONE.has(now.state)) return now.state;
    await new Promise((resolve) => setTimeout(resolve, 1000));
  }
  throw new Error(`payment ${created.id} did not finish within 90 seconds`);
}

const states = await Promise.all(Array.from({ length: PAYMENTS }, (_, i) => pay(i)));
const captured = states.filter((s) => s === 'captured').length;
const { count } = reportSchema.parse(
  await call(`${env.WORKER}/internal/invariants`, { 'x-admin-key': env.ADMIN_KEY }),
);
console.log(
  `smoke test: ${String(captured)} of ${String(PAYMENTS)} captured, ${String(count)} invariant violations`,
);
// Banks decline some payments; most must work.
if (captured < PAYMENTS / 2 || count !== 0) process.exitCode = 1;
