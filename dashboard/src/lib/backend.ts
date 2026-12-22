import 'server-only';
import { env } from './env';

const TIMEOUT_MS = 5000;
/** The engine answers a payment after about 10 seconds at the latest, finished or not. */
const PAY_TIMEOUT_MS = 15_000;

/** Passes a backend's answer on. A backend that is down becomes a clear 502, never a crash. */
async function forward(
  name: string,
  url: string,
  init: RequestInit,
  timeoutMs = TIMEOUT_MS,
): Promise<Response> {
  try {
    const res = await fetch(url, {
      ...init,
      cache: 'no-store',
      signal: AbortSignal.timeout(timeoutMs),
    });
    return new Response(await res.text(), {
      status: res.status,
      headers: { 'content-type': res.headers.get('content-type') ?? 'application/json' },
    });
  } catch {
    // The reason can contain internal addresses, so only the server's log gets it.
    console.error(`${name} did not answer: ${init.method ?? 'GET'} ${url}`);
    return Response.json({ error: { message: `${name} is not reachable` } }, { status: 502 });
  }
}

/** The engine's admin API. This is the only place the admin key is used. */
export function engine(path: string, method = 'GET', body?: string): Promise<Response> {
  return forward('The payments API', `${env.apiUrl()}${path}`, {
    method,
    headers: { 'x-admin-key': env.adminKey(), 'content-type': 'application/json' },
    ...(body === undefined ? {} : { body }),
  });
}

/** Creates a payment as the shop, through the same public API as any other merchant. */
export function pay(idempotencyKey: string, body: object): Promise<Response> {
  return forward(
    'The payments API',
    `${env.apiUrl()}/v1/payments`,
    {
      method: 'POST',
      headers: {
        authorization: `Bearer ${env.merchantKey()}`,
        'content-type': 'application/json',
        'idempotency-key': idempotencyKey,
      },
      body: JSON.stringify(body),
    },
    PAY_TIMEOUT_MS,
  );
}

export function simulator(path: string, method = 'GET'): Promise<Response> {
  return forward('The simulator', `${env.simUrl()}${path}`, { method });
}

export function prometheus(path: string): Promise<Response> {
  return forward('Prometheus', `${env.prometheusUrl()}${path}`, {});
}
