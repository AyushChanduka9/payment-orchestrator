/** Amounts arrive as integers in the smallest unit (paise) and only become decimals on screen. */
export function money(minor: number, currency: string): string {
  return new Intl.NumberFormat('en-IN', { style: 'currency', currency }).format(minor / 100);
}

export function percent(share: number | null | undefined): string {
  return share == null ? 'no data' : `${(share * 100).toFixed(share < 0.995 ? 1 : 0)}%`;
}

export function time(value: string | number, ms = false): string {
  return new Date(value).toLocaleTimeString('en-GB', {
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    ...(ms ? { fractionalSecondDigits: 3 } : {}),
  });
}

/** `half_open` -> `half open` */
export function words(code: string): string {
  return code.replaceAll('_', ' ').replaceAll('.', ' ');
}
