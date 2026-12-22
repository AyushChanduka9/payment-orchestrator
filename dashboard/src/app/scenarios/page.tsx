'use client';

import type { ReactNode } from 'react';
import { ChangeButton } from '@/components/change-button';
import { RunStatus, isRunning } from '@/components/run-status';
import { Card, Problem, Table } from '@/components/ui';
import type { Drive } from '@/lib/types';
import { usePoll } from '@/lib/use-poll';

interface Scenarios {
  details: { name: string; description: string; durationSec: number }[];
}

export default function ScenariosPage(): ReactNode {
  const { data: drive, error } = usePoll<Drive>('/api/drive');
  const { data } = usePoll<Scenarios>('/api/scenarios', 60_000);
  const busy = drive === null || isRunning(drive);
  return (
    <>
      <Card title="Current run">
        <Problem message={error} />
        <RunStatus drive={drive} />
      </Card>
      <Card
        title="Scenarios"
        note="Each one resets the simulated gateways and sends real requests to the engine. One at a time: the next can start when every payment of the last has settled."
      >
        <Table
          head={['Scenario', 'What happens', 'Length', '']}
          empty="Loading"
          rows={(data?.details ?? []).map((s) => ({
            key: s.name,
            cells: [
              <strong key="n">{s.name}</strong>,
              s.description,
              `${String(Math.round(s.durationSec / 60))} min`,
              <ChangeButton
                key="b"
                url="/api/drive"
                method="POST"
                body={{ start: s.name }}
                disabled={busy}
              >
                Start
              </ChangeButton>,
            ],
          }))}
        />
      </Card>
    </>
  );
}
