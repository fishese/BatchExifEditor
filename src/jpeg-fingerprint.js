import { createHash } from 'node:crypto';
import { open } from 'node:fs/promises';

// M0a prototype only. A matching fingerprint is a clue, never permission to edit.
export async function fingerprint(path) {
  const file = await open(path, 'r');
  const buf = Buffer.allocUnsafe(65536);
  let pos = 0, end = 0;
  async function byte() {
    if (pos === end) {
      end = (await file.read(buf, 0, buf.length, null)).bytesRead;
      pos = 0;
      if (!end) return null;
    }
    return buf[pos++];
  }
  async function required() {
    const b = await byte();
    if (b === null) throw new Error('Truncated JPEG');
    return b;
  }
  const coded = createHash('sha256');
  const trailer = createHash('sha256');
  let trailerLength = 0, frame = false, frameType = 0, scans = 0, inScan = false, restartInterval = 0, expectedRestart = 0;
  const components = new Set();
  const included = new Set([0xc0, 0xc2, 0xc4, 0xdb, 0xdd, 0xda]);
  try {
    if (await required() !== 0xff || await required() !== 0xd8) throw new Error('Missing JPEG SOI');
    while (true) {
      let marker;
      if (inScan) {
        // Buffer updates in batches; do not keep a whole image in memory.
        let bytes = [];
        const flush = () => { if (bytes.length) coded.update(Buffer.from(bytes)); bytes = []; };
        while (true) {
          const b = await required();
          if (b !== 0xff) { bytes.push(b); }
          else {
            let n = await required(), fill = 0;
            while (n === 0xff) { fill++; n = await required(); }
            if (n === 0x00 || (n >= 0xd0 && n <= 0xd7)) {
              if (n !== 0x00) {
                if (!restartInterval || n !== 0xd0 + expectedRestart) throw new Error('Invalid restart marker');
                expectedRestart = (expectedRestart + 1) % 8;
              }
              bytes.push(0xff, ...Array(fill).fill(0xff), n);
            } else {
              flush(); marker = n; inScan = false; break;
            }
          }
          if (bytes.length >= 8192) flush();
        }
      } else {
        if (await required() !== 0xff) throw new Error('Expected JPEG marker');
        do { marker = await required(); } while (marker === 0xff);
      }
      if (marker === 0xd9) {
        if (!frame || !scans) throw new Error('JPEG has no supported frame and scan');
        let b;
        const bytes = [];
        while ((b = await byte()) !== null) {
          bytes.push(b); trailerLength++;
          if (bytes.length === 8192) { trailer.update(Buffer.from(bytes)); bytes.length = 0; }
        }
        if (bytes.length) trailer.update(Buffer.from(bytes));
        return { version: 'jpeg-coded-image-v1', sha256: coded.digest('hex'), trailerLength, trailerSha256: trailer.digest('hex') };
      }
      if (marker === 0x00 || marker === 0xd8 || marker === 0x01 || (marker >= 0xd0 && marker <= 0xd7)) throw new Error('Unexpected standalone JPEG marker');
      const hi = await required(), lo = await required(), length = (hi << 8) | lo;
      if (length < 2) throw new Error('Invalid JPEG segment length');
      const payload = Buffer.alloc(length - 2);
      for (let i = 0; i < payload.length; i++) payload[i] = await required();
      if (marker === 0xc0 || marker === 0xc2) {
        if (frame || payload.length < 6 || payload[0] !== 8 || payload[1] * 256 + payload[2] === 0 || payload[3] * 256 + payload[4] === 0) throw new Error('Unsupported or invalid frame');
        const count = payload[5];
        if (count < 1 || count > 4 || payload.length !== 6 + 3 * count) throw new Error('Invalid frame components');
        for (let i = 0; i < count; i++) {
          const id = payload[6 + 3 * i], sampling = payload[7 + 3 * i], table = payload[8 + 3 * i];
          if (components.has(id) || (sampling >> 4) < 1 || (sampling >> 4) > 4 || (sampling & 15) < 1 || (sampling & 15) > 4 || table > 3) throw new Error('Invalid frame component');
          components.add(id);
        }
        frame = true; frameType = marker;
      }
      if (marker === 0xdb) {
        let i = 0;
        while (i < payload.length) {
          const table = payload[i++], precision = table >> 4, id = table & 15;
          if (precision > 1 || id > 3 || i + 64 * (precision + 1) > payload.length) throw new Error('Invalid quantization table');
          for (let n = 0; n < 64; n++) { const value = precision ? (payload[i] << 8) | payload[i + 1] : payload[i]; if (!value) throw new Error('Invalid quantization value'); i += precision + 1; }
        }
        if (!payload.length) throw new Error('Empty quantization table');
      }
      if (marker === 0xc4) {
        let i = 0;
        while (i < payload.length) {
          const table = payload[i++];
          if ((table >> 4) > 1 || (table & 15) > 3 || i + 16 > payload.length) throw new Error('Invalid Huffman table');
          let symbols = 0, available = 1;
          for (let n = 0; n < 16; n++) { const count = payload[i++]; symbols += count; available = available * 2 - count; if (available < 0) throw new Error('Oversubscribed Huffman table'); }
          if (!symbols || symbols > 256 || i + symbols > payload.length) throw new Error('Invalid Huffman symbols');
          i += symbols;
        }
        if (!payload.length) throw new Error('Empty Huffman table');
      }
      if (marker === 0xdd) {
        if (payload.length !== 2) throw new Error('Invalid restart interval');
        restartInterval = (payload[0] << 8) | payload[1];
      }
      if (marker === 0xda) {
        if (!frame || payload.length < 4) throw new Error('Invalid scan');
        const count = payload[0];
        if (count < 1 || count > 4 || payload.length !== 1 + 2 * count + 3) throw new Error('Invalid scan components');
        const used = new Set();
        for (let i = 0; i < count; i++) { const id = payload[1 + 2 * i], tables = payload[2 + 2 * i]; if (!components.has(id) || used.has(id) || (tables >> 4) > 3 || (tables & 15) > 3) throw new Error('Invalid scan component'); used.add(id); }
        const start = payload[1 + 2 * count], end = payload[2 + 2 * count], approximation = payload[3 + 2 * count], high = approximation >> 4, low = approximation & 15;
        if (frameType === 0xc0 ? start !== 0 || end !== 63 || approximation !== 0 : start > end || end > 63 || (start === 0 && end !== 0) || (start > 0 && count !== 1) || high > 13 || low > 13 || (high !== 0 && high !== low + 1)) throw new Error('Invalid scan parameters');
        scans++; inScan = true; expectedRestart = 0;
      }
      if (included.has(marker)) coded.update(Buffer.from([0xff, marker, hi, lo])).update(payload);
      else if (!((marker >= 0xe0 && marker <= 0xef) || marker === 0xfe)) throw new Error(`Unsupported JPEG marker: ${marker.toString(16)}`);
    }
  } finally { await file.close(); }
}
