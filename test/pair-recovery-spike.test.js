import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, writeFile, readFile, rm } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { simulatePairRename, recoverPairSimulation } from '../src/pair-recovery-spike.js';

for (const phase of ['prepared', 'jpeg', 'raw']) test(`pair recovery restores both synthetic names after ${phase}`, async () => {
  const dir = await mkdtemp(join(tmpdir(), 'pme-pair-'));
  try {
    await writeFile(join(dir, 'old.JPG'), 'jpeg'); await writeFile(join(dir, 'old.ORF'), 'raw');
    await assert.rejects(simulatePairRename(dir, phase), /Simulated interruption/);
    if (phase === 'raw') await assert.rejects(recoverPairSimulation(dir, true), /Simulated recovery interruption/);
    assert.equal(await recoverPairSimulation(dir), 'restored');
    assert.equal(await readFile(join(dir, 'old.JPG'), 'utf8'), 'jpeg');
    assert.equal(await readFile(join(dir, 'old.ORF'), 'utf8'), 'raw');
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test('pair rename refuses an existing destination without moving either source', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'pme-pair-'));
  try {
    await writeFile(join(dir, 'old.JPG'), 'jpeg'); await writeFile(join(dir, 'old.ORF'), 'raw'); await writeFile(join(dir, 'new.ORF'), 'unrelated');
    await assert.rejects(simulatePairRename(dir), /exists/);
    assert.equal(await readFile(join(dir, 'old.JPG'), 'utf8'), 'jpeg');
    assert.equal(await readFile(join(dir, 'old.ORF'), 'utf8'), 'raw');
    assert.equal(await readFile(join(dir, 'new.ORF'), 'utf8'), 'unrelated');
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test('pair recovery checks both identities before moving either file', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'pme-pair-'));
  try {
    await writeFile(join(dir, 'old.JPG'), 'jpeg'); await writeFile(join(dir, 'old.ORF'), 'raw');
    await assert.rejects(simulatePairRename(dir, 'raw'), /Simulated interruption/);
    await writeFile(join(dir, 'new.ORF'), 'tampered');
    await assert.rejects(recoverPairSimulation(dir), /identity mismatch/);
    assert.equal(await readFile(join(dir, 'new.JPG'), 'utf8'), 'jpeg');
    assert.equal(await readFile(join(dir, 'new.ORF'), 'utf8'), 'tampered');
  } finally { await rm(dir, { recursive: true, force: true }); }
});
