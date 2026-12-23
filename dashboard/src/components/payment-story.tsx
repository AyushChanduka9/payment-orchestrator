'use client';

import type { ReactNode } from 'react';
import { money, percent, time, words } from '@/lib/format';
import { traceUrl } from '@/lib/trace';
import { whyWait } from '@/lib/trust';
import type { Candidate, Story } from '@/lib/types';
import { usePoll } from '@/lib/use-poll';
import { Card, GatewayName, Problem, Status, Table } from './ui';

function scores(candidates: Candidate[], chosen: string, currency: string): ReactNode {
  return (
    <Table
      head={['Gateway', 'Recent results', 'Success rate', 'Drawn rate', 'Fee', 'Score', 'Verdict']}
      empty="No comparison was made: a fixed choice."
      rows={candidates.map((c) => ({
        key: c.gateway,
        cells: [
          <GatewayName key="g" name={c.gateway} />,
          c.level === null
            ? '–'
            : `${String(c.successes)} good, ${String(c.faults)} bad (${c.level})`,
          c.success_rate === null ? '–' : percent(c.success_rate),
          c.sampled_rate === null ? '–' : percent(c.sampled_rate),
          money(c.fee_minor, currency),
          c.score === null ? '–' : c.score.toFixed(3),
          c.gateway === chosen ? (
            <strong key="v">chosen</strong>
          ) : c.excluded !== null ? (
            `not considered: ${words(c.excluded)}`
          ) : (
            'not chosen'
          ),
        ],
      }))}
    />
  );
}

/** Everything that happened to one payment, in the order a person asks about it. */
export function PaymentStory({ id, grafana }: { id: string; grafana: string | null }): ReactNode {
  const { data, error } = usePoll<Story>(`/api/payments/${encodeURIComponent(id)}`);
  if (data === null) return <Card title="Payment">{error ?? 'Loading'}</Card>;
  const p = data.payment;
  const trace = traceUrl(grafana, data.trace_id);
  return (
    <>
      <Card title={`${money(p.amount_minor, p.currency)} by ${p.method}`}>
        <Problem message={error} />
        <dl>
          <dt>State</dt>
          <dd>
            <Status value={p.state} />
            {p.failure_reason !== null && ` (${words(p.failure_reason)})`}
          </dd>
          <dt>Payment</dt>
          <dd className="mono">{p.id}</dd>
          <dt>Merchant reference</dt>
          <dd>{p.customer_ref ?? '–'}</dd>
          <dt>Created</dt>
          <dd>{new Date(p.created_at).toLocaleString('en-GB')}</dd>
          {trace !== null && (
            <>
              <dt>Trace</dt>
              <dd>
                <a href={trace} target="_blank" rel="noreferrer">
                  Open in Grafana
                </a>
              </dd>
            </>
          )}
        </dl>
      </Card>
      {data.decisions.map((d) => {
        const attempt = p.attempts.find((a) => a.id === d.attempt_id);
        return (
          <Card
            key={d.attempt_id}
            title={`Attempt ${String(d.attempt_no)}: ${d.gateway}`}
            note={`${d.reason}. Strategy: ${words(d.strategy)}, decided at ${time(d.decided_at, true)}.`}
          >
            <p>
              <Status value={d.attempt_state} />
              {attempt?.failure_code != null && ` (${words(attempt.failure_code)})`}
              {d.attempt_was_unknown &&
                (d.refusal === null || d.refusal.wait_seconds === 0) &&
                ' There was no clear answer at first, so nothing else was tried until this was confirmed.'}
              {attempt?.gateway_ref != null && (
                <span className="muted"> Gateway reference {attempt.gateway_ref}</span>
              )}
            </p>
            {d.refusal !== null && (
              <p>
                {`The gateway said "not charged" at ${time(d.refusal.said_no_at, true)}. ${whyWait(d.refusal)}`}
                {d.refusal.taken_back && ' It charged after all.'}
              </p>
            )}
            {!d.stats_available && (
              <p className="problem">Live statistics were unavailable; fixed priority was used.</p>
            )}
            {scores(d.candidates, d.gateway, p.currency)}
          </Card>
        );
      })}
      <Card title="Events">
        <Table
          head={['Time', 'What happened']}
          empty="Nothing yet."
          rows={data.timeline.map((e, i) => ({
            key: String(i),
            cells: [time(e.at, true), words(e.event)],
          }))}
        />
      </Card>
      <Card title="Webhooks received" note="What the gateway told us, and what it changed.">
        <Table
          head={['Time', 'Gateway', 'Message', 'Effect']}
          empty="None received for this payment."
          rows={data.webhooks.map((w, i) => ({
            key: String(i),
            cells: [
              time(w.received_at, true),
              <GatewayName key="g" name={w.gateway} />,
              words(w.event_type),
              w.result === null ? 'being processed' : words(w.result),
            ],
          }))}
        />
      </Card>
      <Card title="Ledger lines" note="Each event's debits equal its credits.">
        <Table
          head={['Event', 'Account', 'Debit', 'Credit']}
          empty="No money has moved."
          rows={data.ledger.map((l, i) => ({
            key: String(i),
            cells: [
              words(l.event),
              words(l.account),
              l.side === 'debit' ? money(l.amount_minor, l.currency) : '',
              l.side === 'credit' ? money(l.amount_minor, l.currency) : '',
            ],
          }))}
        />
      </Card>
      {data.reversals.length > 0 && (
        <Card
          title="Unexpected charges"
          note="A gateway charged for an attempt that should not have counted; the money is sent back."
        >
          <Table
            head={['Gateway', 'Why', 'Amount', 'State']}
            empty=""
            rows={data.reversals.map((r) => ({
              key: r.id,
              cells: [
                <GatewayName key="g" name={r.gateway} />,
                words(r.reason),
                money(r.amount_minor, p.currency),
                <Status key="s" value={r.state} />,
              ],
            }))}
          />
        </Card>
      )}
    </>
  );
}
