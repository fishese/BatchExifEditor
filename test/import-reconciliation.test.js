import { test } from 'node:test';
import assert from 'node:assert/strict';
import { duplicateDiffs, prepareSessionImport, replaceDuplicate } from '../src/import-reconciliation.js';

test('import replacement and append have distinct session and assignment behavior', () => {
  const old = { origin: { sourceType: 'diveframe-v1', sourceId: 'old', recordId: 'one' }, site: 'Edited' };
  const duplicate = { origin: { sourceType: 'diveframe-v1', sourceId: 'new', recordId: 'one' }, site: 'Imported' };
  const next = { origin: { sourceType: 'diveframe-v1', sourceId: 'new', recordId: 'two' }, site: 'New' };
  const replaced = prepareSessionImport([old], [duplicate, next], 'replace');
  assert.deepEqual(replaced.sessions, [duplicate, next]);
  assert.equal(replaced.resetAssignments, true);
  const appended = prepareSessionImport([old], [duplicate, next], 'append');
  assert.deepEqual(appended.sessions, [old, next]);
  assert.deepEqual(appended.duplicates, [duplicate]);
  assert.equal(appended.resetAssignments, false);
  assert.throws(() => prepareSessionImport([old], [], 'replace'), /no sessions/);
  assert.throws(() => prepareSessionImport([old], [next], 'invalid'), /Choose how/);
});

test('duplicate imports show differences and require explicit replacement', () => {
  const current = { origin: { sourceType: 'diveframe-v1', sourceId: 'old', recordId: 'dive' }, site: 'Local edit', locallyEdited: true };
  const incoming = { origin: { sourceType: 'diveframe-v1', sourceId: 'new', recordId: 'dive' }, site: 'Exported' };
  const [diff] = duplicateDiffs([current], [incoming]);
  assert.equal(diff.locallyEdited, true);
  assert.deepEqual(diff.changes.map(change => change.field), ['site']);
  assert.equal(current.site, 'Local edit');
  const refreshed = duplicateDiffs([{ ...current, site: 'Changed after review' }], [incoming])[0];
  assert.notDeepEqual(refreshed.changes, diff.changes);
  const [replacement] = replaceDuplicate([current], diff);
  assert.equal(replacement.site, 'Exported');
  assert.equal(replacement.origin.sourceId, 'old');
  assert.equal(replacement.origin.lastImportSource, 'new');
  assert.equal(current.site, 'Local edit');
});
