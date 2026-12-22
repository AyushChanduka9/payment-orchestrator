import type { ReactNode } from 'react';
import { PaymentStory } from '@/components/payment-story';
import { env } from '@/lib/env';

export const dynamic = 'force-dynamic';

export default async function Payment({
  params,
}: {
  params: Promise<{ id: string }>;
}): Promise<ReactNode> {
  const { id } = await params;
  return <PaymentStory id={id} grafana={env.grafanaUrl()} />;
}
