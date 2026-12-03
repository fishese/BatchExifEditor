import { test } from 'node:test';
import assert from 'node:assert/strict';
import { confirmBaseline, baselineForPhoto, embeddedBaselineForPhoto } from '../src/baseline-review.js';

test('a manually supplied baseline requires acknowledgement and matching source hints', () => {
  const photo = { uri: 'content://example/1', size: 100, modified: 42 };
  assert.throws(() => confirmBaseline(photo, '2024-01-01T10:00:00', false));
  assert.throws(() => confirmBaseline(photo, '2024-02-30T10:00:00', true));
  assert.throws(() => confirmBaseline({ ...photo, modified: -1 }, '2024-01-01T10:00:00', true));
  const baseline = confirmBaseline(photo, '2024-01-01T10:00:00.123456', true);
  assert.equal(baselineForPhoto(photo, baseline), '2024-01-01T10:00:00.123456');
  assert.equal(baselineForPhoto({ ...photo, modified: 43 }, baseline), null);
});

test('embedded original time can guide a repeat preview without using the edited timestamp', () => {
  const photo = { provenance: 'detected', embeddedBaseline: '2024:01:01 10:00:00', embeddedSubseconds: '123', captureTime: '2026:02:23 10:00:00' };
  assert.equal(embeddedBaselineForPhoto(photo), '2024-01-01T10:00:00.123');
  assert.equal(embeddedBaselineForPhoto({ ...photo, provenance: 'invalid' }), null);
  assert.equal(embeddedBaselineForPhoto({ ...photo, embeddedBaseline: '2024:01:01 10:00:00.999' }), null);
  assert.equal(embeddedBaselineForPhoto({ ...photo, embeddedBaseline: '2024:02:30 10:00:00' }), null);
});
