import { test } from 'node:test';
import assert from 'node:assert/strict';
import { jpegFrameDimensions } from '../src/jpeg-frame-dimensions.js';

const frame = (width, height) => [0xff, 0xc0, 0, 11, 8, height >> 8, height & 255, width >> 8, width & 255, 1, 1, 0x11, 0];
test('reads encoded JPEG frame dimensions independently of metadata', () => {
  assert.deepEqual(jpegFrameDimensions(Uint8Array.from([0xff, 0xd8, ...frame(4000, 3000), 0xff, 0xda])), { width: 4000, height: 3000 });
});
test('rejects missing, ambiguous, invalid and truncated frames', () => {
  for (const bytes of [[0xff, 0xd8, 0xff, 0xda], [0xff, 0xd8, ...frame(0, 3000), 0xff, 0xda], [0xff, 0xd8, ...frame(1, 2), ...frame(1, 2), 0xff, 0xda], [0xff, 0xd8, 0xff, 0xc0, 0, 11, 8]]) assert.throws(() => jpegFrameDimensions(Uint8Array.from(bytes)));
});
