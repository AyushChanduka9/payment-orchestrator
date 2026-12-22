'use client';

import { useState, type ReactNode } from 'react';
import { Card, GatewayName, PaymentLink, Problem, Status, Table } from '@/components/ui';
import { money, time, words } from '@/lib/format';
import type { PaymentRow } from '@/lib/types';
import { usePoll } from '@/lib/use-poll';

const STATES = [
  'created',
  'routing',
  'attempt_pending',
  'resolving',
  'captured',
  'failed',
  'refunded',
  'needs_review',
];

export default function Payments(): ReactNode {
  const [query, setQuery] = useState('');
  const [state, setState] = useState('');
  const asked = new URLSearchParams({ query: query.trim(), state });
  const { data, error } = usePoll<{ payments: PaymentRow[] }>(`/api/payments?${asked.toString()}`);
  return (
    <Card
      title="Payments"
      note="The newest 50 that match. Open one to see why it was routed that way."
    >
      <div className="filters">
        <label>
          Payment id, attempt id or merchant reference
          <input
            type="search"
            value={query}
            onChange={(e) => {
              setQuery(e.target.value);
            }}
          />
        </label>
        <label>
          State
          <select
            value={state}
            onChange={(e) => {
              setState(e.target.value);
            }}
          >
            <option value="">Any</option>
            {STATES.map((s) => (
              <option key={s} value={s}>
                {words(s)}
              </option>
            ))}
          </select>
        </label>
      </div>
      <Problem message={error} />
      <Table
        head={['Time', 'Payment', 'Reference', 'Amount', 'Method', 'Attempts', 'Gateway', 'State']}
        empty={data === null ? 'Loading' : 'No payment matches.'}
        rows={(data?.payments ?? []).map((p) => ({
          key: p.id,
          cells: [
            time(p.created_at),
            <PaymentLink key="p" id={p.id} />,
            p.customer_ref ?? '–',
            money(p.amount_minor, p.currency),
            p.method,
            p.attempts,
            <GatewayName key="g" name={p.gateway} />,
            <Status key="s" value={p.state} />,
          ],
        }))}
      />
    </Card>
  );
}
