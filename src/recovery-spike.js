// Synthetic-files-only M0a simulation. Not a production transaction engine:
// no cross-process lock, directory fsync guarantee or concurrent-writer defense.
import { open, readFile, rename, stat, copyFile } from 'node:fs/promises';
import { constants } from 'node:fs';
import { createHash } from 'node:crypto';
import { join } from 'node:path';

async function exists(path) { try { await stat(path); return true; } catch (e) { if (e.code === 'ENOENT') return false; throw e; } }
async function digest(path) { return createHash('sha256').update(await readFile(path)).digest('hex'); }
async function writeJournal(path, data, failJournalAt) {
  const next = `${path}.next`;
  const file = await open(next, 'wx');
  try {
    if (data.state === failJournalAt) {
      await file.writeFile('{"partial":');
      const error = new Error('Simulated no space while writing journal'); error.code = 'ENOSPC'; throw error;
    }
    await file.writeFile(JSON.stringify(data)); await file.sync();
  } finally { await file.close(); }
  await rename(next, path);
}

// Directory must contain synthetic original.jpg and replacement.jpg. No real
// photo is accepted by any public interface in the app; this is a unit spike.
export async function simulateReplacement(dir, crashAt, failJournalAt) {
  const original = join(dir, 'original.jpg'), replacement = join(dir, 'replacement.jpg');
  const hold = join(dir, 'hold.jpg'), journal = join(dir, 'journal.json');
  if (await exists(hold) || await exists(journal) || await exists(`${journal}.next`)) throw new Error('Existing transaction');
  const baseline = await digest(original);
  const desired = await digest(replacement);
  const state = { version: 1, baseline, desired, state: 'prepared' };
  await writeJournal(journal, state, failJournalAt);
  if (crashAt === 'prepared') throw new Error('Simulated interruption');
  state.state = 'moving-original'; await writeJournal(journal, state, failJournalAt);
  if (await digest(original) !== baseline || await exists(hold)) throw new Error('Source changed');
  await rename(original, hold);
  if (crashAt === 'held') throw new Error('Simulated interruption');
  state.state = 'installing'; await writeJournal(journal, state, failJournalAt);
  if (await exists(original) || await digest(replacement) !== desired) throw new Error('Destination conflict');
  await rename(replacement, original);
  if (crashAt === 'installed') throw new Error('Simulated interruption');
  state.state = 'installed'; await writeJournal(journal, state, failJournalAt);
}

export async function recoverSimulation(dir) {
  const original = join(dir, 'original.jpg'), hold = join(dir, 'hold.jpg');
  const journal = JSON.parse(await readFile(join(dir, 'journal.json'), 'utf8'));
  if (journal.version !== 1 || !/^[a-f0-9]{64}$/.test(journal.baseline)) throw new Error('Invalid journal');
  if (!(await exists(hold))) {
    if (!(await exists(original)) || await digest(original) !== journal.baseline) throw new Error('Original needs review');
    return 'original intact';
  }
  if (await digest(hold) !== journal.baseline) throw new Error('Backup failed verification');
  const rescue = join(dir, 'candidate.jpg');
  if (await exists(original)) {
    if (await exists(rescue)) throw new Error('Recovery collision');
    // Exclusive copy protects any existing rescue; never delete the candidate.
    await copyFile(original, rescue, constants.COPYFILE_EXCL);
    if (await digest(rescue) !== await digest(original)) throw new Error('Candidate verification failed');
    // This simulation uses a unique extra name so the existing candidate stays.
    const displaced = join(dir, 'displaced.jpg');
    if (await exists(displaced)) throw new Error('Recovery collision');
    await rename(original, displaced);
  }
  await rename(hold, original);
  if (await digest(original) !== journal.baseline) throw new Error('Restore verification failed');
  return 'restored';
}
