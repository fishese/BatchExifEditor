import { test } from 'node:test';
import { readFile } from 'node:fs/promises';
import { strict as assert } from 'node:assert';

test('Android spike and app thumbnail decoders stay in sync', async () => {
  const app = await readFile('android/app/src/main/java/cc/fishese/photometadataeditor/ThumbnailDecoder.java', 'utf8');
  const spike = await readFile('android-spike/app/src/main/java/cc/fishese/pme/spike/ThumbnailDecoder.java', 'utf8');
  assert.equal(app.replace('package cc.fishese.photometadataeditor;', 'package cc.fishese.pme.spike;'), spike);
});
