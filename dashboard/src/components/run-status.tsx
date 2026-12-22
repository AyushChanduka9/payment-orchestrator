'use client';

import { useEffect, useState, type ReactNode } from 'react';
import type { Drive } from '@/lib/types';
import { ChangeButton } from './change-button';

export const isRunning = (d: Drive | null): boolean =>
  d?.phase === 'sending' || d?.phase === 'settling';

/** What the current scenario run is doing, in words. */
export function RunStatus({ drive }: { drive: Drive | null }): ReactNode {
  const [now, setNow] = useState<number | null>(null);
  useEffect(() => {
    const timer = setInterval(() => {
      setNow(Date.now());
    }, 1000);
    return () => {
      clearInterval(timer);
    };
  }, []);
  if (drive === null || drive.phase === 'idle' || drive.startedAtMs === null) {
    return <p className="muted">No scenario has been started from here yet.</p>;
  }
  const second = Math.max(0, Math.round(((now ?? drive.startedAtMs) - drive.startedAtMs) / 1000));
  const happened = drive.timeline.filter((e) => e.atSec <= second);
  const latest = happened.at(-1);
  return (
    <div>
      <p>
        <strong>{drive.scenario}</strong>{' '}
        {drive.phase === 'sending' &&
          `is running: second ${String(second)} of ${String(drive.durationSec)}`}
        {drive.phase === 'settling' &&
          'has sent everything; waiting for the last payments to settle'}
        {drive.phase === 'done' && 'has finished; every payment has been followed up'}
        {`. ${drive.sent.toLocaleString('en-IN')} payments sent, ${String(drive.errors)} request errors.`}
        {drive.phase === 'sending' &&
          latest !== undefined &&
          ` Latest: ${latest.gateway} ${latest.change}.`}
      </p>
      {drive.problems.length > 0 && <p className="problem">{drive.problems.join('; ')}</p>}
      {drive.phase === 'sending' && (
        <ChangeButton url="/api/drive" method="POST" body={{ stop: true }}>
          Stop sending
        </ChangeButton>
      )}
    </div>
  );
}
