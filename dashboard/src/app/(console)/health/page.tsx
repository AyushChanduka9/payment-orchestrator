'use client';

import { useEffect, useState, type ReactNode } from 'react';
import { ChangeButton } from '@/components/change-button';
import { GatewayChart } from '@/components/gateway-chart';
import { TrustCard } from '@/components/trust-card';
import { Card, GatewayName, Problem, Status, Table } from '@/components/ui';
import { percent, words } from '@/lib/format';
import type { RoutingStats } from '@/lib/types';
import { usePoll } from '@/lib/use-poll';

const STRATEGIES = ['static', 'success_rate', 'cost_aware'];

export default function Health(): ReactNode {
  const { data, error } = usePoll<RoutingStats>('/api/routing');
  const [from, setFrom] = useState<number | null>(null);
  useEffect(() => {
    setFrom(Math.floor(Date.now() / 1000) - 300);
  }, []);
  return (
    <>
      <Card
        title="Routing strategy"
        note="Stored in Postgres. Every instance follows within 5 seconds."
      >
        <Problem message={error} />
        <div className="filters">
          {STRATEGIES.map((s) => (
            <ChangeButton
              key={s}
              url="/api/strategy"
              method="PUT"
              body={{ strategy: s }}
              pressed={data?.strategy === s}
            >
              {words(s)}
            </ChangeButton>
          ))}
        </div>
      </Card>
      <Card
        title="Gateways right now"
        note="The recent results the router decides with. Open means the circuit breaker sends no traffic there."
      >
        {data?.stats_available === false && (
          <p className="problem">
            Live statistics are unavailable (Redis is down). Payments are routed by fixed priority.
          </p>
        )}
        <Table
          head={['Gateway', 'Method', 'Breaker', 'Success rate', 'Results', 'By bank', 'Fee', '']}
          empty="Loading"
          rows={(data?.gateways ?? []).map((g) => ({
            key: `${g.gateway}-${g.method}`,
            cells: [
              <GatewayName key="g" name={g.gateway} />,
              g.method,
              <Status key="b" value={g.breaker} />,
              percent(g.success_rate),
              g.successes + g.faults,
              g.banks.map((b) => `${b.bank} ${percent(b.success_rate)}`).join(', ') || '–',
              `${(g.fee_bps / 100).toFixed(2)}% + ₹${(g.fee_fixed_minor / 100).toFixed(2)}`,
              <ChangeButton
                key="e"
                url={`/api/gateways/${g.gateway}`}
                method="PUT"
                body={{ method: g.method, enabled: !g.enabled }}
              >
                {g.enabled ? 'Switch off' : 'Switch on'}
              </ChangeButton>,
            ],
          }))}
        />
      </Card>
      <TrustCard />
      {from !== null && (
        <GatewayChart
          title="Response time, 95th percentile"
          note="95 of 100 gateway answers were at least this fast. Read from histogram buckets, so it is approximate."
          series="latency"
          from={from}
          format={(v) => (v == null ? 'no data' : `${Math.round(v).toLocaleString('en-IN')} ms`)}
        />
      )}
    </>
  );
}
