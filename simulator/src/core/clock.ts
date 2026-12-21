export type Cancel = () => void;

/** Time source plus scheduler. The gateway logic only ever sees this interface. */
export interface Clock {
  nowMs(): number;
  /** Run `task` after `delayMs` of clock time. Returns a function that cancels it. */
  schedule(delayMs: number, task: () => void): Cancel;
  /** Drop every task that has not run yet (scenario stop / reset). */
  cancelAll(): void;
}

/** Wall-clock time: live demos and runs with the engine in the loop. */
export class RealClock implements Clock {
  private readonly timers = new Set<NodeJS.Timeout>();

  nowMs(): number {
    return Date.now();
  }

  schedule(delayMs: number, task: () => void): Cancel {
    const timer = setTimeout(
      () => {
        this.timers.delete(timer);
        task();
      },
      Math.max(0, delayMs),
    );
    this.timers.add(timer);
    return () => {
      clearTimeout(timer);
      this.timers.delete(timer);
    };
  }

  cancelAll(): void {
    for (const timer of this.timers) clearTimeout(timer);
    this.timers.clear();
  }
}

interface Entry {
  at: number;
  seq: number;
  task: () => void;
  cancelled: boolean;
}

/**
 * Simulated time: nothing sleeps, time only moves when the runner says so. Tasks run in
 * (time, insertion order), so a run is exactly repeatable.
 */
export class VirtualClock implements Clock {
  private now: number;
  private seq = 0;
  private heap: Entry[] = [];

  constructor(startMs: number) {
    this.now = startMs;
  }

  nowMs(): number {
    return this.now;
  }

  schedule(delayMs: number, task: () => void): Cancel {
    const entry: Entry = {
      at: this.now + Math.max(0, delayMs),
      seq: this.seq++,
      task,
      cancelled: false,
    };
    this.push(entry);
    return () => {
      entry.cancelled = true;
    };
  }

  cancelAll(): void {
    this.heap = [];
  }

  /** Run every task due at or before `ms`, then set the time to `ms`. */
  runUntil(ms: number): void {
    for (let top = this.heap[0]; top !== undefined && top.at <= ms; top = this.heap[0]) {
      this.pop();
      if (top.cancelled) continue;
      this.now = Math.max(this.now, top.at);
      top.task();
    }
    this.now = Math.max(this.now, ms);
  }

  /** Run until nothing is left (used to drain webhook deliveries at the end of a run). */
  runAll(): void {
    for (let top = this.heap[0]; top !== undefined; top = this.heap[0]) {
      this.pop();
      if (top.cancelled) continue;
      this.now = Math.max(this.now, top.at);
      top.task();
    }
  }

  private less(a: Entry, b: Entry): boolean {
    return a.at < b.at || (a.at === b.at && a.seq < b.seq);
  }

  private push(entry: Entry): void {
    const h = this.heap;
    h.push(entry);
    let i = h.length - 1;
    while (i > 0) {
      const parent = (i - 1) >> 1;
      const p = h[parent];
      const c = h[i];
      if (p === undefined || c === undefined || !this.less(c, p)) break;
      h[parent] = c;
      h[i] = p;
      i = parent;
    }
  }

  private pop(): void {
    const h = this.heap;
    const last = h.pop();
    if (last === undefined || h.length === 0) return;
    h[0] = last;
    let i = 0;
    for (;;) {
      const l = 2 * i + 1;
      const r = l + 1;
      let m = i;
      const hm = (): Entry | undefined => h[m];
      const hl = h[l];
      const hr = h[r];
      if (hl !== undefined && this.less(hl, hm() ?? hl)) m = l;
      if (hr !== undefined && this.less(hr, hm() ?? hr)) m = r;
      if (m === i) break;
      const a = h[i];
      const b = h[m];
      if (a === undefined || b === undefined) break;
      h[i] = b;
      h[m] = a;
      i = m;
    }
  }
}
