'use client';

import { useEffect, useState } from 'react';

export interface Polled<T> {
  data: T | null;
  /** Set while the latest request failed; `data` then still holds the last good answer. */
  error: string | null;
}

/** The message in an error answer of the engine, the simulator or this server. */
export async function problem(res: Response): Promise<string> {
  const body = (await res.json().catch(() => null)) as { error?: { message?: string } } | null;
  return body?.error?.message ?? `HTTP ${String(res.status)}`;
}

/**
 * Asks again `everyMs` after each answer. The next request waits for the previous one, so a slow
 * server gets fewer requests instead of a growing pile.
 */
export function usePoll<T>(url: string, everyMs = 2000): Polled<T> {
  const [state, setState] = useState<Polled<T> & { url: string }>({ url, data: null, error: null });
  useEffect(() => {
    const stop = new AbortController();
    let timer: ReturnType<typeof setTimeout> | undefined;
    const ask = async (): Promise<void> => {
      let data: T | null = null;
      let error: string | null = null;
      try {
        const res = await fetch(url, { signal: stop.signal });
        if (res.ok) data = (await res.json()) as T;
        else error = await problem(res);
      } catch {
        error = 'The dashboard server is not reachable';
      }
      if (stop.signal.aborted) return;
      setState((old) => ({ url, data: data ?? (old.url === url ? old.data : null), error }));
      timer = setTimeout(() => void ask(), everyMs);
    };
    void ask();
    return () => {
      stop.abort();
      clearTimeout(timer);
    };
  }, [url, everyMs]);
  // Right after the address changes, the old answer belongs to the old question.
  return state.url === url ? state : { data: null, error: null };
}
