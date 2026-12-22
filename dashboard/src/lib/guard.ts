import { createHash, timingSafeEqual } from 'node:crypto';

const LOCAL = new Set(['localhost', '127.0.0.1', '[::1]']);

/** How the dashboard is reached when it is not on the developer's own machine. */
export interface Remote {
  /** e.g. https://pay.example.com */
  origin: string;
  password: string;
}

export interface Refusal {
  status: 401 | 403;
  reason: string;
}

/**
 * On a developer's machine the dashboard has no login; it relies on being reachable from there only.
 * But any website open in the same browser is on that machine too, so two tricks have to be blocked:
 *
 * - A page can send a POST to localhost without being able to read the answer (cross-site request
 *   forgery). Changes are only accepted when the browser says the request came from our own page.
 * - A page can point its own domain name at 127.0.0.1 and then count as "same site" (DNS
 *   rebinding). The Host header still carries that domain, so only our own names are answered.
 *
 * Anywhere else (`remote`) the same two rules hold for its public address, and a password is needed.
 *
 * Returns why the request is refused, or null if it is fine.
 */
export function refusal(method: string, headers: Headers, remote: Remote | null): Refusal | null {
  const host = headers.get('host') ?? '';
  const origin = remote === null ? `http://${host}` : new URL(remote.origin).origin;
  const known =
    remote === null ? LOCAL.has(host.replace(/:\d+$/, '')) : host === new URL(origin).host;
  if (!known) return { status: 403, reason: 'this dashboard does not answer under that name' };
  if (remote !== null && !passwordMatches(headers.get('authorization'), remote.password)) {
    return { status: 401, reason: 'a password is needed' };
  }
  if (method === 'GET' || method === 'HEAD') return null;
  return headers.get('origin') === origin
    ? null
    : { status: 403, reason: 'changes must come from the dashboard' };
}

/** HTTP Basic: any user name. Hashing first gives both sides the same length to compare. */
function passwordMatches(authorization: string | null, password: string): boolean {
  if (authorization?.startsWith('Basic ') !== true) return false;
  const sent = Buffer.from(authorization.slice(6), 'base64').toString('utf8');
  const colon = sent.indexOf(':');
  if (colon < 0) return false;
  const digest = (text: string): Buffer => createHash('sha256').update(text).digest();
  return timingSafeEqual(digest(sent.slice(colon + 1)), digest(password));
}
