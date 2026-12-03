import assert from 'node:assert/strict';
import test from 'node:test';
import { instrumentationFailureDetails, passedInstrumentationTest } from '../scripts/android-instrumentation-result.js';

const className = 'example.FixtureTest';
const method = 'verify';
const passed = output => passedInstrumentationTest(output, className, method);
const report = (code, name = method) => `INSTRUMENTATION_STATUS: class=${className}\nINSTRUMENTATION_STATUS: test=${name}\nINSTRUMENTATION_STATUS_CODE: ${code}\n`;
const fixture = 'INSTRUMENTATION_STATUS: fixtureMediaId=42\nINSTRUMENTATION_STATUS_CODE: 0\n';
const summary = 'INSTRUMENTATION_RESULT: stream=\n\nOK (1 test)\n\nINSTRUMENTATION_CODE: -1\n';

test('a named test has to start and complete successfully, with fixture data allowed in between', () => {
  assert.equal(passed((report(1) + fixture + report(0) + summary).replaceAll('\n', '\r\n')), true);
  assert.equal(passed(report(1) + fixture + summary), false);
  assert.equal(passed(report(0) + summary), false);
  assert.equal(passed(report(1) + report(0, 'otherMethod') + summary), false);
  assert.equal(passed(report(1) + report(0) + report(0) + summary), false);
});

test('an OK summary cannot override a skipped test, assumption violation or failure', () => {
  for (const code of [-1, -2, -3, -4]) {
    assert.equal(passed(report(1) + report(code) + summary), false);
  }
});

test('missing or unsuccessful instrumentation completion is rejected', () => {
  const successfulTest = report(1) + report(0);
  assert.equal(passed(successfulTest), false);
  assert.equal(passed(successfulTest + summary.replace('CODE: -1', 'CODE: 0')), false);
  assert.equal(passed(successfulTest + 'INSTRUMENTATION_FAILED: process crashed\n' + summary), false);
});

test('failure diagnostics omit exception messages and unrelated provider output', () => {
  const output = 'INSTRUMENTATION_STATUS: stack=java.lang.IllegalArgumentException: content://provider/private/photo.jpg\r\n'
    + '\tat cc.fishese.photometadataeditor.PhoneFixtureTest.create(PhoneFixtureTest.java:164)\r\n'
    + 'INSTRUMENTATION_STATUS_CODE: -2\r\n';
  assert.equal(instrumentationFailureDetails(output), 'status -2, java.lang.IllegalArgumentException, at cc.fishese.photometadataeditor.PhoneFixtureTest.create:164');
  assert.equal(instrumentationFailureDetails('arbitrary raw output'), '');
});
