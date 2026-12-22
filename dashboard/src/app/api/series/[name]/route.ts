import { prometheus } from '@/lib/backend';
import { QUERIES, isSeriesName, range, toPoints } from '@/lib/series';

export const dynamic = 'force-dynamic';

export async function GET(
  req: Request,
  { params }: { params: Promise<{ name: string }> },
): Promise<Response> {
  const { name } = await params;
  const asked = new URL(req.url).searchParams;
  const now = Date.now() / 1000;
  const to = Math.min(Number(asked.get('to') ?? now), now);
  const r = range(Number(asked.get('from') ?? NaN), to);
  if (!isSeriesName(name) || r === null) {
    return Response.json({ error: { message: 'unknown series or range' } }, { status: 400 });
  }
  const q = new URLSearchParams({
    query: QUERIES[name],
    start: String(r.start),
    end: String(r.end),
    step: String(r.step),
  });
  const res = await prometheus(`/api/v1/query_range?${q.toString()}`);
  return res.ok ? Response.json({ points: toPoints(await res.json()) }) : res;
}
