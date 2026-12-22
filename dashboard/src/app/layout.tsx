import type { Metadata } from 'next';
import type { ReactNode } from 'react';
import { Nav } from '@/components/nav';
import './globals.css';

export const metadata: Metadata = {
  title: 'Payment orchestrator',
  description: 'Live routing, gateway health and payments of the simulated gateways',
};

export default function Layout({ children }: { children: ReactNode }): ReactNode {
  return (
    <html lang="en">
      <body>
        <header>
          <h1>Payment orchestrator</h1>
          <Nav />
          <span className="muted">Simulated gateways, no real money</span>
        </header>
        <main>{children}</main>
      </body>
    </html>
  );
}
