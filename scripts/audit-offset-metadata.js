// Compare inventories of explicitly provided test copies; detailed tag names stay local.
import { execFileSync } from 'node:child_process';
import { mkdir, writeFile } from 'node:fs/promises';
import { auditMetadata } from '../src/metadata-audit.js';
const { EXIFTOOL: tool } = process.env;
const [source, first, redo, mode] = process.argv.slice(2);
if (!tool || !source || !first || !redo || !['all', 'combined', 'keep', 'unique'].includes(mode)) throw new Error('Specify ExifTool, three test copies and an audit mode');
const run = args => execFileSync(tool, ['-config', 'android-spike/app/src/main/assets/pme-exiftool.config', ...args], { stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 64 * 1024 * 1024 });
const inventory = path => JSON.parse(run(['-j', '-e', '-a', '-G1:4', '-s', '-u', '-ee', '-api', 'RequestAll=3', path]).toString())[0];
const before = inventory(source), reports = [];
for (const [stage, path] of [['first', first], ['redo', redo]]) {
  const after = inventory(path), verifiedBinary = {}, binary = {};
  for (const tag of ['MakerNotes', 'ThumbnailImage', 'PreviewImage', 'ICC_Profile']) {
    const original = run(['-b', `-${tag}`, source]), edited = run(['-b', `-${tag}`, path]);
    binary[tag] = original.length === 0 ? 'not extracted' : original.equals(edited) ? 'same' : 'changed';
    verifiedBinary[tag] = binary[tag] === 'same';
  }
  const audit = auditMetadata(before, after, { captureTime: true, gpsMode: ['all', 'combined'].includes(mode) ? 'replace' : 'keep', description: mode === 'all', verifiedBinary });
  const diagnostic = data => Object.keys(data).some(key => /^ExifTool:(?:Copy[0-9]+:)?(?:Warning|Error)$/.test(key));
  const warning = diagnostic(before) || diagnostic(after);
  reports.push({ stage, audit, binary, warning });
}
await mkdir('.tools/metadata-audit', { recursive: true });
await writeFile('.tools/metadata-audit/latest.json', JSON.stringify(reports, null, 2));
const failed = reports.some(report => report.warning || report.audit.unexpected.length || Object.values(report.binary).includes('changed'));
const unverified = reports.some(report => Object.values(report.binary).includes('not extracted'));
console.log(failed ? 'Metadata audit found changes or warnings requiring local review.' : `No unexpected readable metadata changes found${unverified ? '; some binary blocks were not extractable' : ''}.`);
if (failed) process.exitCode = 1;
