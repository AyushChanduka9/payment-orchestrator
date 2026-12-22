'use client';

import Link from 'next/link';
import { usePathname } from 'next/navigation';
import type { ReactNode } from 'react';

const SCREENS = [
  ['/', 'Routing share'],
  ['/health', 'Gateway health'],
  ['/payments', 'Payments'],
  ['/exceptions', 'Exceptions'],
  ['/scenarios', 'Scenarios'],
] as const;

export function Nav(): ReactNode {
  const path = usePathname();
  return (
    <nav aria-label="Screens">
      {SCREENS.map(([href, name]) => (
        <Link
          key={href}
          href={href}
          aria-current={(href === '/' ? path === '/' : path.startsWith(href)) ? 'page' : undefined}
        >
          {name}
        </Link>
      ))}
    </nav>
  );
}
