import { correctCameraTime } from './time-and-assignment.js';

// Pure preview only. A caller must independently verify baselines, companions,
// source identity and recovery capabilities before any future write is allowed.
export function planRenames(files, occupiedNames) {
  const occupied = new Set(occupiedNames.map(name => name.toLocaleLowerCase('en-US')));
  const counts = new Map();
  for (const name of occupiedNames) { const key = name.toLocaleLowerCase('en-US'); counts.set(key, (counts.get(key) || 0) + 1); }
  if (new Set(files.map(file => file.id)).size !== files.length) throw new Error('Duplicate source identity');
  for (const file of files) {
    occupied.add(file.name.toLocaleLowerCase('en-US'));
    if (file.companionName) occupied.add(file.companionName.toLocaleLowerCase('en-US'));
  }
  const result = new Map();
  // SAF enumeration and the device's locale must not influence suffixes.
  const compare = (a, b) => a < b ? -1 : a > b ? 1 : 0;
  const ordered = [...files].sort((a, b) => compare(a.correctedTime || '9999', b.correctedTime || '9999') || compare(a.name, b.name) || compare(a.id, b.id));
  for (const file of ordered) {
    let collisionCount = 0;
    const block = reason => result.set(file.id, { status: 'skip', jpeg: null, raw: null, reason, collisionCount });
    const match = /^(\d{4})-(\d\d)-(\d\d)T(\d\d):(\d\d):(\d\d)(?:\.\d+)?$/.exec(file.correctedTime || '');
    let validTime = false;
    try { validTime = Boolean(match) && correctCameraTime(file.correctedTime, 0) === file.correctedTime; } catch {}
    if (!file.baselineVerified || !validTime) { block('Original capture baseline is unverified or missing'); continue; }
    if (!['none', 'verified'].includes(file.companionState)) { block('RAW pairing is ambiguous or unverified'); continue; }
    if (file.companionState === 'verified' && (!file.companionName || !file.pairRecoveryCapable)) { block('RAW pair cannot be recovered safely'); continue; }
    if (file.companionState === 'none' && file.companionName) { block('RAW pairing is inconsistent'); continue; }
    const extension = /\.(jpe?g)$/i.exec(file.name)?.[0];
    const rawExtension = file.companionState === 'verified' ? /\.(orf)$/i.exec(file.companionName)?.[0] : null;
    if (!extension || (file.companionState === 'verified' && !rawExtension)) { block('Unsupported extension'); continue; }
    if (rawExtension && file.name.slice(0, -extension.length).toLocaleLowerCase('en-US') !== file.companionName.slice(0, -rawExtension.length).toLocaleLowerCase('en-US')) { block('RAW companion stem does not match'); continue; }
    const prefix = `IMG_${match[1]}${match[2]}${match[3]}_${match[4]}${match[5]}${match[6]}`;
    const own = new Set([file.name, file.companionName].filter(Boolean).map(name => name.toLocaleLowerCase('en-US')));
    let target = null;
    for (let sequence = 1; sequence <= 9999; sequence++) {
      const stem = `${prefix}_${String(sequence).padStart(3, '0')}`;
      const jpeg = stem + extension, raw = rawExtension ? stem + rawExtension : null;
      // Avoid accidentally creating or ambiguously sharing a JPEG/ORF stem.
      const lower = stem.toLocaleLowerCase('en-US');
      if (!['.jpg', '.jpeg', '.orf'].some(suffix => occupied.has(lower + suffix) && (!own.has(lower + suffix) || (counts.get(lower + suffix) || 0) > 1))) {
        const unchanged = own.has(jpeg.toLocaleLowerCase('en-US')) && (!raw || own.has(raw.toLocaleLowerCase('en-US')));
        target = { status: unchanged ? 'unchanged' : 'planned', jpeg: unchanged ? file.name : jpeg, raw: unchanged && raw ? file.companionName : raw, reason: null, collisionCount }; break;
      }
      collisionCount++;
    }
    if (!target) { block('No collision-free name available'); continue; }
    occupied.add(target.jpeg.toLocaleLowerCase('en-US'));
    if (target.raw) occupied.add(target.raw.toLocaleLowerCase('en-US'));
    result.set(file.id, target);
  }
  return files.map(file => ({ id: file.id, ...result.get(file.id) }));
}
