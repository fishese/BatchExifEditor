import { test } from 'node:test';
import { readFile } from 'node:fs/promises';
import { strict as assert } from 'node:assert';

test('Android spike and app XMP layout guards stay in sync', async () => {
  const app = await readFile('android/app/src/main/java/cc/fishese/photometadataeditor/XmpLayoutGuard.java', 'utf8');
  const spike = await readFile('android-spike/app/src/main/java/cc/fishese/pme/spike/XmpLayoutGuard.java', 'utf8');
  assert.equal(app.replace('package cc.fishese.photometadataeditor;', 'package cc.fishese.pme.spike;'), spike);
});
