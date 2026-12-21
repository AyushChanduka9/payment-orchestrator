import { describe, expect, it } from 'vitest';
import { loadConfig } from './config.js';
import { buildServer } from './server.js';

describe('simulator server', () => {
  it('reports health', async () => {
    const app = buildServer();
    const res = await app.inject({ method: 'GET', url: '/health' });
    expect(res.statusCode).toBe(200);
    expect(res.json()).toEqual({ status: 'UP', service: 'simulator' });
    await app.close();
  });
});

describe('config', () => {
  it('uses defaults', () => {
    expect(loadConfig({})).toMatchObject({ PORT: 4000, HOST: '0.0.0.0', SIM_SEED: 1 });
  });

  it('rejects an invalid port', () => {
    expect(() => loadConfig({ PORT: 'abc' })).toThrow();
    expect(() => loadConfig({ PORT: '70000' })).toThrow();
  });
});
