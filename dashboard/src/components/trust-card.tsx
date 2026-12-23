'use client';

import type { ReactNode } from 'react';
import { words } from '@/lib/format';
import { oneIn, verdict } from '@/lib/trust';
import type { Trust } from '@/lib/types';
import { usePoll } from '@/lib/use-poll';
import { Card, GatewayName, Problem, Table } from './ui';

const NOW: Record<string, string> = {
  off: 'The wait is switched off: every refusal is believed at once.',
  fixed: 'Every gateway gets the same fixed wait.',
  learned: 'The waits below are in use.',
};

/** Whether a gateway keeps its word when it says "not charged". */
export function TrustCard(): ReactNode {
  const { data, error } = usePoll<Trust>('/api/trust');
  const limit = data?.risk_limit ?? 0.005;
  return (
    <Card
      title="Can a gateway's “no” be trusted?"
      note={`After a refusal the engine keeps asking for a while. If the gateway charges after all, trying another one would have charged the customer twice. Accepted: ${oneIn(limit)} failovers. ${NOW[data?.mode ?? ''] ?? ''}`}
    >
      <Problem message={error} />
      <Table
        head={['Gateway', 'What it said', 'Refusals', 'Charged after all', 'Verdict']}
        empty={data === null ? 'Loading' : 'No finished refusals yet.'}
        rows={(data?.gateways ?? []).map((g) => ({
          key: `${g.gateway}-${g.kind}`,
          cells: [
            <GatewayName key="g" name={g.gateway} />,
            words(g.kind),
            g.refusals.toLocaleString('en-IN'),
            g.taken_back.toLocaleString('en-IN'),
            verdict(g, limit),
          ],
        }))}
      />
    </Card>
  );
}
