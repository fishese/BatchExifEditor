import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, writeFile, readFile, rm } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { simulateReplacement, recoverSimulation } from '../src/recovery-spike.js';

for (const phase of ['prepared', 'held', 'installed']) {
  test(`restores synthetic original after interruption at ${phase}`, async () => {
    const dir = await mkdtemp(join(tmpdir(), 'pme-recovery-'));
    try {
      await writeFile(join(dir, 'original.jpg'), 'original');
      await writeFile(join(dir, 'replacement.jpg'), 'replacement');
      await assert.rejects(simulateReplacement(dir, phase), /Simulated interruption/);
      await recoverSimulation(dir);
      assert.equal(await readFile(join(dir, 'original.jpg'), 'utf8'), 'original');
      if (phase === 'installed') assert.equal(await readFile(join(dir, 'candidate.jpg'), 'utf8'), 'replacement');
    } finally { await rm(dir, { recursive: true, force: true }); }
  });
}

test('refuses recovery when the protected original has changed', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'pme-recovery-'));
  try {
    await writeFile(join(dir, 'original.jpg'), 'original');
    await writeFile(join(dir, 'replacement.jpg'), 'replacement');
    await assert.rejects(simulateReplacement(dir, 'held'));
    await writeFile(join(dir, 'hold.jpg'), 'tampered');
    await assert.rejects(recoverSimulation(dir), /verification/);
    assert.equal(await readFile(join(dir, 'hold.jpg'), 'utf8'), 'tampered');
  } finally { await rm(dir, { recursive: true, force: true }); }
});

for (const phase of ['prepared', 'moving-original', 'installing', 'installed']) {
  test(`preserves the original when a synthetic journal write runs out of space at ${phase}`, async () => {
    const dir = await mkdtemp(join(tmpdir(), 'pme-recovery-'));
    try {
      await writeFile(join(dir, 'original.jpg'), 'original');
      await writeFile(join(dir, 'replacement.jpg'), 'replacement');
      await assert.rejects(simulateReplacement(dir, undefined, phase), { code: 'ENOSPC' });
      if (phase !== 'prepared') await recoverSimulation(dir);
      assert.equal(await readFile(join(dir, 'original.jpg'), 'utf8'), 'original');
      if (phase === 'installed') assert.equal(await readFile(join(dir, 'candidate.jpg'), 'utf8'), 'replacement');
      assert.equal(await readFile(join(dir, 'journal.json.next'), 'utf8'), '{"partial":');
    } finally { await rm(dir, { recursive: true, force: true }); }
  });
}

test('recovery refuses to overwrite an existing synthetic candidate', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'pme-recovery-'));
  try {
    await writeFile(join(dir, 'original.jpg'), 'original');
    await writeFile(join(dir, 'replacement.jpg'), 'replacement');
    await assert.rejects(simulateReplacement(dir, 'installed'));
    await writeFile(join(dir, 'candidate.jpg'), 'existing');
    await assert.rejects(recoverSimulation(dir), /collision/);
    assert.equal(await readFile(join(dir, 'hold.jpg'), 'utf8'), 'original');
    assert.equal(await readFile(join(dir, 'original.jpg'), 'utf8'), 'replacement');
    assert.equal(await readFile(join(dir, 'candidate.jpg'), 'utf8'), 'existing');
  } finally { await rm(dir, { recursive: true, force: true }); }
});
