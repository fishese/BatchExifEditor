import test from 'node:test';
import assert from 'node:assert/strict';
import { SOURCE_MUTATION_KEY, acknowledgeSourceRescan, createSourceMutation, observeSourceMutation, persistSelectionWithMutationLocks, readSourceMutation, sourceMutationUris, withSourceMutation } from '../src/source-mutations.js';

const a = 'content://photos/a', b = 'content://photos/b', c = 'content://photos/c';
const sources = [a, b, c].map(uri => ({ uri }));
const drafts = [{ reviewId: 'one', uri: a }, { reviewId: 'two', uri: b }];
const reviewed = [{ reviewId: 'one' }, { reviewId: 'two' }];
const marker = () => createSourceMutation('batch', reviewed, drafts, sources, 'operation-1');
function storage() {
  const values = new Map([['pme.batch.v1', JSON.stringify({ sources, needsRescan: [c], moves: { [a]: 'session' } })]]);
  return { failKey: null, getItem: key => values.get(key) ?? null,
    setItem(key, value) { if (key === this.failKey) throw new Error('Storage full'); values.set(key, value); },
    removeItem: key => values.delete(key) };
}
const locks = store => JSON.parse(store.getItem('pme.batch.v1')).needsRescan;
const idle = { running: false, sourceMutationIdle: true };
const observe = (store, status = idle, own = false, invalidate = () => {}, currentSources = sources) =>
  observeSourceMutation(store, readSourceMutation(store), status, own, invalidate, currentSources);

test('maps reviewed IDs through draft metadata and falls back to all current photos if any mapping is unavailable', () => {
  assert.deepEqual(sourceMutationUris(marker()), [a, b]);
  for (const available of [drafts.slice(0, 1), [drafts[0], { reviewId: 'two', uri: a }], [...drafts, { reviewId: 'one', uri: c }], [{ reviewId: 'one', uri: 'file:///unusable' }]]) {
    const unknown = createSourceMutation('batch', reviewed, available, sources, 'operation');
    assert.equal(unknown.fallback, true);
    assert.deepEqual(new Set(sourceMutationUris(unknown)), new Set([a, b, c]));
  }
});

test('saves marker and selection locks and invalidates evidence before native dispatch, preserving partial results', async () => {
  const store = storage(), events = [];
  const partial = { items: [{ reviewId: 'one', status: 'COMMITTED' }, { reviewId: 'two', status: 'NEEDS_RECOVERY' }], cancelled: false };
  const result = await withSourceMutation(store, marker(), value => events.push(['invalidate', value.uris]), async () => {
    events.push(['dispatch']);
    assert.ok(readSourceMutation(store));
    assert.deepEqual(new Set(locks(store)), new Set([a, b, c]));
    assert.equal(events[0][0], 'invalidate');
    return partial;
  }, sources);
  assert.equal(result, partial);
  assert.deepEqual(events.map(event => event[0]), ['invalidate', 'dispatch', 'invalidate']);
  assert.equal(readSourceMutation(store).settled, undefined);
  assert.equal(observe(store).settled, true);
  assert.deepEqual(new Set(locks(store)), new Set([a, b, c]));
  assert.equal(JSON.parse(store.getItem('pme.batch.v1')).moves[a], 'session');
});

test('failed marker or selection persistence fails closed before dispatch', async () => {
  for (const key of [SOURCE_MUTATION_KEY, 'pme.batch.v1']) {
    const store = storage(); store.failKey = key;
    let dispatched = false;
    await assert.rejects(withSourceMutation(store, marker(), () => {}, async () => { dispatched = true; }), /not started/);
    assert.equal(dispatched, false);
  }
});

test('uncertain failures and cancellation conservatively retain all candidate rescan locks without changing the error/result', async () => {
  const store = storage(), failure = new Error('Bridge lost after first source mutation');
  await assert.rejects(withSourceMutation(store, marker(), () => {}, async () => { throw failure; }), error => error === failure);
  assert.deepEqual(new Set(locks(store)), new Set([a, b, c]));
  assert.equal(observe(store).settled, true);
  const cancelled = { items: [{ reviewId: 'one', status: 'NO_CHANGE' }], cancelled: true };
  assert.equal(await withSourceMutation(store, marker(), () => {}, async () => cancelled), cancelled);
  assert.deepEqual(new Set(locks(store)), new Set([a, b, c]));
});

