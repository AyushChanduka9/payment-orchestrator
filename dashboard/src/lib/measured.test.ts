import { readFileSync } from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import { MEASURED } from './measured';

const results = readFileSync(
  path.resolve(import.meta.dirname, '../../../docs/RESULTS.md'),
  'utf8',
).replaceAll('**', '');

describe('numbers on the landing page', () => {
  it.each(Object.entries(MEASURED))('%s is a sentence of docs/RESULTS.md', (_name, m) => {
    expect(results).toContain(m.source);
    for (const v of m.values) expect(m.source).toContain(v);
  });
});
