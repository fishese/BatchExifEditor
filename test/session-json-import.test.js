import assert from 'node:assert/strict';
import { test } from 'node:test';
import { handleSessionJsonResult } from '../src/session-json-import.js';

test('selected JSON stays pending until the session choice is resolved', () => {
  const received = [];
  const result = { id: 'picker-1', status: 'ready', text: '{"dives":[]}' };
  const handlers = {
    importText: (text, sourceId) => { received.push({ text, sourceId }); return false; },
    notice: assert.fail,
    error: assert.fail,
  };
  assert.equal(handleSessionJsonResult(result, handlers), false);
  assert.deepEqual(received, [{ text: result.text, sourceId: result.id }]);
});

test('terminal picker outcomes can be acknowledged without re-reading JSON', () => {
  const messages = [];
  const handlers = {
    importText: () => { throw new Error('Invalid JSON'); },
    notice: message => messages.push(message),
    error: message => messages.push(message),
  };
  assert.equal(handleSessionJsonResult({ id: 'picker-1', status: 'waiting' }, handlers), false);
  assert.equal(handleSessionJsonResult({ id: 'picker-1', status: 'ready', text: '{}' }, handlers), true);
  assert.equal(handleSessionJsonResult({ id: 'picker-2', status: 'cancelled' }, handlers), true);
  assert.equal(handleSessionJsonResult({ id: 'picker-3', status: 'error', message: 'File unavailable.' }, handlers), true);
  assert.deepEqual(messages, ['Invalid JSON', 'Import cancelled.', 'File unavailable.']);
});

test('a saved first import can clear its picker result immediately', () => {
  assert.equal(handleSessionJsonResult({ id: 'picker-1', status: 'ready', text: '{}' }, {
    importText: () => true,
    notice: assert.fail,
    error: assert.fail,
  }), true);
});
