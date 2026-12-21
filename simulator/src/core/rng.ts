import { createHash } from 'node:crypto';

// Standard normal 99th percentile; turns a (p50, p99) pair into a log-normal sigma.
const Z99 = 2.3263478740408408;

type Part = string | number;

/**
 * A uniform number in [0, 1) that depends ONLY on its inputs.
 *
 * Every random decision in the simulator is one call to this function, keyed by what the decision
 * is about (seed, gateway, merchant reference, purpose). Nothing is drawn from a shared stream, so
 * request arrival order and concurrency cannot change any outcome. This is what makes runs
 * reproducible.
 */
export function uniform(seed: number, ...parts: Part[]): number {
  const digest = createHash('sha256')
    .update([seed, ...parts].join('|'))
    .digest();
  return digest.readUIntBE(0, 6) / 2 ** 48;
}

/** A short deterministic identifier derived from the inputs (used for gateway refs and event ids). */
export function shortId(seed: number, ...parts: Part[]): string {
  return createHash('sha256')
    .update(['id', seed, ...parts].join('|'))
    .digest('hex')
    .slice(0, 16);
}

/** A log-normal sample whose median is p50 and whose 99th percentile is p99, from two uniforms. */
export function logNormal(p50: number, p99: number, u1: number, u2: number): number {
  const mu = Math.log(p50);
  const sigma = (Math.log(p99) - mu) / Z99;
  const z = Math.sqrt(-2 * Math.log(Math.max(u1, 1e-12))) * Math.cos(2 * Math.PI * u2);
  return Math.exp(mu + sigma * z);
}

/**
 * A small sequential generator, used ONLY by the traffic generator, which is single-threaded and
 * always draws in the same order. (Gateway decisions never use it.)
 */
export function mulberry32(seed: number): () => number {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

export function seedFromString(text: string): number {
  return createHash('sha256').update(text).digest().readUInt32BE(0);
}
