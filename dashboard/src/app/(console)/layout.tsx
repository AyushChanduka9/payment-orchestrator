import type { Metadata } from 'next';
import Link from 'next/link';
import type { ReactNode } from 'react';
import { Nav } from '@/components/nav';

export const metadata: Metadata = {
  title: 'Payment orchestrator',
  description: 'Live routing, gateway health and payments of the simulated gateways',
};

/** The operator's screens. */
export default function ConsoleLayout({ children }: { children: ReactNode }): ReactNode {
  return (
    <>
      <header className="console-header">
        <h1>
          <Link href="/">Payment orchestrator</Link>
        </h1>
        <Nav />
        <span className="muted">Simulated gateways, no real money</span>
      </header>
      <main className="console-main">{children}</main>
    </>
  );
}
