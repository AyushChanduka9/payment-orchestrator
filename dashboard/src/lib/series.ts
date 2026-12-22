export const GATEWAYS = ['alpha', 'beta', 'gamma'] as const;
export type Gateway = (typeof GATEWAYS)[number];

/** One moment in a chart. A gateway without data at that moment is null: a gap, not a zero. */
export type Point = { t: number } & Record<Gateway, number | null>;

const RATE = '[15s]'; // several 2 s scrapes: short enough to look live, long enough not to jump

/**
 * The only questions the browser can ask Prometheus. It sends a name, never a query, so an open
 * dashboard cannot be used to run arbitrary (or very expensive) queries.
 */
export const QUERIES = {
  share:
    `sum by (gateway) (rate(routing_decisions_total{gateway!="none"}${RATE}))` +
    ` / scalar(sum(rate(routing_decisions_total{gateway!="none"}${RATE})) > 0)`,
  success:
    `sum by (gateway) (rate(attempts_total{outcome="succeeded"}${RATE}))` +
    ` / (sum by (gateway) (rate(attempts_total{outcome!="declined"}${RATE})) >= 5 / 15)`, // fewer than 5 attempts in 15 s: no rate, but noise
  latency:
    `histogram_quantile(0.95, sum by (gateway, le) (rate(attempt_latency_seconds_bucket${RATE})))` +
    ` * 1000`,
} as const;
export type SeriesName = keyof typeof QUERIES;

export function isSeriesName(name: string): name is SeriesName {
  return Object.hasOwn(QUERIES, name);
}

const MAX_RANGE_SEC = 3600;

/** Range and step for a query; about 200 points whatever the range. Null if the input is nonsense. */
export function range(
  fromSec: number,
  nowSec: number,
): { start: number; end: number; step: number } | null {
  if (!Number.isFinite(fromSec) || !Number.isFinite(nowSec)) return null;
  const step = Math.max(2, Math.ceil(Math.min(nowSec - fromSec, MAX_RANGE_SEC) / 200));
  // Aligned to the step, so a refresh adds points on the right and leaves the others where they are.
  const end = Math.floor(nowSec / step) * step;
  const start = Math.ceil(Math.max(fromSec, nowSec - MAX_RANGE_SEC) / step) * step;
  return { start: Math.min(start, end), end, step }; // a run that has just begun: one moment
}

interface Matrix {
  data?: { result?: { metric: { gateway?: string }; values: [number, string][] }[] };
}

/** Prometheus answers one list per gateway; a chart needs one row per moment. */
export function toPoints(answer: unknown): Point[] {
  const rows = new Map<number, Point>();
  for (const series of (answer as Matrix).data?.result ?? []) {
    const g = GATEWAYS.find((x) => x === series.metric.gateway);
    if (g === undefined) continue;
    for (const [sec, text] of series.values) {
      const t = sec * 1000;
      const row = rows.get(t) ?? { t, alpha: null, beta: null, gamma: null };
      const value = Number(text);
      row[g] = Number.isFinite(value) ? value : null; // Prometheus writes 0/0 as "NaN"
      rows.set(t, row);
    }
  }
  return [...rows.values()].sort((a, b) => a.t - b.t);
}
