const LOCAL = new Set(['localhost', '127.0.0.1', '[::1]']);

/**
 * The dashboard has no login; it relies on being reachable from this machine only. But any website
 * open in the same browser is on this machine too, so two tricks have to be blocked:
 *
 * - A page can send a POST to localhost without being able to read the answer (cross-site request
 *   forgery). Changes are only accepted when the browser says the request came from our own page.
 * - A page can point its own domain name at 127.0.0.1 and then count as "same site" (DNS
 *   rebinding). The Host header still carries that domain, so only local names are answered.
 *
 * Returns why the request is refused, or null if it is fine.
 */
export function refusal(method: string, headers: Headers): string | null {
  const host = headers.get('host') ?? '';
  if (!LOCAL.has(host.replace(/:\d+$/, ''))) return 'this dashboard only answers on localhost';
  if (method === 'GET' || method === 'HEAD') return null;
  return headers.get('origin') === `http://${host}` ? null : 'changes must come from the dashboard';
}
