import { test } from 'node:test';
import assert from 'node:assert/strict';
import { planRenames, RENAME_PRESETS, validateRenameTemplate } from '../src/rename-plan.js';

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

test('supports YYYYMMDD_HHMMSS_OriginalName preset and custom templates with site sanitization and collision suffixes', () => {
  const time = '2025-12-03T10:00:05';
  const files = [
    { id: '1', name: 'P4170211.JPG', companionName: 'P4170211.ORF', correctedTime: time, site: 'Blue Corner / Palau: East', baselineVerified: true, companionState: 'verified', pairRecoveryCapable: true },
    { id: '2', name: 'P4170212.jpg', correctedTime: time, site: 'Blue Corner / Palau: East', baselineVerified: true, companionState: 'none' },
  ];
  const origPreset = planRenames(files, ['20251203_100005_P4170211.JPG'], { template: RENAME_PRESETS[1].template });
  assert.equal(origPreset[0].status, 'planned');
  assert.equal(origPreset[0].jpeg, '20251203_100005_P4170211_001.JPG');
  assert.equal(origPreset[0].raw, '20251203_100005_P4170211_001.ORF');
  assert.equal(origPreset[0].collisionCount, 1);
  assert.equal(origPreset[1].jpeg, '20251203_100005_P4170212.jpg');
  assert.equal(origPreset[1].collisionCount, 0);

  const custom = planRenames(files, [], { template: '{YYYY}-{MM}-{DD}_{site}_{seq}' });
  assert.equal(custom[0].jpeg, '2025-12-03_Blue Corner _ Palau_ East_1.JPG');
  assert.equal(custom[0].raw, '2025-12-03_Blue Corner _ Palau_ East_1.ORF');
  assert.equal(custom[1].jpeg, '2025-12-03_Blue Corner _ Palau_ East_2.jpg');

  const alreadyNamed = planRenames([
    { id: '1', name: '20251203_100005_P4170211.JPG', correctedTime: time, baselineVerified: true, companionState: 'none' },
  ], ['20251203_100005_P4170211.JPG'], { template: '{orig}' });
  assert.equal(alreadyNamed[0].status, 'unchanged');
});

test('rejects invalid rename templates with clear reasons', () => {
  for (const bad of ['', '   ', '../bad', 'dir/file_{seq3}', 'a:b_{seq3}', '{unknown}_{seq3}', 'unclosed_{YYYY', 'extra}_brace', '.hidden_{seq3}']) {
    const check = validateRenameTemplate(bad);
    assert.equal(check.valid, false, `Expected ${JSON.stringify(bad)} to be rejected`);
    assert.ok(check.reason);
  }
  const skipped = planRenames(
    [{ id: '1', name: 'a.jpg', correctedTime: '2025-12-03T10:00:00', baselineVerified: true, companionState: 'none' }],
    [],
    { template: 'bad/{YYYY}' }
  );
  assert.equal(skipped[0].status, 'skip');
  assert.match(skipped[0].reason, /invalid filename characters/i);
});
