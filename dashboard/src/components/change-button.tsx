'use client';

import { useState, type ReactNode } from 'react';
import { problem } from '@/lib/use-poll';

/** Sends one change and says so if it was refused. */
export function ChangeButton(props: {
  url: string;
  method: 'POST' | 'PUT';
  body: object;
  children: ReactNode;
  primary?: boolean;
  disabled?: boolean;
  pressed?: boolean;
}): ReactNode {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const send = async (): Promise<void> => {
    setBusy(true);
    setError(null);
    try {
      const res = await fetch(props.url, {
        method: props.method,
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify(props.body),
      });
      if (!res.ok) setError(await problem(res));
    } catch {
      setError('The dashboard server is not reachable');
    } finally {
      setBusy(false);
    }
  };
  return (
    <span className="change">
      <button
        type="button"
        className={props.primary === true ? 'primary' : undefined}
        disabled={busy || props.disabled === true}
        aria-pressed={props.pressed}
        onClick={() => void send()}
      >
        {props.children}
      </button>
      {error !== null && (
        <span role="alert" className="problem">
          {error}
        </span>
      )}
    </span>
  );
}
