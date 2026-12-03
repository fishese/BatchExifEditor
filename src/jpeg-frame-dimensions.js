// Read-only JPEG SOF dimensions for independent sample-copy audits.
export function jpegFrameDimensions(bytes) {
  if (!(bytes instanceof Uint8Array) || bytes.length < 4 || bytes[0] !== 0xff || bytes[1] !== 0xd8) throw new Error('Not a JPEG');
  let offset = 2, result = null;
  const read = () => { if (offset >= bytes.length) throw new Error('Truncated JPEG'); return bytes[offset++]; };
  while (true) {
    if (read() !== 0xff) throw new Error('Unsupported JPEG header');
    let marker; do { marker = read(); } while (marker === 0xff);
    if (marker === 0xda) { if (!result) throw new Error('Missing JPEG frame'); return result; }
    if (marker === 0 || marker === 0xd8 || marker === 0xd9 || marker >= 0xd0 && marker <= 0xd7 || marker === 1) throw new Error('Unsupported JPEG marker');
    const length = (read() << 8) | read(); if (length < 2 || offset + length - 2 > bytes.length) throw new Error('Invalid JPEG segment');
    const end = offset + length - 2;
    if (marker >= 0xc0 && marker <= 0xcf && ![0xc4, 0xc8, 0xcc].includes(marker)) {
      if (result || end - offset < 6) throw new Error('Ambiguous JPEG frame');
      const height = (bytes[offset + 1] << 8) | bytes[offset + 2], width = (bytes[offset + 3] << 8) | bytes[offset + 4], components = bytes[offset + 5];
      if (!width || !height || !components || end - offset !== 6 + 3 * components) throw new Error('Invalid JPEG frame dimensions');
      result = { width, height };
    }
    offset = end;
  }
}
