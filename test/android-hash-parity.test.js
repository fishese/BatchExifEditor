import { test } from 'node:test';
import { readFile } from 'node:fs/promises';
import assert from 'node:assert/strict';

test('Android spike and app fingerprint parsers stay in sync', async () => {
  const a = await readFile(new URL('../android-spike/app/src/main/java/cc/fishese/pme/spike/JpegFingerprint.java', import.meta.url), 'utf8');
  const b = await readFile(new URL('../android/app/src/main/java/cc/fishese/photometadataeditor/JpegFingerprint.java', import.meta.url), 'utf8');
  assert.equal(a.replaceAll('\r\n', '\n').replace('package cc.fishese.pme.spike;', ''), b.replaceAll('\r\n', '\n').replace('package cc.fishese.photometadataeditor;', ''));
});

test('Android spike and app provenance readers stay in sync', async () => {
  const a = await readFile(new URL('../android-spike/app/src/main/java/cc/fishese/pme/spike/ProvenanceReader.java', import.meta.url), 'utf8');
  const b = await readFile(new URL('../android/app/src/main/java/cc/fishese/photometadataeditor/ProvenanceReader.java', import.meta.url), 'utf8');
  assert.equal(a.replaceAll('\r\n', '\n').replace('package cc.fishese.pme.spike;', ''), b.replaceAll('\r\n', '\n').replace('package cc.fishese.photometadataeditor;', ''));
});

test('Android spike and app timezone resolvers stay in sync', async () => {
  const a = await readFile(new URL('../android-spike/app/src/main/java/cc/fishese/pme/spike/TimeZoneResolver.java', import.meta.url), 'utf8');
  const b = await readFile(new URL('../android/app/src/main/java/cc/fishese/photometadataeditor/TimeZoneResolver.java', import.meta.url), 'utf8');
  assert.equal(a.replaceAll('\r\n', '\n').replace('package cc.fishese.pme.spike;', ''), b.replaceAll('\r\n', '\n').replace('package cc.fishese.photometadataeditor;', ''));
});
