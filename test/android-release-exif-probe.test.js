import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createReleaseProbe, fixturePath, releasePackage } from '../scripts/android-release-exif-probe.js';

const id = 'a'.repeat(32);
function harness(overrides = {}) {
  const commands = [];
  const responses = {
    'get-state': 'device\n', 'emu avd name': 'pme-exif-qa\r\nOK\r\n',
    'shell getprop ro.kernel.qemu': '1\n',
    [`shell dumpsys package ${releasePackage}`]: `Package [${releasePackage}] (abc):\n    flags=[ HAS_CODE ALLOW_BACKUP ]\n`,
    [`exec-out cat ${fixturePath(id)}`]: Buffer.from([255, 216, 255, 217]),
    'exec-out uiautomator dump /dev/tty': '<hierarchy/>', ...overrides,
  };
  const probe = createReleaseProbe({ adb: 'adb', serial: 'emulator-5558', run: (adb, args) => {
    assert.equal(adb, 'adb'); assert.deepEqual(args.slice(0, 2), ['-s', 'emulator-5558']);
    const command = args.slice(2).join(' '); commands.push(command);
    assert.ok(command in responses, `Unexpected command: ${command}`); return responses[command];
  } });
  return { probe, commands };
}
test('release probe refuses phone serials before running anything', () => {
  for (const serial of [undefined, 'R58phone', 'emulator-5558;id']) assert.throws(() => createReleaseProbe({ adb: 'adb', serial }), /emulator serial/);
});
test('fixture paths cannot escape the unique synthetic testexif name', () => {
  assert.equal(fixturePath(id), `/storage/emulated/0/testexif/pme-release-exif-${id}.jpg`);
  for (const bad of ['', '../photo', id.toUpperCase(), `${id}.jpg`]) assert.throws(() => fixturePath(bad));
});
test('every read repeats the dedicated AVD and non-debuggable package checks', () => {
  const { probe, commands } = harness();
  assert.deepEqual(probe.readFixture(id), Buffer.from([255, 216, 255, 217]));
  assert.equal(probe.dumpUi(), '<hierarchy/>');
  assert.equal(commands.filter(command => command === 'get-state').length, 2);
  assert.ok(commands.every(command => !/run-as|input|instrument|push|pull|rm|am /.test(command)));
});
test('identity or package mismatch prevents fixture and UI access', () => {
  for (const override of [
    { 'get-state': 'offline' }, { 'emu avd name': 'another-avd\nOK' },
    { 'shell getprop ro.kernel.qemu': '0' },
    { [`shell dumpsys package ${releasePackage}`]: `Package [${releasePackage}] (abc):\n flags=[ DEBUGGABLE HAS_CODE ]` },
    { [`shell dumpsys package ${releasePackage}`]: 'Unable to find package' },
    { [`shell dumpsys package ${releasePackage}`]: `Package [${releasePackage}] (abc):` },
  ]) {
    const { probe, commands } = harness(override);
    assert.throws(() => probe.readFixture(id));
    assert.ok(!commands.some(command => command.startsWith('exec-out')));
  }
});
