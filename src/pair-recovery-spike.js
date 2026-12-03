// Synthetic-only paired rename simulation. No locking or crash-durable directory
// fsync guarantee; this cannot be used as a production file transaction.
import { open, readFile, rename, stat } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import { join } from 'node:path';

const hash = async path => createHash('sha256').update(await readFile(path)).digest('hex');
async function exists(path) { try { await stat(path); return true; } catch (e) { if (e.code === 'ENOENT') return false; throw e; } }
async function journal(dir, data) {
  const path = join(dir, 'pair.json'), next = `${path}.next`, f = await open(next, 'wx');
  try { await f.writeFile(JSON.stringify(data)); await f.sync(); } finally { await f.close(); }
  await rename(next, path);
}
const paths = dir => ({ jpeg: join(dir, 'old.JPG'), raw: join(dir, 'old.ORF'), newJpeg: join(dir, 'new.JPG'), newRaw: join(dir, 'new.ORF') });

export async function simulatePairRename(dir, crashAt) {
  const p = paths(dir);
  if (await exists(p.newJpeg) || await exists(p.newRaw) || await exists(join(dir, 'pair.json'))) throw new Error('Destination or journal exists');
  const state = { version: 1, jpeg: await hash(p.jpeg), raw: await hash(p.raw), phase: 'prepared' };
  await journal(dir, state);
  if (crashAt === 'prepared') throw new Error('Simulated interruption');
  state.phase = 'moving-jpeg'; await journal(dir, state);
  if (await exists(p.newJpeg) || await hash(p.jpeg) !== state.jpeg) throw new Error('JPEG identity changed');
  await rename(p.jpeg, p.newJpeg);
  if (crashAt === 'jpeg') throw new Error('Simulated interruption');
  state.phase = 'moving-raw'; await journal(dir, state);
  if (await exists(p.newRaw) || await hash(p.raw) !== state.raw) throw new Error('RAW identity changed');
  await rename(p.raw, p.newRaw);
  if (crashAt === 'raw') throw new Error('Simulated interruption');
  state.phase = 'renamed'; await journal(dir, state);
}

export async function recoverPairSimulation(dir, crashAfterFirst = false) {
  const p = paths(dir), state = JSON.parse(await readFile(join(dir, 'pair.json'), 'utf8'));
  if (state.version !== 1 || !/^[a-f0-9]{64}$/.test(state.jpeg) || !/^[a-f0-9]{64}$/.test(state.raw)) throw new Error('Invalid journal');
  const entries = [[p.jpeg, p.newJpeg, state.jpeg], [p.raw, p.newRaw, state.raw]];
  const moves = [];
  for (const [original, target, expected] of entries) {
    const hasOriginal = await exists(original), hasTarget = await exists(target);
    if (hasOriginal === hasTarget) throw new Error('Pair needs review');
    const actual = hasOriginal ? original : target;
    if (await hash(actual) !== expected) throw new Error('Pair identity mismatch');
    if (hasTarget) moves.push([target, original]);
  }
  for (const [index, [from, to]] of moves.entries()) {
    if (await exists(to)) throw new Error('Recovery destination exists');
    await rename(from, to);
    if (crashAfterFirst && index === 0) throw new Error('Simulated recovery interruption');
  }
  return 'restored';
}
