import { NextResponse, type NextRequest } from 'next/server';
import { env } from './lib/env';
import { refusal } from './lib/guard';

/** Runs before every page and API route. */
export function proxy(req: NextRequest): NextResponse {
  // The load balancer asks by IP address and without a password. The answer only says "UP".
  if (req.nextUrl.pathname === '/api/health') return NextResponse.next();
  const refused = refusal(req.method, req.headers, env.remote());
  if (refused === null) return NextResponse.next();
  return NextResponse.json(
    { error: { message: refused.reason } },
    {
      status: refused.status,
      headers: refused.status === 401 ? { 'www-authenticate': 'Basic realm="payorch"' } : {},
    },
  );
}
