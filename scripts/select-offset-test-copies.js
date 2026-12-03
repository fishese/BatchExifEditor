// Selects evenly spaced eligible copies only from the explicitly supplied sample folder.
import { readFile, lstat, copyFile, mkdir } from 'node:fs/promises';
import { relative, isAbsolute, resolve, sep, join } from 'node:path';
import { correctCameraTime } from '../src/time-and-assignment.js';
import { resolveWallTime } from '../src/timezone.js';
const inventory = JSON.parse(await readFile('.tools/sample-inventory.json', 'utf8'));
const root = resolve('test/tgsamples');
if ((await lstat(root)).isSymbolicLink()) throw new Error('Sample folder must not be a link');
const allowedGps = new Set(['GPS:GPSVersionID', 'GPS:GPSLatitude', 'GPS:GPSLatitudeRef', 'GPS:GPSLongitude', 'GPS:GPSLongitudeRef', 'GPS:GPSImgDirection', 'GPS:GPSImgDirectionRef']);
const candidates = [];
for (const item of inventory) {
  const time = item['ExifIFD:DateTimeOriginal'];
  if (item['ExifTool:Warning'] || typeof time !== 'string' || item['ExifIFD:CreateDate'] !== time || item['ExifIFD:OffsetTimeOriginal'] !== item['ExifIFD:OffsetTimeDigitized'] || (item['ExifIFD:SubSecTimeDigitized'] !== undefined && String(item['ExifIFD:SubSecTimeDigitized']) !== String(item['ExifIFD:SubSecTimeOriginal'])) || Object.keys(item).some(key => key.startsWith('GPS:') && !allowedGps.has(key))) continue;
  const wall = time.slice(0, 10).replaceAll(':', '-') + 'T' + time.slice(11);
  try { if (![3600, 14400].every(seconds => resolveWallTime(correctCameraTime(wall, seconds), 'America/Los_Angeles').status === 'unique')) continue; } catch { continue; }
  const source = resolve(item.SourceFile), within = relative(root, source);
  if (!within || within === '..' || within.startsWith(`..${sep}`) || isAbsolute(within)) throw new Error('Inventory source is outside the supplied sample folder');
  let current = root;
  for (const part of within.split(sep)) { current = join(current, part); if ((await lstat(current)).isSymbolicLink()) throw new Error('Sample path contains a link'); }
  candidates.push(source);
}
if (candidates.length < 5) throw new Error('Fewer than five eligible samples');
const target = '.tools/offset-candidates';
await mkdir(target, { recursive: true });
for (let index = 0; index < 5; index++) await copyFile(candidates[Math.floor(index * (candidates.length - 1) / 4)], join(target, `sample-${index + 1}.jpg`));
console.log('Prepared five local test copies.');
