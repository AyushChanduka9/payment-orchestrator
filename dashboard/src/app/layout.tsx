import type { Metadata } from 'next';
import type { ReactNode } from 'react';
import './globals.css';

export const metadata: Metadata = {
  title: 'payorch: a payment orchestration engine',
  description:
    'Routes each payment to the gateway most likely to succeed, and asks before it tries again. All gateways are simulated.',
};

export default function Layout({ children }: { children: ReactNode }): ReactNode {
  return (
    <html lang="en">
      <body>{children}</body>
    </html>
  );
}
