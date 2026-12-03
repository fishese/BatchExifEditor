import test from 'node:test';
import assert from 'node:assert/strict';
import { draftInventorySnapshot, runDraftOperation, timestampEvidenceWarning } from '../src/draft-inventory.js';

const draft = { reviewId: 'a'.repeat(32), name: 'saved.jpg', journalEvidence: false };
const timestampEvidenceStatus = 'TIMESTAMP_EVIDENCE_REQUIRES_REVIEW';

test('root timestamp evidence is visible with or without draft rows', () => {
  for (const items of [[], [draft]]) {
    const snapshot = draftInventorySnapshot({ items, timestampEvidenceStatus });
    assert.deepEqual(snapshot.items, items);
    assert.match(timestampEvidenceWarning(snapshot), /timestamp transaction evidence needs review/);
  }
});

test('busy or untrusted storage keeps available draft rows and shows a warning', () => {
  const previousItems = [draft];
  const refreshFailure = draftInventorySnapshot(null, previousItems);
  assert.equal(refreshFailure.items, previousItems);
  assert.match(timestampEvidenceWarning(refreshFailure), /Could not verify private draft storage/);
  const untrusted = draftInventorySnapshot({ items: [draft], timestampEvidenceStatus: 'STORAGE_UNTRUSTED' });
  assert.deepEqual(untrusted.items, [draft]);
  assert.equal(timestampEvidenceWarning(untrusted), timestampEvidenceWarning(refreshFailure));
  assert.equal(draftInventorySnapshot({ timestampEvidenceStatus }, previousItems).timestampEvidenceStatus, timestampEvidenceStatus);
  assert.equal(draftInventorySnapshot({ timestampEvidenceStatus: 'CLEAR' }, previousItems).timestampEvidenceStatus, 'STORAGE_UNTRUSTED');
});

test('a clear or older inventory renders rows without an evidence warning', () => {
  for (const response of [{ items: [draft], timestampEvidenceStatus: 'CLEAR' }, { items: [draft] }]) {
    const snapshot = draftInventorySnapshot(response);
    assert.deepEqual(snapshot.items, [draft]);
    assert.equal(timestampEvidenceWarning(snapshot), '');
  }
  const unknown = draftInventorySnapshot({ items: [draft], timestampEvidenceStatus: '__proto__' });
  assert.match(timestampEvidenceWarning(unknown), /Could not verify private draft storage/);
  assert.doesNotMatch(timestampEvidenceWarning(unknown), /__proto__/);
});

test('a draft refresh blocks row actions and duplicate refresh until the inventory response settles', async () => {
  const running = { current: false };
  const events = [];
  const setWorking = working => events.push(working);
  let complete;
  const response = new Promise(resolve => { complete = resolve; });
  const refresh = runDraftOperation(running, setWorking, async () => {
    events.push('list drafts');
    await response;
    events.push('inventory updated');
  });
  const inspect = () => runDraftOperation(running, setWorking, () => { events.push('inspect write record'); });

  assert.equal(running.current, true);
  await inspect();
  await runDraftOperation(running, setWorking, () => assert.fail('Duplicate refresh dispatched'));
  assert.deepEqual(events, [true, 'list drafts']);
  complete();
  await refresh;
  await inspect();
  assert.deepEqual(events, [true, 'list drafts', 'inventory updated', false, true, 'inspect write record', false]);
  assert.equal(running.current, false);
});

test('a failed row action releases the guard for the next refresh', async () => {
  const running = { current: false };
  const working = [];
  const setWorking = value => working.push(value);
  const inspection = runDraftOperation(running, setWorking, async () => { throw new Error('No write record'); });
  await runDraftOperation(running, setWorking, () => assert.fail('Refresh dispatched during inspection'));
  await assert.rejects(inspection, /No write record/);
  let refreshed = false;
  await runDraftOperation(running, setWorking, () => { refreshed = true; });
  assert.equal(refreshed, true);
  assert.deepEqual(working, [true, false, true, false]);
});
