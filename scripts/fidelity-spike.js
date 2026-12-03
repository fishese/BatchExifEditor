// Read explicit JPEGs only. All modifications are made to disposable copies.
import { copyFile, mkdtemp, rm } from 'node:fs/promises';
import { basename, resolve, join } from 'node:path';
import { spawnSync } from 'node:child_process';
import { fingerprint } from '../src/jpeg-fingerprint.js';

const [tool, ...sources] = process.argv.slice(2);
if (!tool || !sources.length) {
  console.error('Usage: node scripts/fidelity-spike.js EXIFTOOL JPEG [JPEG ...]');
  process.exit(2);
}
const exe = resolve(tool);
const run = (args) => {
  const result = spawnSync(exe, args, { maxBuffer: 64 * 1024 * 1024 });
  if (result.error || result.status !== 0) throw new Error(`ExifTool failed: ${result.error?.message ?? result.stderr.toString()}`);
  return result.stdout;
};
// These binary extractions do not prove that every metadata tag is preserved.
const tags = ['MakerNotes', 'ThumbnailImage', 'PreviewImage', 'ICC_Profile'];
const totals = { tested: 0, passed: 0, failed: 0, warnings: 0, errors: [] };
const scratch = await mkdtemp(resolve('.tools/fidelity-'));
try {
  for (const source of sources) {
    totals.tested++;
    const copy = join(scratch, `${totals.tested}-${basename(source)}`);
    try {
      await copyFile(resolve(source), copy);
      const before = await fingerprint(copy);
      const binaryBefore = tags.map(tag => run(['-b', `-${tag}`, copy]));
      const edit = spawnSync(exe, ['-overwrite_original', '-XMP-dc:Description=PME fidelity spike', copy], { encoding: 'utf8' });
      if (edit.error || edit.status !== 0) throw new Error('ExifTool could not edit the test copy');
      // Perl may print locale warnings that are unrelated to JPEG metadata.
      if (/^Warning\s*:/im.test(edit.stderr)) totals.warnings++;
      const after = await fingerprint(copy);
      const binaryAfter = tags.map(tag => run(['-b', `-${tag}`, copy]));
      const changed = [];
      if (before.sha256 !== after.sha256) changed.push('coded-image digest');
      if (before.trailerLength !== after.trailerLength || before.trailerSha256 !== after.trailerSha256) changed.push('trailer');
      for (let i = 0; i < tags.length; i++) if (!binaryBefore[i].equals(binaryAfter[i])) changed.push(tags[i]);
      if (changed.length) throw new Error(`Changed: ${changed.join(', ')}`);
      totals.passed++;
    } catch (error) {
      totals.failed++;
      // Do not print sample names or metadata values in the summary.
      totals.errors.push(error.message.replaceAll(resolve(source), '[sample]'));
    }
  }
} finally { await rm(scratch, { recursive: true, force: true }); }
console.log(JSON.stringify(totals, null, 2));
if (totals.failed) process.exitCode = 1;
