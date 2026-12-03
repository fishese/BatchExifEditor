import { test } from 'node:test';
import assert from 'node:assert/strict';
import { lockRescannedSources, restoreMoves } from '../src/resume-batch.js';

test('rescan keeps only matching manual assignments and locks changed photos unassigned', () => {
  const batch = { sources: [{ uri: 'a', size: 1, modified: 10 }, { uri: 'b', size: 2, modified: 20 }, { uri: 'c', size: 3, modified: 30 }], moves: { a: 'dive', b: 'dive', c: 'dive' } };
  const result = restoreMoves(batch, [{ uri: 'a', size: 1, modified: 10 }, { uri: 'b', size: 2, modified: 21 }], new Set(['dive']));
  assert.deepEqual(result, { moves: { a: 'dive', b: '' }, dropped: 2 });
  assert.deepEqual(restoreMoves(batch, [{ uri: 'a', size: 1, modified: 10 }], new Set()), { moves: { a: '' }, dropped: 3 });
});

test('an unreadable photo cannot regain a manual assignment even when its metadata is unchanged', () => {
  const batch = { sources: [{ uri: 'a', size: 4, modified: 10 }], moves: { a: 'dive' } };
  assert.deepEqual(restoreMoves(batch, [{ uri: 'a', size: 4, modified: 10, metadataStatus: 'unreadable' }], new Set(['dive'])), { moves: { a: '' }, dropped: 1 });
});

test('a fingerprint mismatch stays unassigned after rescan even if file hints match', () => {
  const previous = { moves: { a: 'dive', b: 'other' }, dropped: 0 };
  const result = lockRescannedSources(previous, [{ uri: 'a' }, { uri: 'b' }, { uri: 'c' }], new Set(['a', 'c']));
  assert.deepEqual(result, { moves: { a: '', b: 'other', c: '' }, dropped: 2 });
  assert.deepEqual(previous, { moves: { a: 'dive', b: 'other' }, dropped: 0 });
  assert.deepEqual(lockRescannedSources({ moves: { a: '' }, dropped: 1 }, [{ uri: 'a' }], new Set(['a'])), { moves: { a: '' }, dropped: 1 });
});
