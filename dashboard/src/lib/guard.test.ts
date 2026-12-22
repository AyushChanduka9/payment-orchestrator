import { describe, expect, it } from 'vitest';
import { refusal } from './guard';

const h = (host: string, origin?: string): Headers =>
  new Headers(origin === undefined ? { host } : { host, origin });

describe('refusal', () => {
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
