'use client';

import { useEffect, useState, type ReactNode } from 'react';
import { ChangeButton } from '@/components/change-button';
import { GatewayChart } from '@/components/gateway-chart';
import { RunStatus, isRunning } from '@/components/run-status';
import { Card, Problem } from '@/components/ui';
import { percent } from '@/lib/format';
import type { Drive } from '@/lib/types';
import { usePoll } from '@/lib/use-poll';

const PERIODS = [
  ['run', 'This run'],
  ['5', 'Last 5 minutes'],
  ['30', 'Last 30 minutes'],
] as const;

/** The demo screen: start a degradation, watch the traffic leave and come back. */
export default function RoutingShare(): ReactNode {
  const { data: drive, error } = usePoll<Drive>('/api/drive');
  const [period, setPeriod] = useState<string>('run');
  const [opened, setOpened] = useState<number | null>(null);
  useEffect(() => {
    setOpened(Math.floor(Date.now() / 1000));
  }, []);

  const startedAt = drive?.startedAtMs ?? null;
  const minutes = period === 'run' ? 5 : Number(period);
  const from =
    period === 'run' && startedAt !== null
      ? Math.floor(startedAt / 1000)
      : (opened ?? 0) - minutes * 60;
  // A run's charts cover exactly its traffic, so both share one time axis and do not grow an empty
  // tail once it is over.
  const to =
    period === 'run' && startedAt !== null
      ? Math.floor(startedAt / 1000) + (drive?.durationSec ?? 0)
      : undefined;
  const range = to === undefined ? { from } : { from, to };
  const marks =
    startedAt === null
      ? []
      : (drive?.timeline ?? []).map((e) => ({
          t: startedAt + e.atSec * 1000,
          label: `${e.gateway} ${e.change}`,
        }));

  return (
    <>
      <Card
        title="Degradation demo"
        note="Three minutes of traffic at about 20 payments a second. Alpha starts failing at 45 seconds and is healthy again at 100."
      >
        <Problem message={error} />
        <ChangeButton
          url="/api/drive"
          method="POST"
          body={{ start: 'live-demo' }}
          primary
          disabled={drive === null || isRunning(drive)}
        >
          Start the demo
        </ChangeButton>
        <RunStatus drive={drive} />
      </Card>
      <div className="filters" role="group" aria-label="Period">
        {PERIODS.map(([value, name]) => (
          <button
            key={value}
            type="button"
            aria-pressed={period === value}
            onClick={() => {
              setPeriod(value);
            }}
          >
            {name}
          </button>
        ))}
      </div>
      {opened !== null && (
        <>
          <GatewayChart
            title="Share of routing decisions"
            note="Which gateway the router chose, over the last 15 seconds at each moment."
            series="share"
            {...range}
            format={percent}
            max={1}
            height={300}
            marks={marks}
          />
          <GatewayChart
            title="Success rate of attempts"
            note="First answer to each attempt. Declines by the customer's bank are left out: they say nothing about the gateway. A gap means fewer than 5 attempts in 15 seconds."
            series="success"
            {...range}
            format={percent}
            max={1}
            marks={marks}
          />
        </>
      )}
    </>
  );
}
