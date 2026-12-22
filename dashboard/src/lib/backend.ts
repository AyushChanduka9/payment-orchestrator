import 'server-only';
import { env } from './env';

const TIMEOUT_MS = 5000;

/** Passes a backend's answer on. A backend that is down becomes a clear 502, never a crash. */
async function forward(name: string, url: string, init: RequestInit): Promise<Response> {
  try {
    const res = await fetch(url, {
      ...init,
      cache: 'no-store',
      signal: AbortSignal.timeout(TIMEOUT_MS),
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

export function simulator(path: string, method = 'GET'): Promise<Response> {
  return forward('The simulator', `${env.simUrl()}${path}`, { method });
}

export function prometheus(path: string): Promise<Response> {
  return forward('Prometheus', `${env.prometheusUrl()}${path}`, {});
}
