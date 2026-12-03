import { test } from 'node:test';
import assert from 'node:assert/strict';
import { lookupHistory } from '../src/history-lookup.js';

test('history lookup hashes lazily and never promotes a hash match to a baseline', async () => {
  let calls = 0;
  const hash = async () => { calls++; return { version: 'jpeg-coded-image-v1', sha256: 'a'.repeat(64) }; };
  const lookup = { provenance: 'absent', count: async () => 0, fingerprint: hash, find: async () => [] };
  assert.equal((await lookupHistory(lookup)).status, 'unchecked');
  assert.equal(calls, 0);
  const result = await lookupHistory({ ...lookup, count: async () => 2, find: async () => ['one', 'two'] });
  assert.equal(calls, 1);
  assert.deepEqual(result, { status: 'possible prior edit — review', candidates: ['one', 'two'] });
  const controller = new AbortController(); controller.abort();
  assert.equal((await lookupHistory({ ...lookup, count: async () => 1, signal: controller.signal })).status, 'unchecked');
  assert.equal(calls, 1);
  assert.equal((await lookupHistory({ ...lookup, count: async () => 1, fingerprint: async () => { throw new Error('unsupported'); } })).status, 'unchecked');
});
