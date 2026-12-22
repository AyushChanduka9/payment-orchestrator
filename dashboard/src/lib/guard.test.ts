import { describe, expect, it } from 'vitest';
import { refusal as check, type Remote } from './guard';

const h = (host: string, origin?: string): Headers =>
  new Headers(origin === undefined ? { host } : { host, origin });

const refusal = (method: string, headers: Headers): unknown => check(method, headers, null);

describe('on this machine', () => {
  it('lets our own page read and change things', () => {
    expect(refusal('GET', h('localhost:3000'))).toBeNull();
    expect(refusal('POST', h('localhost:3000', 'http://localhost:3000'))).toBeNull();
    expect(refusal('PUT', h('127.0.0.1:3005', 'http://127.0.0.1:3005'))).toBeNull();
  });

  it('refuses changes sent by another website open in the same browser', () => {
    expect(refusal('POST', h('localhost:3000', 'https://evil.example'))).not.toBeNull();
    expect(refusal('POST', h('localhost:3000', 'http://localhost:4000'))).not.toBeNull();
    expect(refusal('POST', h('localhost:3000', 'null'))).not.toBeNull();
    expect(refusal('POST', h('localhost:3000'))).not.toBeNull();
  });

  it('refuses a foreign name that was pointed at this machine, even for reading', () => {
    expect(refusal('GET', h('evil.example:3000'))).not.toBeNull();
    expect(refusal('POST', h('evil.example', 'http://evil.example'))).not.toBeNull();
    expect(refusal('GET', h('localhost.evil.example'))).not.toBeNull();
    expect(refusal('GET', new Headers())).not.toBeNull();
  });
});

describe('on the internet', () => {
  const remote: Remote = { origin: 'https://pay.example.com', password: 'right' };
  const ask = (method: string, extra: Record<string, string>): number | null =>
    check(method, new Headers({ host: 'pay.example.com', ...extra }), remote)?.status ?? null;
  const login = (password: string): Record<string, string> => ({
    authorization: `Basic ${Buffer.from(`me:${password}`).toString('base64')}`,
  });

  it('needs the password for everything', () => {
    expect(ask('GET', login('right'))).toBeNull();
    expect(ask('GET', {})).toBe(401);
    expect(ask('GET', login('wrong'))).toBe(401);
    expect(ask('GET', login(''))).toBe(401);
    expect(ask('GET', { authorization: 'Basic' })).toBe(401);
    expect(ask('GET', { authorization: 'Bearer right' })).toBe(401);
    expect(ask('POST', { origin: remote.origin })).toBe(401);
  });

  it('still refuses changes from other websites: the browser would add the password for them', () => {
    expect(ask('POST', { ...login('right'), origin: remote.origin })).toBeNull();
    expect(ask('POST', { ...login('right'), origin: 'https://evil.example' })).toBe(403);
    expect(ask('POST', { ...login('right'), origin: 'http://pay.example.com' })).toBe(403);
    expect(ask('POST', login('right'))).toBe(403);
  });

  it('answers under its own name only, and localhost is no way in', () => {
    expect(ask('GET', { ...login('right'), host: 'evil.example' })).toBe(403);
    expect(ask('GET', { ...login('right'), host: 'localhost:3000' })).toBe(403);
  });
});
