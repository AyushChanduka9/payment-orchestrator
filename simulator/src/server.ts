import Fastify, { type FastifyInstance } from 'fastify';

// Phase 1 only exposes /health. The three simulated gateways and the scenario runner arrive in Phase 2.
export function buildServer(): FastifyInstance {
  const app = Fastify({ logger: { level: process.env['LOG_LEVEL'] ?? 'info' } });

  app.get('/health', () => ({ status: 'UP', service: 'simulator' }));

  return app;
}
