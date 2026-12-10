import assert from 'node:assert/strict';
import { test } from 'node:test';
import { toQuota } from '../src/quota.ts';

const week = { usedPercent: 7, windowMinutes: 10080, resetsAt: 1 };

test('Codex がサインインし直しを求めているときだけ、失敗した提供元を外す', () => {
  const rows = (error: string, provider = 'codex') => toQuota({ [provider]: { provider, status: 'error', error, weekly: week } }, 'used').providers;
  assert.equal(rows('Codex usage is temporarily rate limited.').length, 1);
  assert.equal(rows('Sign in with ChatGPT').length, 0);
  assert.equal(rows('Not signed in', 'kimi').length, 1);
});

test('値の無い提供元と ok/error 以外は出さない', () => {
  const none = toQuota({
    a: { provider: 'a', status: 'ok' },
    b: { provider: 'b', status: 'unavailable', weekly: week }
  }, 'used');
  assert.deepEqual(none.providers, []);
});
