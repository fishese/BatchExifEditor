// Parse raw `adb shell am instrument -w -r` output for one named JUnit test.
export function passedInstrumentationTest(output, className, methodName) {
  let testClass, testMethod;
  let started = false, passed = false, ended = false, summary = false;
  for (const line of output.split(/\r?\n/)) {
    if (line.startsWith('INSTRUMENTATION_STATUS: class=')) testClass = line.slice('INSTRUMENTATION_STATUS: class='.length);
    if (line.startsWith('INSTRUMENTATION_STATUS: test=')) testMethod = line.slice('INSTRUMENTATION_STATUS: test='.length);
    if (line.startsWith('INSTRUMENTATION_STATUS_CODE: ')) {
      if (ended) return false;
      const code = line.slice('INSTRUMENTATION_STATUS_CODE: '.length);
      // The harness also sends unlabelled status-0 bundles containing fixture data.
      if (code === '0' && testClass === undefined && testMethod === undefined) continue;
      if (testClass !== className || testMethod !== methodName) return false;
      if (code === '1' && !started) started = true;
      else if (code === '0' && started && !passed) passed = true;
      else return false;
      testClass = testMethod = undefined;
    }
    if (line.startsWith('INSTRUMENTATION_FAILED:') || line.startsWith('INSTRUMENTATION_ABORTED:')) return false;
    if (line.startsWith('INSTRUMENTATION_CODE: ')) {
      if (ended || line !== 'INSTRUMENTATION_CODE: -1') return false;
      ended = true;
    }
    if (line === 'OK (1 test)') summary = true;
  }
  return passed && summary && ended && testClass === undefined && testMethod === undefined;
}

export function instrumentationFailureDetails(output) {
  const code = output.match(/^INSTRUMENTATION_STATUS_CODE: (-[1-4])\r?$/m)?.[1];
  const exception = output.match(/^INSTRUMENTATION_STATUS: stack=((?:[\w$]+\.)*[\w$]*(?:Exception|Error))(?=[:\r\n]|$)/m)?.[1];
  const frame = output.match(/^\s+at (cc\.fishese\.photometadataeditor\.[\w$]+\.[\w$]+)\([\w$]+\.java:(\d{1,5})\)\r?$/m);
  const details = [code && `status ${code}`, exception, frame && `at ${frame[1]}:${frame[2]}`].filter(Boolean);
  return details.join(', ');
}
