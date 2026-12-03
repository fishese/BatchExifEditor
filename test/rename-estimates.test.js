import { test } from 'node:test';
import { strict as assert } from 'node:assert';
import { estimateRenames } from '../src/rename-estimates.js';

test('filename estimates reserve both RAW and JPEG names and leave unassigned items out', () => {
  const photo = (uri, name, companion, companionName) => ({ uri, name, companion, companionName });
  const corrected = '2024-01-02T03:04:05';
  const items = [
    { photo: photo('a', 'one.jpg', 'ORF candidate', 'one.ORF'), corrected, session: {} },
    { photo: photo('b', 'two.jpg', 'none found'), corrected, session: {} },
    { photo: photo('c', 'three.jpg', 'ambiguous ORF'), corrected, session: {} },
    { photo: photo('d', 'four.jpg', 'none found'), corrected, session: null },
  ];
  const result = estimateRenames(items, ['one.jpg', 'one.ORF', 'two.jpg', 'three.jpg', 'four.jpg', 'IMG_20240102_030405_001.ORF']);
  assert.equal(result.a.jpeg, 'IMG_20240102_030405_002.jpg');
  assert.equal(result.a.raw, 'IMG_20240102_030405_002.ORF');
  assert.equal(result.b.jpeg, 'IMG_20240102_030405_003.jpg');
  assert.equal(result.c.status, 'skip');
  assert.equal(result.d, undefined);
});

test('filename estimates do not depend on folder enumeration order', () => {
  const corrected = '2024-01-02T03:04:05';
  const items = ['z.jpg', 'é.jpg', 'a.jpg'].map(name => ({ photo: { uri: `uri:${name}`, name, companion: 'none found' }, corrected, session: {} }));
  const occupied = items.map(item => item.photo.name);
  const first = estimateRenames(items, occupied);
  const second = estimateRenames([...items].reverse(), [...occupied].reverse());
  for (const item of items) assert.deepEqual(first[item.photo.uri], second[item.photo.uri]);
});
