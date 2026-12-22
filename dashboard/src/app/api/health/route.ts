export const dynamic = 'force-dynamic';

export function GET(): Response {
  return Response.json({ status: 'UP', service: 'dashboard' });
}
