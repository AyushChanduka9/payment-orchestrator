import type { Metadata } from 'next';
import type { ReactNode } from 'react';
import { CheckoutDemo } from '@/components/checkout-demo';

export const metadata: Metadata = { title: 'Checkout | payorch' };

export default function CheckoutPage(): ReactNode {
  return (
    <main className="checkout">
      <h1>Pick what goes wrong, then pay</h1>
      <p className="lead">
        A pretend shop on the real engine. The card decides which failure the first gateway has. No
        real money, no card number.
      </p>
      <CheckoutDemo />
    </main>
  );
}
