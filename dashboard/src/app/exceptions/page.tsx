'use client';

import type { ReactNode } from 'react';
import { Card, GatewayName, PaymentLink, Problem, Status, Table } from '@/components/ui';
import { money, words } from '@/lib/format';
import type { Exceptions } from '@/lib/types';
import { usePoll } from '@/lib/use-poll';

const when = (t: string): string => new Date(t).toLocaleString('en-GB');

export default function ExceptionsPage(): ReactNode {
  const { data, error } = usePoll<Exceptions>('/api/exceptions');
  const none = (text: string): string => (data === null ? 'Loading' : text);
  return (
    <>
      <Problem message={error} />
      <Card
        title="Needs a person"
        note="The engine could not prove what happened, so it stopped instead of guessing."
      >
        <Table
          head={['Since', 'What', 'Payment', 'Amount', 'Detail']}
          empty={none('Nothing is waiting for a person.')}
          rows={(data?.needs_review ?? []).map((r, i) => ({
            key: String(i),
            cells: [
              when(r.since),
              r.kind,
              <PaymentLink key="p" id={r.payment_id} />,
              money(r.amount_minor, r.currency),
              r.detail ?? '–',
            ],
          }))}
        />
      </Card>
      <Card
        title="Unexpected charges"
        note="Double charges and late successes that were found and sent back. The newest 100."
      >
        <Table
          head={['Found', 'Payment', 'Gateway', 'Why', 'Amount', 'State']}
          empty={none('None found.')}
          rows={(data?.unexpected_charges ?? []).map((r) => ({
            key: r.attempt_id,
            cells: [
              when(r.created_at),
              <PaymentLink key="p" id={r.payment_id} />,
              <GatewayName key="g" name={r.gateway} />,
              words(r.reason),
              money(r.amount_minor, r.currency),
              <Status key="s" value={r.state} />,
            ],
          }))}
        />
      </Card>
      <Card
        title="Reconciliation differences"
        note="Where a gateway's settlement file and our ledger disagree. Resolved ones are not shown."
      >
        <Table
          head={['First seen', 'Day', 'Gateway', 'Difference', 'About']}
          empty={none('No open differences.')}
          rows={(data?.reconciliation ?? []).map((r, i) => ({
            key: String(i),
            cells: [
              when(r.first_seen_at),
              r.settlement_date,
              <GatewayName key="g" name={r.gateway} />,
              words(r.exception_type),
              r.payment_id === null ? r.subject : <PaymentLink key="p" id={r.payment_id} />,
            ],
          }))}
        />
      </Card>
    </>
  );
}
