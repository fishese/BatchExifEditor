import { test } from 'node:test';
import assert from 'node:assert/strict';
import { planRenames } from '../src/rename-plan.js';

test('plans collision-safe paired names and blocks unsafe or ambiguous pairs', () => {
  const time = '2024-01-02T03:04:05';
  const files = [
    { id: 'a', name: 'a.JPG', correctedTime: time, baselineVerified: true, companionState: 'verified', companionName: 'a.ORF', pairRecoveryCapable: true },
    { id: 'b', name: 'b.jpg', correctedTime: time, baselineVerified: true, companionState: 'none' },
    { id: 'c', name: 'c.jpg', correctedTime: time, baselineVerified: true, companionState: 'ambiguous' },
    { id: 'd', name: 'd.jpg', correctedTime: time, baselineVerified: true, companionState: 'verified', companionName: 'd.orf', pairRecoveryCapable: false },
    { id: 'e', name: 'e.jpg', correctedTime: time, baselineVerified: false, companionState: 'none' },
  ];
  const results = planRenames(files, ['img_20240102_030405_001.orf']);
  assert.equal(results[0].jpeg, 'IMG_20240102_030405_002.JPG');
  assert.equal(results[0].raw, 'IMG_20240102_030405_002.ORF');
  assert.equal(results[1].jpeg, 'IMG_20240102_030405_003.jpg');
  assert.deepEqual(results.map(result => result.collisionCount), [1, 2, 0, 0, 0]);
  assert.deepEqual(results.slice(2).map(x => x.status), ['skip', 'skip', 'skip']);
  assert.ok(results.slice(2).every(x => x.jpeg === null && x.raw === null));
});

test('a previously correct JPEG and ORF pair stays unchanged on rerun', () => {
  const photo = { id: 'a', name: 'IMG_20240102_030405_001.JPG', companionName: 'IMG_20240102_030405_001.ORF', correctedTime: '2024-01-02T03:04:05', baselineVerified: true, companionState: 'verified', pairRecoveryCapable: true };
  const [plan] = planRenames([photo], [photo.name, photo.companionName]);
  assert.equal(plan.status, 'unchanged');
  assert.equal(plan.jpeg, photo.name);
  assert.equal(plan.raw, photo.companionName);
  assert.equal(plan.collisionCount, 0);
  assert.equal(planRenames([{ ...photo, companionName: 'unrelated.ORF' }], [])[0].status, 'skip');
  const collision = planRenames([photo], [photo.name, photo.name.toLowerCase(), photo.companionName])[0];
  assert.equal(collision.status, 'planned');
  assert.equal(collision.collisionCount, 1);
  assert.notEqual(collision.jpeg.toLowerCase(), photo.name.toLowerCase());
});
