'use client';

import Link from 'next/link';
import { useEffect, useRef, useState, type ReactNode } from 'react';
import { customerSees, isOver, steps, truthLine, type Charge, type Checkout } from '@/lib/checkout';
import { money } from '@/lib/format';
import { ITEM, METHODS, TEST_CARDS, type Method, type TestCard } from '@/lib/shop';
import { problem, usePoll } from '@/lib/use-poll';
import { GatewayName } from './ui';

const price = money(ITEM.price_minor, ITEM.currency);
const METHOD_NAMES: Record<Method, string> = { card: 'Test card', upi: 'Test UPI' };
const ICONS = { good: '✓', warning: '?', critical: '!', neutral: '•' } as const;

interface Order {
  key: string;
  card: TestCard;
  method: Method;
}

export function CheckoutDemo(): ReactNode {
  const [card, setCard] = useState<TestCard>('ghost');
  const [method, setMethod] = useState<Method>('card');
  const [order, setOrder] = useState<Order | null>(null);
  const [error, setError] = useState<string | null>(null);

  const send = async (o: Order): Promise<void> => {
    setError(null);
    try {
      const res = await fetch('/api/checkout', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify(o),
      });
      if (!res.ok) setError(await problem(res));
    } catch {
      setError('The shop is not reachable');
    }
  };
  const pay = (): void => {
    // The key belongs to this order. Sending the order again can never pay twice.
    const o = { key: crypto.randomUUID(), card, method };
    setOrder(o);
    void send(o);
  };

  return (
    <div className="counter">
      <form
        className="shop"
        onSubmit={(e) => {
          e.preventDefault();
          pay();
        }}
      >
        <div className="item">
          <svg viewBox="0 0 64 64" aria-hidden="true">
            <path d="M18 10h28l-4 16H22zM20 30h24v22a4 4 0 0 1-4 4H24a4 4 0 0 1-4-4z" />
            <path className="line" d="M44 35h5a5 5 0 0 1 0 12h-5M20 40h24" />
          </svg>
          <div>
            <h2>{ITEM.name}</h2>
            <p>One, delivered to nobody</p>
          </div>
          <strong>{price}</strong>
        </div>
        <fieldset disabled={order !== null} className="methods">
          <legend>Pay with</legend>
          {METHODS.map((m) => (
            <label key={m}>
              <input
                type="radio"
                name="method"
                checked={method === m}
                onChange={() => {
                  setMethod(m);
                }}
              />
              {METHOD_NAMES[m]}
            </label>
          ))}
        </fieldset>
        <fieldset disabled={order !== null} className="cards">
          <legend>What should go wrong?</legend>
          {TEST_CARDS.map((c) => (
            <label key={c.id}>
              <input
                type="radio"
                name="card"
                checked={card === c.id}
                onChange={() => {
                  setCard(c.id);
                }}
              />
              <span>
                <b>{c.name}</b>
                {c.what}
              </span>
            </label>
          ))}
        </fieldset>
        {order === null ? (
          <button type="submit" className="button">
            Pay {price}
          </button>
        ) : (
          <button
            type="button"
            className="button ghost"
            onClick={() => {
              setOrder(null);
              setError(null);
            }}
          >
            New order
          </button>
        )}
      </form>
      {order === null ? (
        <section className="behind empty-state">
          <h2>Behind the counter</h2>
          <p>{TEST_CARDS.find((c) => c.id === card)?.expect}</p>
          <p>Pay to see if that is true.</p>
        </section>
      ) : (
        <Behind
          key={order.key}
          order={order}
          error={error}
          again={() => {
            void send(order);
          }}
        />
      )}
    </div>
  );
}

function Behind(props: { order: Order; error: string | null; again: () => void }): ReactNode {
  const [slow, setSlow] = useState(false);
  const section = useRef<HTMLElement>(null);
  useEffect(() => {
    // On a phone this is below the whole form.
    if (window.matchMedia('(max-width: 860px)').matches) section.current?.scrollIntoView();
  }, []);
  const { data, error } = usePoll<Checkout>(`/api/checkout/${props.order.key}`, slow ? 2000 : 500);
  const story = data?.story ?? null;
  const over = isOver(story);
  // The late charge of this card comes seconds after everything looks finished.
  const waitsForMore = props.order.card === 'double' && story?.reversals.length === 0;
  if (over && !waitsForMore && !slow) setSlow(true);
  const customer = customerSees(story);
  return (
    <section className="behind" ref={section}>
      <p className={`customer ${customer.kind}`} role="status">
        <small>The customer sees</small>
        {customer.text}
      </p>
      {props.error !== null && (
        <p role="alert" className="problem">
          {props.error}.{' '}
          <button type="button" onClick={props.again}>
            Send the same order again
          </button>
        </p>
      )}
      {error !== null && (
        <p role="alert" className="problem">
          {error}. Trying again.
        </p>
      )}
      <h2>What the engine did</h2>
      <ol className="steps">
        {(story === null ? [] : steps(story)).map((s, i) => (
          <li key={i} className={s.tone}>
            <span aria-hidden="true">{ICONS[s.tone]}</span>
            <div>
              <b>{s.text}</b>
              {s.detail !== undefined && <p>{s.detail}</p>}
            </div>
          </li>
        ))}
        {over && waitsForMore && (
          <li className="warning">
            <span aria-hidden="true">…</span>
            <div>
              <b>Looks finished, but keep watching</b>
              <p>The first gateway is about to charge after all.</p>
            </div>
          </li>
        )}
      </ol>
      <Truth charges={data?.charges ?? []} />
      {story !== null && (
        <p>
          <Link href={`/payments/${story.payment.id}`}>
            Scores, webhooks and ledger lines of this payment
          </Link>
        </p>
      )}
    </section>
  );
}

const TOLD: Record<string, string> = {
  succeeded: '“charged”',
  declined: '“declined”',
  error: '“no”',
  timeout: 'nothing',
};

function reality(c: Charge): string {
  if (c.truth === 'pending') return 'still working on it';
  if (c.truth !== 'succeeded') return 'not charged';
  return c.kept_minor === 0 ? 'charged, then sent back' : 'charged';
}

/** From the simulator's own records, which the engine never reads. */
function Truth({ charges }: { charges: Charge[] }): ReactNode {
  const line = truthLine(charges);
  if (line === null) return null;
  return (
    <div className="truth">
      <h2>What the gateways really did</h2>
      <table>
        <thead>
          <tr>
            <th scope="col">Gateway</th>
            <th scope="col">Told us</th>
            <th scope="col">In truth</th>
            <th scope="col">Has now</th>
          </tr>
        </thead>
        <tbody>
          {charges.map((c) => (
            <tr key={c.gateway}>
              <td>
                <GatewayName name={c.gateway} />
              </td>
              <td>{TOLD[c.told] ?? c.told}</td>
              <td>{reality(c)}</td>
              <td>{money(c.kept_minor, ITEM.currency)}</td>
            </tr>
          ))}
        </tbody>
      </table>
      <p className={`verdict ${line.tone}`} role="status">
        {line.charges > 1
          ? `Right now the customer has paid ${String(line.charges)} times: ${money(line.paid_minor, ITEM.currency)}`
          : line.charges === 1
            ? `The customer has paid once: ${money(line.paid_minor, ITEM.currency)}`
            : 'The customer has paid nothing'}
      </p>
    </div>
  );
}
