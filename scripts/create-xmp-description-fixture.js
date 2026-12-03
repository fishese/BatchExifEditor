// Creates a tiny synthetic JPEG fixture for read-only XMP preview tests.
import { readFile, writeFile } from 'node:fs/promises';
const source = await readFile('test/fixtures/synthetic-baseline.jpg');
if (source[0] !== 0xff || source[1] !== 0xd8) throw new Error('Invalid synthetic JPEG');
const packet = Buffer.from('http://ns.adobe.com/xap/1.0/\0<x:xmpmeta xmlns:x="adobe:ns:meta/" xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#" xmlns:dc="http://purl.org/dc/elements/1.1/"><rdf:RDF><rdf:Description><dc:description><rdf:Alt><rdf:li xml:lang="x-default">海龜 &amp; 珊瑚</rdf:li><rdf:li xml:lang="fr">corail</rdf:li></rdf:Alt></dc:description></rdf:Description></rdf:RDF></x:xmpmeta>', 'utf8');
const header = Buffer.alloc(4); header[0] = 0xff; header[1] = 0xe1; header.writeUInt16BE(packet.length + 2, 2);
await writeFile('.tools/synthetic-xmp-description.jpg', Buffer.concat([source.subarray(0, 2), header, packet, source.subarray(2)]));
