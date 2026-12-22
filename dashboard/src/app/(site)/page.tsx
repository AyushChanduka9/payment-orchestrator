import Link from 'next/link';
import type { ReactNode } from 'react';
import { HeroScene } from '@/components/hero-scene';
import { MEASURED } from '@/lib/measured';

const FEATURES = [
  [
    'Routing that learns',
    'It keeps score of every gateway, method and bank, and mostly picks the best. A few payments still try the others, so it notices when one recovers.',
    'Thompson sampling, live counts in Redis',
  ],
  [
    'One payment, whatever breaks',
    'The same request sent twice is one payment. If a server dies halfway, another one picks the payment up where it stopped.',
    'Idempotency keys, leases, guarded state changes',
  ],
  [
    'Late charges are found',
    'If a gateway says no and charges anyway, the engine sees the second charge, sends it back and records both.',
    'Reversals with their own retries and alarm',
  ],
  [
    'Books that balance',
    'Every rupee that moves has two lines. The database refuses an entry that does not add up, and the services cannot change an old one.',
    'Double-entry ledger, enforced in Postgres',
  ],
  [
    'Every choice explained',
    'For each attempt you can read what the engine knew at that moment, how it scored each gateway and why one won.',
    'Decision record, saved with the attempt',
  ],
  [
    'Checked from outside',
    'The settlement report of each gateway is compared with our books, and a checker looks for broken rules every minute.',
    'Reconciliation and invariant checks',
  ],
] as const;

export default function Landing(): ReactNode {
  const m = MEASURED;
  return (
    <main>
      <section className="hero">
        <h1>
          When a gateway fails,
          <br />
          the payment doesn&rsquo;t.
        </h1>
        <p className="lead">
          payorch sends each payment to the gateway most likely to succeed. When an answer gets
          lost, it asks what happened before it tries again.
        </p>
        <p className="actions">
          <Link href="/checkout" className="button">
            Break a payment yourself
          </Link>
          <Link href="/live" className="button ghost">
            Watch live traffic
          </Link>
        </p>
        <HeroScene />
      </section>

      <section className="why" id="why">
        <div>
          <h2>
            No answer is <em>not</em> a no.
          </h2>
          <p>
            You send a charge and hear nothing back. The request may have got lost, or only the
            answer. Both look the same from your side, and only one of them took the money.
          </p>
        </div>
        <div className="paths">
          <article className="path wrong">
            <h3>Just try the next gateway</h3>
            <ol>
              <li>Alpha charges ₹499, and the answer gets lost</li>
              <li>No answer, so try Beta</li>
              <li>Beta charges ₹499</li>
            </ol>
            <p>
              <strong>₹998 taken</strong> for one order
            </p>
          </article>
          <article className="path right">
            <h3>Ask first</h3>
            <ol>
              <li>Alpha charges ₹499, and the answer gets lost</li>
              <li>No answer, so ask Alpha</li>
              <li>Alpha: &ldquo;yes, I charged it&rdquo;</li>
            </ol>
            <p>
              <strong>₹499 taken</strong> for one order
            </p>
          </article>
        </div>
      </section>

      <section className="results" id="results">
        <h2>Measured, including what missed</h2>
        <div className="tiles">
          <article className="tile wide">
            <h3>Payments that succeed while one gateway is failing</h3>
            <dl className="bars">
              <dt>payorch</dt>
              <dd>
                <span className="bar live" style={{ width: m.degradation.values[0] }} />
                <b>{m.degradation.values[0]}</b>
              </dd>
              <dt>Fixed order</dt>
              <dd>
                <span className="bar" style={{ width: m.degradation.values[1] }} />
                <b>{m.degradation.values[1]}</b>
              </dd>
            </dl>
            <p>
              Traffic starts leaving the bad gateway within {m.speed.values[0]}. When nothing is
              wrong, smart routing gains nothing.
            </p>
          </article>
          <article className="tile dark">
            <h3>Double charges left standing</h3>
            <p className="big">0</p>
            <p>
              in {m.money.values[0]} simulated payments, about {m.money.values[1]} of them with an
              uncertain charge
            </p>
          </article>
          <article className="tile">
            <h3>Load held for five minutes</h3>
            <p className="big">
              {m.load.values[0]}
              <small> payments/s</small>
            </p>
            <p>99 of 100 took at most {m.load.values[1]} of our own time, all on one laptop.</p>
          </article>
          <article className="tile wide missed">
            <h3>Goals it did not reach</h3>
            <ul>
              <li>The plan was {m.missed.values[0]} for 99 of 100 payments. It never got there.</li>
              <li>
                Choosing a gateway stays under {m.routing.values[0]} for 99 of 100 payments only at{' '}
                {m.routing.values[1]} payments a second.
              </li>
              <li>The AWS setup is written and rehearsed, but has never been deployed.</li>
            </ul>
          </article>
        </div>
        <p className="source">
          Every number comes from a recorded run in the project&rsquo;s <code>docs/RESULTS.md</code>
          . A test fails if this page and that file disagree.
        </p>
      </section>

      <section className="inside" id="inside">
        <h2>What is inside</h2>
        <div className="features">
          {FEATURES.map(([name, text, how]) => (
            <article key={name}>
              <h3>{name}</h3>
              <p>{text}</p>
              <p className="how">{how}</p>
            </article>
          ))}
        </div>
      </section>

      <section className="closing">
        <h2>Pick what goes wrong, then pay.</h2>
        <p>
          Six test cards, each with a different failure. You see what the engine did and what the
          gateways really charged.
        </p>
        <Link href="/checkout" className="button">
          Open the checkout
        </Link>
      </section>
    </main>
  );
}
