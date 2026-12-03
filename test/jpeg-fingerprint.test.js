import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, readFile, writeFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fingerprint } from '../src/jpeg-fingerprint.js';

const segment = (marker, bytes) => [0xff, marker, 0, bytes.length + 2, ...bytes];
const jpeg = (meta = [1], quant = 1, entropy = [5, 0xff, 0, 6, 0xff, 0xd0, 7], trailer = []) => Buffer.from([
  0xff, 0xd8, ...segment(0xe1, meta), ...segment(0xdb, [0, ...Array(64).fill(quant)]),
  ...segment(0xc2, [8, 0, 1, 0, 1, 1, 1, 0x11, 0]), ...segment(0xc4, [0, 1, ...Array(15).fill(0), 0]), ...segment(0xdd, [0, 1]), ...segment(0xda, [1, 1, 0, 0, 0, 0]),
  ...entropy, ...segment(0xc4, [0, 1, ...Array(15).fill(0), 0]), ...segment(0xda, [1, 1, 0, 1, 63, 0]), 42,
  0xff, 0xd9, ...trailer,
]);

test('progressive scans, metadata exclusion and independent trailer', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'pme-'));
  try {
    const files = [jpeg([1], 1, undefined, [1, 2]), jpeg([8, 9], 1, undefined, [3]), jpeg([1], 2), jpeg([1], 1, [5, 6])];
    const results = [];
    for (let i = 0; i < files.length; i++) { const p = join(dir, `${i}.jpg`); await writeFile(p, files[i]); results.push(await fingerprint(p)); }
    assert.equal(results[0].sha256, results[1].sha256);
    assert.notEqual(results[0].trailerSha256, results[1].trailerSha256);
    assert.equal(results[0].trailerLength, 2);
    assert.notEqual(results[0].sha256, results[2].sha256);
    assert.notEqual(results[0].sha256, results[3].sha256);
    await writeFile(join(dir, 'bad.jpg'), files[0].subarray(0, 12));
    await assert.rejects(fingerprint(join(dir, 'bad.jpg')));
    await writeFile(join(dir, 'bad-restart.jpg'), jpeg([1], 1, [5, 0xff, 0xd1, 7]));
    await assert.rejects(fingerprint(join(dir, 'bad-restart.jpg')), /restart/i);
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test('real synthetic baseline and progressive JPEGs have stable versioned fingerprints', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'pme-'));
  try {
    for (const [name, expected] of [['synthetic-baseline', 'e48acdff1ff41ce04a972a51b0992a423304ebb2a82715b6d42784a911c9340a'], ['synthetic-progressive', '8a2f885c37ce5580f113f8ce9eb317c5f2f75a6e990b65bdfc436a143d316bdb']]) {
      const original = await readFile(new URL(`./fixtures/${name}.jpg`, import.meta.url));
      const alteredMetadata = Buffer.concat([original.subarray(0, 2), Buffer.from([0xff, 0xe1, 0, 5, 1, 2, 3]), original.subarray(2), Buffer.from([9, 8, 7])]);
      const target = join(dir, `${name}.jpg`);
      await writeFile(target, alteredMetadata);
      const result = await fingerprint(target);
      assert.equal(result.sha256, expected);
      assert.equal(result.trailerLength, 3);
      for (const marker of [0xdb, 0xda]) {
        const changed = Buffer.from(original);
        const at = changed.indexOf(Buffer.from([0xff, marker]));
        assert.notEqual(at, -1);
        changed[at + (marker === 0xda ? 6 : 5)] ^= 1;
        await writeFile(target, changed);
        assert.notEqual((await fingerprint(target)).sha256, expected);
      }
      for (const [marker, relative, value] of [[0xdb, 5, 0], [0xda, 4, 0], [0xc4, 5, 255]]) {
        const malformed = Buffer.from(original), at = malformed.indexOf(Buffer.from([0xff, marker]));
        assert.notEqual(at, -1); malformed[at + relative] = value;
        await writeFile(target, malformed);
        await assert.rejects(fingerprint(target));
      }
    }
  } finally { await rm(dir, { recursive: true, force: true }); }
});
