import { test } from 'node:test';
import assert from 'node:assert/strict';
import { IDBFactory } from 'fake-indexeddb';
import { nativeHistoryIndex, openHistoryIndex } from '../src/history-index.js';

test('history index reads all baselines for a digest and exposes no write method', async () => {
  const factory = new IDBFactory();
  const index = await openHistoryIndex(factory);
  assert.equal(await index.count(), 0);
  assert.equal(index.insert, undefined);
  // Simulate records written by a future verified writer using the raw API.
  const db = await new Promise((resolve, reject) => { const req = factory.open('pme-history-v1', 1); req.onsuccess = () => resolve(req.result); req.onerror = () => reject(req.error); });
  await new Promise((resolve, reject) => { const tx = db.transaction('baselines', 'readwrite'); tx.objectStore('baselines').put({ id: 'a', codedSha256: 'digest' }); tx.objectStore('baselines').put({ id: 'b', codedSha256: 'digest' }); tx.oncomplete = resolve; tx.onerror = () => reject(tx.error); });
  assert.equal(await index.count(), 2);
  assert.deepEqual((await index.find('digest')).map(x => x.id).sort(), ['a', 'b']);
  assert.deepEqual(await index.find('other'), []);
  db.close(); index.close();
});

test('native history only accepts validated matching candidates and exposes no insertion', async () => {
  const digest = 'a'.repeat(64), id = 'b'.repeat(32);
  const index = nativeHistoryIndex({ queryCommittedHistory: async query => query.sha256 ? { items: [{ id, codedSha256: digest, originalCaptureTime: '2026:02:24 00:00:05' }] } : { count: 1 } });
  assert.equal(await index.count(), 1);
  assert.equal((await index.find(digest))[0].id, id);
  assert.equal(index.insert, undefined);
  await assert.rejects(() => index.find('bad'));
  const wrong = nativeHistoryIndex({ queryCommittedHistory: async () => ({ items: [{ id, codedSha256: 'c'.repeat(64) }] }) });
  await assert.rejects(() => wrong.find(digest));
  const invalid = nativeHistoryIndex({ queryCommittedHistory: async () => ({ count: -1 }) });
  await assert.rejects(() => invalid.count());
});