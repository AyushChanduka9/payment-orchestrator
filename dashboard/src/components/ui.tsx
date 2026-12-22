import Link from 'next/link';
import type { ReactNode } from 'react';

type Tone = 'good' | 'warning' | 'critical' | 'neutral';

const TONES: Record<string, Tone> = {
  captured: 'good',
  succeeded: 'good',
  completed: 'good',
  refunded: 'good',
  closed: 'good',
  needs_review: 'critical',
  open: 'critical',
  resolving: 'warning',
  unknown: 'warning',
  half_open: 'warning',
  pending: 'warning',
};
const ICONS: Record<Tone, string> = { good: '✓', warning: '◐', critical: '!', neutral: '•' };

/** Always an icon and a word: the colour alone never carries the meaning. */
export function Status({ value }: { value: string }): ReactNode {
  const tone = TONES[value] ?? 'neutral';
  return (
    <span className={`status ${tone}`}>
      <span aria-hidden="true" className="icon">
        {ICONS[tone]}
      </span>
      {value.replaceAll('_', ' ')}
    </span>
  );
}

export function GatewayName({ name }: { name: string | null }): ReactNode {
  if (name === null) return <span className="muted">none</span>;
  return (
    <span className="gateway">
      <span aria-hidden="true" className={`swatch ${name}`} />
      {name}
    </span>
  );
}

export function PaymentLink({ id }: { id: string }): ReactNode {
  return (
    <Link className="mono" href={`/payments/${id}`}>
      {id}
    </Link>
  );
}

export function Problem({ message }: { message: string | null }): ReactNode {
  return message === null ? null : (
    <p role="alert" className="problem">
      {message}. Showing the last data received; trying again.
    </p>
  );
}

export function Card(props: { title: string; note?: ReactNode; children: ReactNode }): ReactNode {
  return (
    <section className="card">
      <h2>{props.title}</h2>
      {props.note !== undefined && <p className="note">{props.note}</p>}
      {props.children}
    </section>
  );
}

export function Table(props: {
  head: string[];
  rows: { key: string; cells: ReactNode[] }[];
  empty: string;
}): ReactNode {
  if (props.rows.length === 0) return <p className="muted">{props.empty}</p>;
  return (
    <div className="scroll">
      <table>
        <thead>
          <tr>
            {props.head.map((h) => (
              <th key={h} scope="col">
                {h}
              </th>
            ))}
          </tr>
        </thead>
        <tbody>
          {props.rows.map((r) => (
            <tr key={r.key}>
              {r.cells.map((c, i) => (
                <td key={props.head[i]}>{c}</td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
