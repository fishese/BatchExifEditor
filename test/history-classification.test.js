import { test } from 'node:test';
import assert from 'node:assert/strict';
import { classifyHistory } from '../src/history-classification.js';

test('stripped XMP hash matches always require review and retain all candidates', () => {
  const candidates = ['baseline-a', 'baseline-b'];
  assert.deepEqual(classifyHistory({ provenance: 'absent', lookup: 'complete', candidates }), { status: 'possible prior edit — review', candidates });
  assert.equal(classifyHistory({ provenance: 'absent', lookup: 'pending' }).status, 'unchecked');
  assert.equal(classifyHistory({ provenance: 'absent', lookup: 'cancelled' }).status, 'unchecked');
  assert.equal(classifyHistory({ provenance: 'absent', lookup: 'complete' }).status, 'no local match found');
  assert.equal(classifyHistory({ provenance: 'invalid', lookup: 'complete', candidates }).status, 'needs review');
});
