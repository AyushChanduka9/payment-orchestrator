import { NextResponse, type NextRequest } from 'next/server';
import { refusal } from './lib/guard';

/** Runs before every page and API route. */
export function proxy(req: NextRequest): NextResponse {
  const reason = refusal(req.method, req.headers);
  return reason === null
    ? NextResponse.next()
    : NextResponse.json({ error: { message: reason } }, { status: 403 });
}
