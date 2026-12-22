import Link from 'next/link';
import type { ReactNode } from 'react';
import './site.css';

/** The pages for visitors: what this is, and a shop to try it in. */
export default function SiteLayout({ children }: { children: ReactNode }): ReactNode {
  return (
    <div className="site">
      <header className="top">
        <Link href="/" className="brand" aria-label="payorch, start page">
          <svg viewBox="0 0 32 32" aria-hidden="true">
            <path d="M4 16h8M12 16l8-9h8M12 16h16M12 16l8 9h8" />
            <circle cx="12" cy="16" r="4" />
          </svg>
          payorch
        </Link>
        <nav aria-label="Site">
          <Link href="/#why">Why</Link>
          <Link href="/#results">Results</Link>
          <Link href="/#inside">Inside</Link>
          <Link href="/live">Live console</Link>
        </nav>
        <Link href="/checkout" className="button small">
          Try the checkout
        </Link>
      </header>
      {children}
      <footer className="foot">
        <p>
          <strong>payorch</strong> is a portfolio project. The three gateways, the shop and the
          money are simulated.
        </p>
        <nav aria-label="More">
          <Link href="/checkout">Checkout</Link>
          <Link href="/live">Live console</Link>
          <Link href="/payments">Payments</Link>
          <Link href="/health">Gateway health</Link>
        </nav>
      </footer>
    </div>
  );
}
