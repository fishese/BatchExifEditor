import { test } from 'node:test';
import assert from 'node:assert/strict';
import { sessionKey, removeSessionAssignments } from '../src/session-identity.js';

test('removing a session leaves unrelated manual assignments on their original session', () => {
  const a = sessionKey({ origin: { sourceType: 'manual', sourceId: 'x', recordId: '1' } });
  const b = sessionKey({ origin: { sourceType: 'manual', sourceId: 'x', recordId: '2' } });
  assert.notEqual(a, b);
  assert.deepEqual(removeSessionAssignments({ photo1: a, photo2: b }, a), { photo1: '', photo2: b });
});
