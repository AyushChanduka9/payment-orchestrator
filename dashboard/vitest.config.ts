import { defineConfig } from 'vitest/config';

// test/built.test.ts builds the whole dashboard first, so `pnpm test` takes about a minute.
export default defineConfig({
  test: { include: ['src/**/*.test.ts', 'test/**/*.test.ts'], testTimeout: 20_000 },
});
