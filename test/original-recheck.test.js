import { test } from 'node:test';
import assert from 'node:assert/strict';
import { compareOriginalFingerprints, normalizeOriginalAccess, normalizeSourceRechecks } from '../src/original-recheck.js';

const hashA = 'a'.repeat(64), hashB = 'b'.repeat(64);
const previous = {
  same: { state: 'original bytes fingerprinted', sha256: hashA },
  edited: { state: 'original bytes fingerprinted', sha256: hashA },
  metadata: { state: 'original bytes fingerprinted', sha256: hashA },
  denied: { state: 'original bytes fingerprinted', sha256: hashA },
  missing: { state: 'original bytes fingerprinted', sha256: hashA },
  duplicate: { state: 'original bytes fingerprinted', sha256: hashA },
  malformed: { state: 'original bytes fingerprinted', sha256: hashA },
  noBaseline: { state: 'permission required', sha256: null },
};

test('initial access rejects malformed, missing and duplicate results without inventing a fingerprint', () => {
  const sources = ['ok', 'changed', 'unknown', 'denied', 'unsupported', 'unavailable', 'missing', 'duplicate', 'badHash', 'badState'].map(uri => ({ uri }));
  const results = [
    { uri: 'ok', state: 'original bytes fingerprinted', sha256: hashA },
    ...['changed', 'unknown', 'denied', 'unsupported', 'unavailable'].map((uri, i) => ({ uri, state: ['source changed', 'source unknown', 'permission required', 'unsupported', 'unavailable'][i], sha256: hashA })),
    { uri: 'duplicate', state: 'original bytes fingerprinted', sha256: hashA },
    { uri: 'duplicate', state: 'source changed' },
    { uri: 'badHash', state: 'original bytes fingerprinted', sha256: 'bad' },
    { uri: 'badState', state: 'unexpected', sha256: hashA },
    { uri: 'extra', state: 'original bytes fingerprinted', sha256: hashA },
  ];
  const normalized = normalizeOriginalAccess(sources, results);
  assert.deepEqual(normalized.ok, { state: 'original bytes fingerprinted', sha256: hashA });
  assert.deepEqual(['changed', 'unknown', 'denied', 'unsupported', 'unavailable'].map(uri => normalized[uri].state), ['source changed', 'source unknown', 'permission required', 'unsupported', 'unavailable']);
  for (const uri of ['missing', 'duplicate', 'badHash', 'badState']) assert.deepEqual(normalized[uri], { state: 'source unknown', sha256: null });
  assert.equal(normalized.denied.sha256, null);
  assert.equal(Object.hasOwn(normalized, 'extra'), false);
  assert.equal(normalizeOriginalAccess([{ uri: 'missing' }], null).missing.state, 'source unknown');
});

test('compares full bytes and fails closed for missing, duplicate or unreadable results', () => {
  const results = [
    { uri: 'same', state: 'original bytes fingerprinted', sha256: hashA },
    { uri: 'edited', state: 'original bytes fingerprinted', sha256: hashB },
    { uri: 'metadata', state: 'source changed' },
    { uri: 'denied', state: 'permission required' },
    { uri: 'duplicate', state: 'original bytes fingerprinted', sha256: hashA },
    { uri: 'duplicate', state: 'original bytes fingerprinted', sha256: hashA },
    { uri: 'malformed', state: 'original bytes fingerprinted', sha256: 'bad' },
    { uri: 'extra', state: 'original bytes fingerprinted', sha256: hashA },
  ];
  assert.deepEqual(compareOriginalFingerprints(previous, results), {
    same: 'matched', edited: 'changed', metadata: 'changed', denied: 'inconclusive',
    missing: 'inconclusive', duplicate: 'inconclusive', malformed: 'inconclusive',
  });
  assert.equal(previous.edited.sha256, hashA);
});

test('requires a valid previous successful fingerprint', () => {
  assert.deepEqual(compareOriginalFingerprints({ invalid: { state: 'original bytes fingerprinted', sha256: 'bad' } }, [{ uri: 'invalid', state: 'original bytes fingerprinted', sha256: hashA }]), {});
  assert.deepEqual(compareOriginalFingerprints(previous, null), Object.fromEntries(Object.entries(previous).filter(([, value]) => value.sha256).map(([uri]) => [uri, 'inconclusive'])));
});

test('source rechecks treat missing, duplicate and unrecognized results as unknown', () => {
  const files = ['ok', 'changed', 'missing', 'duplicate', 'invalid'].map(uri => ({ source: { uri } }));
  const results = [
    { uri: 'ok', state: 'no metadata change observed' }, { uri: 'changed', state: 'changed' },
    { uri: 'duplicate', state: 'no metadata change observed' }, { uri: 'duplicate', state: 'changed' },
    { uri: 'invalid', state: 'unexpected' }, { uri: 'extra', state: 'no metadata change observed' },
  ];
  assert.deepEqual(normalizeSourceRechecks(files, results), { ok: 'no metadata change observed', changed: 'changed', missing: 'unknown', duplicate: 'unknown', invalid: 'unknown' });
});
