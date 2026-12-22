import path from 'node:path';
import type { NextConfig } from 'next';

const config: NextConfig = {
  poweredByHeader: false,
  outputFileTracingRoot: path.join(import.meta.dirname, '..'), // pnpm workspace
  // The image wants a self-contained build. It uses symlinks, which Windows refuses to create
  // without administrator rights, so only the Dockerfile asks for it.
  ...(process.env['STANDALONE'] === '1' ? { output: 'standalone' as const } : {}),
};

export default config;