test('cold entry and an already finished first status snapshot settle pending evidence but keep rescan locks', () => {
  const store = storage(); store.setItem(SOURCE_MUTATION_KEY, JSON.stringify(marker()));
  const loaded = readSourceMutation(store);
  assert.deepEqual(sourceMutationUris(loaded), [a, b]);
  const invalidated = [];
  assert.equal(observe(store, idle, false, value => invalidated.push(value)).settled, true);
  assert.equal(invalidated.length, 1);
  assert.deepEqual(new Set(locks(store)), new Set([a, b, c]));
  observe(store, idle, false, value => invalidated.push(value));
  assert.equal(invalidated.length, 1);
});

test('background completion invalidates again even if a scan cleared locks while the job was running', () => {
  const store = storage(); store.setItem(SOURCE_MUTATION_KEY, JSON.stringify(marker()));
  const invalidated = [];
  assert.ok(observe(store, { running: true, sourceMutationIdle: false }, false, value => invalidated.push(value)));
  store.setItem('pme.batch.v1', JSON.stringify({ sources, needsRescan: [] }));
  assert.equal(observe(store, idle, false, value => invalidated.push(value)).settled, true);
  assert.equal(invalidated.length, 1);
  assert.deepEqual(new Set(locks(store)), new Set([a, b]));
});

test('own restore stays pending during its native operation and invalidates only its known source', async () => {
  const store = storage(), restore = createSourceMutation('restore', [{ reviewId: 'one' }], drafts, sources, 'restore-1');
  const response = { gallery: 'SCANNED' };
  assert.deepEqual(restore.uris, [a]);
  assert.equal(await withSourceMutation(store, restore, () => {}, async () => {
    assert.ok(observe(store, idle, true, () => { throw new Error('Premature completion'); }));
    return response;
  }), response);
  assert.deepEqual(new Set(locks(store)), new Set([a, c]));
});

test('corrupt pending evidence locks all current photos; storage failure during settlement retains evidence', () => {
  const store = storage(); store.setItem(SOURCE_MUTATION_KEY, '{broken');
  let affected;
  store.failKey = 'pme.batch.v1';
  assert.ok(observe(store, idle, false, value => { affected = sourceMutationUris(value, sources); }, sources));
  assert.deepEqual(new Set(affected), new Set([a, b, c]));
  store.failKey = null;
  assert.equal(observe(store, idle, false, () => {}, sources).settled, true);
  assert.deepEqual(new Set(locks(store)), new Set([a, b, c]));
});

test('stale selection persistence cannot erase pending or settled locks; only a post-completion scan acknowledges them', async () => {
  const store = storage();
  let earlyScan;
  await withSourceMutation(store, marker(), () => {}, async () => {
    earlyScan = readSourceMutation(store);
    persistSelectionWithMutationLocks(store, { sources, needsRescan: [] });
    assert.deepEqual(new Set(locks(store)), new Set([a, b]));
  }, sources);
  assert.equal(observe(store).settled, true);
  persistSelectionWithMutationLocks(store, { sources, needsRescan: [] });
  assert.deepEqual(new Set(locks(store)), new Set([a, b]));
  assert.deepEqual(new Set(acknowledgeSourceRescan(store, earlyScan, sources)), new Set([a, b]));
  const postCompletionScan = readSourceMutation(store);
  assert.deepEqual(acknowledgeSourceRescan(store, postCompletionScan, sources), []);
  assert.equal(readSourceMutation(store), null);
  persistSelectionWithMutationLocks(store, { sources, needsRescan: [] });
  assert.deepEqual(locks(store), []);
});

test('a newer edit started during a scan cannot be acknowledged by the older scan', async () => {
  const store = storage();
  await withSourceMutation(store, marker(), () => {}, async () => ({}), sources);
  const scan = observe(store);
  const next = { ...marker(), id: 'operation-2' };
  await withSourceMutation(store, next, () => {}, async () => ({}), sources);
  assert.equal(observe(store).settled, true);
  assert.deepEqual(new Set(acknowledgeSourceRescan(store, scan, sources)), new Set([a, b]));
  assert.equal(readSourceMutation(store).id, 'operation-2');
});

test('silent storage write loss fails readback before native dispatch', async () => {
  for (const lost of [SOURCE_MUTATION_KEY, 'pme.batch.v1']) {
    const store = storage(), originalSet = store.setItem;
    store.setItem = function(key, value) { if (key !== lost) originalSet.call(this, key, value); };
    let dispatches = 0;
    await assert.rejects(withSourceMutation(store, marker(), () => {}, async () => { dispatches++; }),
      error => error.sourceMutationNotStarted === true);
    assert.equal(dispatches, 0);
  }
});

