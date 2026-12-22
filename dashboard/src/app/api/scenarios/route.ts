import { simulator } from '@/lib/backend';

export const dynamic = 'force-dynamic';

export function GET(): Promise<Response> {
  return simulator('/sim/scenarios');
}
