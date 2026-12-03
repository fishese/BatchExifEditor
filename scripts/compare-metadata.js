// Compare ignored Android spike outputs without printing metadata values.
import { execFileSync } from 'node:child_process';
const tool = process.argv[2];
if (!tool) throw new Error('Provide ExifTool executable');
function read(path) {
  const out = execFileSync(tool, ['-a', '-G1', '-s', '-u', '-ee', '-api', 'RequestAll=3', '-json', path], { maxBuffer: 64 * 1024 * 1024, stdio: ['ignore', 'pipe', 'pipe'] });
  return JSON.parse(out.toString())[0];
}
const ignored = /^(SourceFile|ExifTool:|System:|File:|Composite:|XMP-pme:)/;
const expected = new Set(['ExifIFD:DateTimeOriginal', 'XMP-x:XMPToolkit']);
for (let i = 0; i < 3; i++) {
  const a = read(`.tools/android-fidelity/${i}-input.jpg`);
  for (const stage of ['first', 'redo']) {
    const b = read(`.tools/android-fidelity/${i}-${stage}.jpg`);
    const changes = [...new Set([...Object.keys(a), ...Object.keys(b)])].filter(k => !ignored.test(k) && !expected.has(k) && JSON.stringify(a[k]) !== JSON.stringify(b[k])).sort();
    console.log(JSON.stringify({ sample: i + 1, stage, removed: changes.filter(k => !(k in b)), added: changes.filter(k => !(k in a)), changed: changes.filter(k => k in a && k in b) }));
  }
}
