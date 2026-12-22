/** What happened to one payment sent to the engine during a live run. */
export interface Outcome {
  atMs: number;
  /** The gateway of the first attempt: what routing chose, before any failover. */
  firstGateway: string | null;
  state: string;
  attempts: number;
}

export interface DriveWindow {
  fromSec: number;
  payments: number;
  /** Share of first attempts per gateway. */
  share: Record<string, number>;
  capturedRate: number;
}

export function summarise(outcomes: readonly Outcome[], windowSec: number): DriveWindow[] {
  const groups = new Map<number, Outcome[]>();
  for (const o of outcomes) {
    const w = Math.floor(o.atMs / 1000 / windowSec);
    groups.set(w, [...(groups.get(w) ?? []), o]);
  }
  return [...groups.entries()]
    .sort(([a], [b]) => a - b)
    .map(([w, os]) => {
      const share: Record<string, number> = {};
      for (const g of ['alpha', 'beta', 'gamma']) {
        share[g] = os.filter((o) => o.firstGateway === g).length / os.length;
      }
      return {
        fromSec: w * windowSec,
        payments: os.length,
        share,
        capturedRate: os.filter((o) => o.state === 'captured').length / os.length,
      };
    });
}

/**
 * Upper bound of the histogram bucket holding quantile `q`, in seconds, summed over label sets.
 * A Prometheus histogram only knows buckets, so the honest answer is "at most this".
 */
export function quantileUpperBound(metrics: string, name: string, q: number): number | null {
  const buckets = new Map<number, number>();
  for (const line of metrics.split('\n')) {
    if (!line.startsWith(`${name}_bucket{`)) continue;
    const le = /le="([^"]+)"/.exec(line)?.[1];
    const value = Number(line.slice(line.lastIndexOf(' ') + 1));
    if (le === undefined || Number.isNaN(value)) continue;
    const bound = le === '+Inf' ? Infinity : Number(le);
    buckets.set(bound, (buckets.get(bound) ?? 0) + value);
  }
  const total = buckets.get(Infinity) ?? 0;
  if (total === 0) return null;
  for (const [bound, count] of [...buckets.entries()].sort(([a], [b]) => a - b)) {
    if (count >= q * total) return bound;
  }
  return null;
}
