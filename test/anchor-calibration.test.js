import { test } from 'node:test';
import { strict as assert } from 'node:assert';
import { correctCameraTime, estimateCameraError, validatedAnchorClock } from '../src/time-and-assignment.js';

test('anchor calibration estimates camera-minus-actual across midnight without rounding subseconds', () => {
  const camera = '2024-01-02T00:00:30.999';
  const actual = '2024-01-01T23:59:00';
  const error = estimateCameraError(camera, actual);
  assert.equal(error, 90);
  assert.equal(correctCameraTime(camera, error), '2024-01-01T23:59:00.999');
  assert.equal(estimateCameraError('2024-01-01T23:59:00', '2024-01-02T00:00:30'), -90);
});

test('anchor calibration rejects invalid and timezone-qualified times', () => {
  assert.throws(() => estimateCameraError('2024-02-30T12:00:00', '2024-02-28T12:00:00'));
  assert.throws(() => estimateCameraError('2024-02-29T12:00:00Z', '2024-02-28T12:00:00'));
  assert.throws(() => estimateCameraError(null, '2024-02-28T12:00:00'));
});

test('applied anchor evidence preserves the exact baseline and date shift', () => {
  const evidence = { photoUri: 'content://example/photo/8', baseline: '2024-02-29T07:10:22.123456789', dayShift: -23 };
  assert.deepEqual(validatedAnchorClock(evidence), evidence);
  assert.deepEqual(validatedAnchorClock({ ...evidence, dayShift: null }), { ...evidence, dayShift: null });
});

test('applied anchor evidence rejects legacy, incomplete and invalid records', () => {
  const evidence = { photoUri: 'content://example/photo/8', baseline: '2024-02-29T07:10:22.123', dayShift: 23 };
  assert.equal(validatedAnchorClock({ dayShift: 23 }), null);
  assert.equal(validatedAnchorClock({ ...evidence, photoUri: 'content://' }), null);
  assert.equal(validatedAnchorClock({ ...evidence, baseline: '2023-02-29T07:10:22.123' }), null);
  assert.equal(validatedAnchorClock({ ...evidence, baseline: `${evidence.baseline}Z` }), null);
  assert.equal(validatedAnchorClock({ ...evidence, dayShift: undefined }), null);
  assert.equal(validatedAnchorClock({ ...evidence, dayShift: 0.5 }), null);
});
