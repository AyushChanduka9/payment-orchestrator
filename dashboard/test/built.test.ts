import { spawn, spawnSync, type ChildProcess } from 'node:child_process';
import { readFileSync, readdirSync } from 'node:fs';
import http from 'node:http';
import type { AddressInfo } from 'node:net';
import path from 'node:path';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';

const KEY = 'marker-admin-key-7f3a91';
const ROOT = path.resolve(import.meta.dirname, '..');
const NEXT = path.join(ROOT, 'node_modules/next/dist/bin/next');
const PORT = 3917;
const BASE = `http://127.0.0.1:${String(PORT)}`;

/** Builds the real thing and runs it against a stand-in engine. */
describe('the built dashboard', () => {
  const seen: { url: string; key: string | undefined; body: string }[] = [];
  let engine: http.Server;
  let app: ChildProcess;

  beforeAll(async () => {
    engine = http.createServer((req, res) => {
      let body = '';
      req.on('data', (c: Buffer) => (body += c.toString()));
      req.on('end', () => {
        const key = req.headers['x-admin-key'] as string | undefined;
        seen.push({ url: `${req.method ?? ''} ${req.url ?? ''}`, key, body });
        res.setHeader('content-type', 'application/json').end('{"payments":[],"gateways":[]}');
      });
    });
    await new Promise<void>((r) => engine.listen(0, '127.0.0.1', r));
    const url = `http://127.0.0.1:${String((engine.address() as AddressInfo).port)}`;
    const env = {
      ...process.env,
      NODE_ENV: 'production' as const,
      NEXT_TELEMETRY_DISABLED: '1',
      ADMIN_KEY: KEY,
      API_URL: url,
      SIM_URL: url,
      PROMETHEUS_URL: 'http://127.0.0.1:9', // nothing answers there
      GRAFANA_URL: 'http://localhost:3001',
    };
    const built = spawnSync(process.execPath, [NEXT, 'build'], { cwd: ROOT, env });
    if (built.status !== 0) throw new Error(`${String(built.stdout)}${String(built.stderr)}`);
    app = spawn(process.execPath, [NEXT, 'start', '-p', String(PORT), '-H', '127.0.0.1'], {
      cwd: ROOT,
      env,
      stdio: 'ignore',
    });
    for (let i = 0; i < 100; i++) {
      const up = await fetch(`${BASE}/api/health`).catch(() => null);
      if (up?.ok === true) return;
      await new Promise((r) => setTimeout(r, 200));
    }
    throw new Error('the dashboard did not start');
  }, 180_000);

  afterAll(() => {
    app.kill();
    engine.close();
  });

  it('puts neither the admin key nor how it is used into the files a browser downloads', () => {
    const dir = path.join(ROOT, '.next/static');
    const files = readdirSync(dir, { recursive: true, withFileTypes: true }).filter((f) =>
      f.isFile(),
    );
    expect(files.length).toBeGreaterThan(5);
    for (const f of files) {
      const text = readFileSync(path.join(f.parentPath, f.name), 'utf8').toLowerCase();
      expect(text.includes(KEY), f.name).toBe(false);
      expect(text.includes('admin_key'), f.name).toBe(false);
      expect(text.includes('x-admin-key'), f.name).toBe(false);
    }
  });

  it('sends the key to the engine, and never back to the browser', async () => {
    const paths = [
      ...['/', '/health', '/payments', '/payments/some-id', '/exceptions', '/scenarios'],
      ...['/api/routing', '/api/payments', '/api/payments/x', '/api/exceptions', '/api/drive'],
      ...['/api/scenarios', '/api/series/share?from=1'],
    ];
    for (const p of paths) {
      const res = await fetch(BASE + p);
      const all = JSON.stringify([...res.headers]) + (await res.text());
      expect(all.includes(KEY), p).toBe(false);
    }
    expect(seen.find((s) => s.url === 'GET /v1/routing/stats')?.key).toBe(KEY);
    // The simulator has no business knowing it.
    expect(seen.find((s) => s.url === 'GET /sim/drive')?.key).toBeUndefined();
  });

  it('keeps odd ids inside their own path', async () => {
    await fetch(`${BASE}/api/payments/${encodeURIComponent('../exceptions')}`);
    expect(seen.at(-1)?.url).toBe('GET /internal/payments/..%2Fexceptions');
  });

  it('accepts changes from its own pages only', async () => {
    const put = (origin: string): Promise<Response> =>
      fetch(`${BASE}/api/strategy`, {
        method: 'PUT',
        headers: { origin, 'content-type': 'application/json' },
        body: '{"strategy":"static"}',
      });
    const before = seen.length;
    expect((await put('https://evil.example')).status).toBe(403);
    expect(seen.length).toBe(before);
    expect((await put(BASE)).status).toBe(200);
    expect(seen.at(-1)).toEqual({
      url: 'PUT /v1/routing/strategy',
      key: KEY,
      body: '{"strategy":"static"}',
    });
  });

  it('answers clearly when a backend is down', async () => {
    const from = Math.floor(Date.now() / 1000) - 60;
    const res = await fetch(`${BASE}/api/series/share?from=${String(from)}`);
    expect(res.status).toBe(502);
    expect(await res.json()).toEqual({ error: { message: 'Prometheus is not reachable' } });
  });
});
