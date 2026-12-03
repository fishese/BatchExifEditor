// Read-only release evidence. No CDP, run-as, instrumentation, input, or cleanup.
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdir, writeFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

export const releasePackage = 'cc.fishese.photometadataeditor';
export function fixturePath(id) {
  if (!/^[a-f0-9]{32}$/.test(id || '')) throw new Error('Expected a unique 32-hex synthetic fixture ID');
  return `/storage/emulated/0/testexif/pme-release-exif-${id}.jpg`;
}

export function createReleaseProbe({ adb, serial, run = execFileSync }) {
  if (!adb || !/^emulator-[0-9]+$/.test(serial || '')) throw new Error('An explicit emulator serial is required; phones are forbidden');
  const call = args => run(adb, ['-s', serial, ...args], {
    stdio: ['ignore', 'pipe', 'pipe'], timeout: 30000, maxBuffer: 8 * 1024 * 1024,
  });
  function guard() {
    if (String(call(['get-state'])).trim() !== 'device') throw new Error('Emulator is not ready');
    if (String(call(['emu', 'avd', 'name'])).replaceAll('\r', '').trim() !== 'pme-exif-qa\nOK') throw new Error('Dedicated pme-exif-qa AVD required');
    if (String(call(['shell', 'getprop', 'ro.kernel.qemu'])).trim() !== '1') throw new Error('Android is not an emulator');
    const installed = String(call(['shell', 'dumpsys', 'package', releasePackage]));
    const flags = [...installed.matchAll(/^\s*(?:flags|pkgFlags)=\[([^\]]*)\]/gm)];
    if (!installed.includes(`Package [${releasePackage}]`) || !flags.length
        || flags.some(match => /\bDEBUGGABLE\b/.test(match[1]))) throw new Error('Non-debuggable installed release package required');
    return installed;
  }
  return {
    guard,
    readFixture(id) { const path = fixturePath(id); guard(); return Buffer.from(call(['exec-out', 'cat', path])); },
    dumpUi() { guard(); return String(call(['exec-out', 'uiautomator', 'dump', '/dev/tty'])); },
  };
}

export async function main(args = process.argv.slice(2), env = process.env) {
  const [phase, id] = args;
  if (args.length !== 2 || !['baseline', 'prepared', 'applied', 'restored'].includes(phase)) throw new Error('Usage: node scripts/android-release-exif-probe.js baseline|prepared|applied|restored <32-hex-id>');
  fixturePath(id);
  const probe = createReleaseProbe({ adb: env.ANDROID_ADB, serial: env.ANDROID_SERIAL });
  const folder = resolve('.tools', 'release-exif-smoke', id);
  await mkdir(folder, { recursive: true });
  const stamp = `${phase}-${Date.now()}`;
  // Preserve each successful artifact even if a later command/check fails.
  await writeFile(resolve(folder, `${stamp}-package.txt`), probe.guard(), { flag: 'wx' });
  const bytes = probe.readFixture(id);
  await writeFile(resolve(folder, `${stamp}.jpg`), bytes, { flag: 'wx' });
  const evidence = { phase, id, serial: env.ANDROID_SERIAL, avd: 'pme-exif-qa', path: fixturePath(id),
    size: bytes.length, sha256: createHash('sha256').update(bytes).digest('hex'), timestamp: new Date().toISOString() };
  await writeFile(resolve(folder, `${stamp}.json`), JSON.stringify(evidence, null, 2), { flag: 'wx' });
  const xml = probe.dumpUi();
  await writeFile(resolve(folder, `${stamp}-ui.txt`), xml, { flag: 'wx' });
  if (!xml.includes('<hierarchy')) throw new Error(`UI hierarchy unavailable; evidence retained in ${folder}`);
  console.log(JSON.stringify(evidence, null, 2));
}
if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  main().catch(error => { console.error(error.message); process.exitCode = 1; });
}
