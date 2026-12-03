import { execFileSync } from 'node:child_process';
import { mkdir, writeFile } from 'node:fs/promises';
import { fingerprint } from '../src/jpeg-fingerprint.js';
import { randomUUID } from 'node:crypto';
const { ANDROID_ADB: adb, ANDROID_SERIAL: serial, EXIFTOOL: exiftool } = process.env;
const args = process.argv.slice(2);
const expectedArg = args.find(value => value.startsWith('--expect-rejection='));
const expectedRejection = expectedArg?.slice('--expect-rejection='.length) || '';
const requireIccTrailer = args.includes('--require-icc-trailer');
const stageArg = args.find(value => value.startsWith('--rejection-stage='));
const rejectionStage = stageArg?.slice('--rejection-stage='.length) || 'perl-first.jpg';
if (!['perl-first.jpg', 'gps-replace.jpg'].includes(rejectionStage)) throw new Error('Invalid rejection stage');
const samples = args.filter(value => value !== '--require-icc-trailer' && !value.startsWith('--expect-rejection=') && !value.startsWith('--rejection-stage='));
if (!adb || !serial || !exiftool || !samples.length) throw new Error('Missing test configuration');
const run = args => execFileSync(adb, ['-s', serial, ...args], { maxBuffer: 100_000_000, stdio: ['ignore', 'pipe', 'pipe'] });
const tool = args => execFileSync(exiftool, args, { maxBuffer: 100_000_000, stdio: ['ignore', 'pipe', 'pipe'] });
const pkg = 'cc.fishese.pme.spike', dir = '.tools/perl-fidelity';
await mkdir(dir, { recursive: true });
const results = [];
for (let i = 0; i < samples.length; i++) {
  try {
    run(['push', samples[i], '/data/local/tmp/pme-perl-input.jpg']);
    try { run(['shell', 'run-as', pkg, 'cp', '/data/local/tmp/pme-perl-input.jpg', 'files/input.jpg']); }
    finally { run(['shell', 'rm', '-f', '/data/local/tmp/pme-perl-input.jpg']); }
    run(['shell', 'am', 'force-stop', pkg]);
    run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
    const token = randomUUID();
    run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--ez', 'perl', 'true', '--es', 'testToken', token]);
    let status = '';
    for (let j = 0; j < 150; j++) {
      await new Promise(resolve => setTimeout(resolve, 200));
      const value = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']).toString();
      if (value.startsWith(`${token}:`)) { status = value.slice(token.length + 1); break; }
    }
    if (!status.startsWith('perlExit=0')) {
      if (expectedRejection && status.includes(expectedRejection)) {
        const original = run(['exec-out', 'run-as', pkg, 'cat', 'files/input.jpg']);
        const staged = run(['exec-out', 'run-as', pkg, 'cat', `files/${rejectionStage}`]);
        results.push({ status: 'expected rejection', unchanged: original[0] === 255 && original.equals(staged) });
      } else results.push({ status: status || 'timeout' });
      continue;
    }
    for (const name of ['input', 'perl-output', 'gps-replace']) {
      const bytes = run(['exec-out', 'run-as', pkg, 'cat', `files/${name}.jpg`]);
      if (bytes[0] !== 255 || bytes[1] !== 216) throw new Error('Invalid JPEG from emulator');
      await writeFile(`${dir}/${i}-${name}.jpg`, bytes);
    }
    const a = `${dir}/${i}-input.jpg`, b = `${dir}/${i}-perl-output.jpg`;
    const gpsFile = `${dir}/${i}-gps-replace.jpg`;
    const [before, after, gpsAfter] = await Promise.all([fingerprint(a), fingerprint(b), fingerprint(gpsFile)]);
    const binary = {}, gpsBinary = {};
    for (const tag of ['MakerNotes', 'ThumbnailImage', 'PreviewImage', 'ICC_Profile']) {
      const x = tool(['-b', `-${tag}`, a]), y = tool(['-b', `-${tag}`, b]);
      const z = tool(['-b', `-${tag}`, gpsFile]);
      binary[tag] = x.length === 0 ? 'not extracted' : x.equals(y) ? 'same' : 'changed';
      gpsBinary[tag] = x.length === 0 ? 'not extracted' : x.equals(z) ? 'same' : 'changed';
    }
    const xmp = JSON.parse(tool(['-j', '-XMP-dc:Description', b]).toString())[0];
    const gps = JSON.parse(tool(['-j', '-n', '-GPSLatitude', '-GPSLongitude', '-GPSLatitudeRef', '-GPSLongitudeRef', gpsFile]).toString())[0];
    const readXmp = path => JSON.parse(tool(['-j', '-G1', '-s', '-a', '-XMP:all', path]).toString())[0];
    const priorXmp = readXmp(a), afterXmp = readXmp(b), gpsXmp = readXmp(gpsFile);
    const modificationDate = path => JSON.parse(tool(['-j', '-G1', '-s', '-IFD0:ModifyDate', path]).toString())[0]['IFD0:ModifyDate'];
    const preservedModifiedDate = modificationDate(a) === modificationDate(b);
    const modificationOffset = path => JSON.parse(tool(['-j', '-G1', '-s', '-ExifIFD:OffsetTime', path]).toString())[0]['ExifIFD:OffsetTime'];
    const preservedModifiedOffset = modificationOffset(a) === modificationOffset(b);
    const direction = path => JSON.parse(tool(['-j', '-G1', '-s', '-n', '-GPS:GPSImgDirection', '-GPS:GPSImgDirectionRef', path]).toString())[0];
    const priorDirection = direction(a), gpsDirection = direction(gpsFile);
    const preservedDirection = ['GPS:GPSImgDirection', 'GPS:GPSImgDirectionRef'].every(key => priorDirection[key] === gpsDirection[key]);
    const changedUnrelatedXmp = Object.keys(priorXmp).filter(key => key.startsWith('XMP-') && key !== 'XMP-dc:Description' && JSON.stringify(priorXmp[key]) !== JSON.stringify(afterXmp[key]));
    const gpsXmpChanges = Object.keys(priorXmp).filter(key => key.startsWith('XMP-') && JSON.stringify(priorXmp[key]) !== JSON.stringify(gpsXmp[key]));
    const elapsedMs = Number(/elapsedMs=(\d+)/.exec(status)?.[1]);
    results.push({ status: 'completed', elapsedMs: Number.isFinite(elapsedMs) ? elapsedMs : null, noOp: status.includes('noOp=true'), redo: status.includes('redo=true'), gpsKeep: status.includes('gpsKeep=true'), gpsReplace: status.includes('gpsReplace=true') && gps.GPSLatitude === 0 && gps.GPSLongitude === 114 && gps.GPSLatitudeRef === 'N' && gps.GPSLongitudeRef === 'E', gpsImagePreserved: before.sha256 === gpsAfter.sha256, gpsTrailerPreserved: before.trailerLength === gpsAfter.trailerLength && before.trailerSha256 === gpsAfter.trailerSha256, imagePreserved: before.sha256 === after.sha256, trailerPresent: before.trailerLength > 0, trailerPreserved: before.trailerLength === after.trailerLength && before.trailerSha256 === after.trailerSha256, preservedModifiedDate, preservedModifiedOffset, preservedDirection, cjkReadback: xmp.Description === '珊瑚テスト', changedUnrelatedXmp, gpsXmpChanges, binary, gpsBinary });
  } catch (error) { results.push({ status: 'test failed', error: error.message.split('\n')[0] }); }
}
await writeFile(`${dir}/results.json`, JSON.stringify(results, null, 2));
console.log(JSON.stringify(results, null, 2));
if (results.some(r => expectedRejection ? r.status !== 'expected rejection' || !r.unchanged : r.status !== 'completed' || !r.noOp || !r.redo || !r.gpsKeep || !r.gpsReplace || !r.gpsImagePreserved || !r.gpsTrailerPreserved || !r.imagePreserved || !r.trailerPreserved || (requireIccTrailer && (!r.trailerPresent || r.binary.ICC_Profile !== 'same' || r.gpsBinary.ICC_Profile !== 'same')) || !r.preservedModifiedDate || !r.preservedModifiedOffset || !r.preservedDirection || !r.cjkReadback || r.changedUnrelatedXmp.length || r.gpsXmpChanges.length || Object.values(r.binary).includes('changed') || Object.values(r.gpsBinary).includes('changed'))) process.exitCode = 1;