test('selection changes retain only overlapping locks and cold restart still sees the settled marker', async () => {
  const store = storage();
  await withSourceMutation(store, marker(), () => {}, async () => ({}), sources);
  assert.equal(observe(store).settled, true);
  persistSelectionWithMutationLocks(store, { sources: [sources[0], sources[2]], needsRescan: [] });
  assert.deepEqual(locks(store), [a]);
  const restarted = readSourceMutation(store);
  assert.equal(restarted.settled, true);
  assert.deepEqual(new Set(sourceMutationUris(restarted)), new Set([a, b]));
  assert.deepEqual(acknowledgeSourceRescan(store, restarted, [sources[0], sources[2]]), []);
  assert.deepEqual(readSourceMutation(store).uris, [b]);
  persistSelectionWithMutationLocks(store, { sources: [sources[1]], needsRescan: [] });
  assert.deepEqual(locks(store), [b]);
});


test('a recreated web view with an active restore cannot settle or certify a concurrent scan', () => {
  const store = storage();
  const restore = createSourceMutation('restore', [reviewed[0]], drafts, sources, 'restore-1');
  store.setItem(SOURCE_MUTATION_KEY, JSON.stringify(restore));
  const scanStartedDuringRestore = readSourceMutation(store);
  const previousBatchStatus = { running: false };
  const activeRestore = { running: false, sourceMutationIdle: false };
  for (const status of [previousBatchStatus, activeRestore]) {
    assert.equal(observe(store, status).settled, undefined);
    assert.deepEqual(acknowledgeSourceRescan(store, scanStartedDuringRestore, sources), [a]);
  }
  assert.equal(observe(store).settled, true);
  assert.deepEqual(acknowledgeSourceRescan(store, scanStartedDuringRestore, sources), [a]);
  assert.deepEqual(acknowledgeSourceRescan(store, readSourceMutation(store), sources), []);
});

test('a late idle response can only settle the exact marker sent with the native query', () => {
  const store = storage();
  const prior = marker();
  store.setItem(SOURCE_MUTATION_KEY, JSON.stringify(prior));
  const requested = readSourceMutation(store);
  store.setItem(SOURCE_MUTATION_KEY, JSON.stringify({ ...prior, id: 'operation-2' }));
  assert.equal(observeSourceMutation(store, requested, idle, false, () => assert.fail('invalidated a new operation')).settled, undefined);
  assert.equal(observe(store).settled, true);
});

test('an ambiguous source still requires a fresh scan of a selection discovered during native mutation', () => {
  const store = storage(), discovered = [{ uri: 'content://photos/discovered' }];
  const unknown = createSourceMutation('restore', [reviewed[0]], [], sources, 'restore-unknown');
  store.setItem(SOURCE_MUTATION_KEY, JSON.stringify(unknown));
  const early = readSourceMutation(store);
  const finished = observe(store);
  assert.deepEqual(acknowledgeSourceRescan(store, early, discovered), discovered.map(photo => photo.uri));
  assert.deepEqual(acknowledgeSourceRescan(store, finished, discovered), []);
  assert.deepEqual(readSourceMutation(store).uris, [a, b, c]);
});


test('a draft URI missing from an active or remembered selection locks possible provider aliases', async () => {
  const document = { uri: 'content://com.android.providers.media.documents/document/image%3A1' };
  const media = { uri: 'content://media/external/images/media/1' };
  const candidate = [{ reviewId: 'aliased', uri: media.uri }];
  // The source can match the other selection exactly while still looking
  // different to the current or resumable preview.
  for (const [live, saved] of [[[document, sources[0]], [media]], [[media], [document, sources[0]]]]) {
    const mutation = createSourceMutation('restore', candidate, candidate, live, 'aliased-restore', saved);
    assert.equal(mutation.fallback, true);
    assert.deepEqual(new Set(sourceMutationUris(mutation)), new Set([document.uri, media.uri, a]));
    const store = storage();
    store.setItem('pme.batch.v1', JSON.stringify({ sources: saved, needsRescan: [] }));
    await withSourceMutation(store, mutation, () => {}, async () => {
      assert.deepEqual(locks(store), saved.map(source => source.uri));
    }, [...live, ...saved]);
    assert.deepEqual(sourceMutationUris(readSourceMutation(store), live).filter(uri => live.some(photo => photo.uri === uri)).sort(),
      live.map(source => source.uri).sort());
  }
});
