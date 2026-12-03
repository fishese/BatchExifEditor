import { execFileSync } from 'node:child_process';

// Transfer test bytes through bounded shell arguments because some Android
// builds close adb shell stdin before a binary stream has fully arrived.
// Every intermediate file is in the explicitly named test app's private data.
export function putPrivateFixture(adb, serial, pkg, name, bytes) {
  if (!/^[a-zA-Z0-9._]+$/.test(name) || !/^[a-zA-Z0-9_.]+$/.test(pkg) || !Buffer.isBuffer(bytes)) throw new Error('Invalid private test fixture');
  const encoded = bytes.toString('base64'), temporary = `files/${name}.b64`;
  const run = command => execFileSync(adb, ['-s', serial, 'shell', `run-as ${pkg} sh -c '${command}'`], { stdio: ['ignore', 'pipe', 'pipe'] });
  try {
    run(`: > ${temporary}`);
    for (let index = 0; index < encoded.length; index += 4096) run(`printf %s ${encoded.slice(index, index + 4096)} >> ${temporary}`);
    run(`base64 -d ${temporary} > files/${name}`);
  } finally { run(`rm -f ${temporary}`); }
}
