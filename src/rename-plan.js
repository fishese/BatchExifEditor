import { correctCameraTime } from './time-and-assignment.js';

export const RENAME_PRESETS = Object.freeze([
  Object.freeze({
    id: 'timestamp_seq',
    label: 'IMG_YYYYMMDD_HHMMSS_001',
    template: 'IMG_{YYYY}{MM}{DD}_{HH}{mm}{ss}_{seq3}',
  }),
  Object.freeze({
    id: 'timestamp_orig',
    label: 'YYYYMMDD_HHMMSS_OriginalName',
    template: '{YYYY}{MM}{DD}_{HH}{mm}{ss}_{orig}',
  }),
]);

export const DEFAULT_RENAME_TEMPLATE = RENAME_PRESETS[0].template;
export const RENAME_TOKENS = Object.freeze([
  '{YYYY}', '{MM}', '{DD}', '{HH}', '{mm}', '{ss}', '{orig}', '{site}', '{seq3}', '{seq}',
]);

const TOKEN_SET = new Set(RENAME_TOKENS);
const FORBIDDEN_CHARS = /[\\/:*?"<>|\u0000-\u001f\u007f]/;
const MAX_FILENAME_LENGTH = 200;

export function sanitizeFilenameSegment(value, maxLength = 80) {
  if (typeof value !== 'string') return '';
  const cleaned = value
    .replace(/[\\/:*?"<>|\u0000-\u001f\u007f]+/g, '_')
    .replace(/\s+/g, ' ')
    .replace(/\.{2,}/g, '.')
    .trim()
    .replace(/^[.\s_]+|[.\s]+$/g, '');
  return cleaned.length > maxLength ? cleaned.slice(0, maxLength).replace(/[.\s]+$/g, '') : cleaned;
}

export function validateRenameTemplate(raw) {
  if (typeof raw !== 'string') return { valid: false, reason: 'Filename template must be text' };
  const template = raw.trim();
  if (!template) return { valid: false, reason: 'Enter a filename template' };
  if (template.length > 120) return { valid: false, reason: 'Filename template is too long (max 120 characters)' };
  if (FORBIDDEN_CHARS.test(template)) return { valid: false, reason: 'Template contains invalid filename characters (/ \\ : * ? " < > |)' };
  if (template.includes('..')) return { valid: false, reason: 'Template cannot contain ".."' };
  if (template.startsWith('.') || template.endsWith('.')) return { valid: false, reason: 'Template cannot start or end with a dot' };

  let index = 0;
  let hasSequence = false;
  while (index < template.length) {
    const ch = template[index];
    if (ch === '}') return { valid: false, reason: 'Template has an unmatched "}"' };
    if (ch === '{') {
      const end = template.indexOf('}', index + 1);
      if (end < 0) return { valid: false, reason: 'Template has an unclosed "{"' };
      const token = template.slice(index, end + 1);
      if (!TOKEN_SET.has(token)) return { valid: false, reason: `Unknown template token ${token}` };
      if (token === '{seq3}' || token === '{seq}') hasSequence = true;
      index = end + 1;
    } else {
      index++;
    }
  }
  return { valid: true, template, hasSequence };
}

function renderStem(template, values, sequence, hasSequence) {
  const seq3 = String(sequence).padStart(3, '0');
  const seq = String(sequence);
  let stem = template.replace(/\{[A-Za-z0-9]+\}/g, token => {
    switch (token) {
      case '{YYYY}': return values.YYYY;
      case '{MM}': return values.MM;
      case '{DD}': return values.DD;
      case '{HH}': return values.HH;
      case '{mm}': return values.mm;
      case '{ss}': return values.ss;
      case '{orig}': return values.orig;
      case '{site}': return values.site;
      case '{seq3}': return seq3;
      case '{seq}': return seq;
      default: return '';
    }
  });
  if (!hasSequence && sequence > 0) stem = `${stem}_${seq3}`;
  stem = stem.replace(/[\\/:*?"<>|\u0000-\u001f\u007f]+/g, '_').replace(/\.{2,}/g, '.').trim().replace(/^\.+|\.+$/g, '');
  return stem;
}

// Pure planner used for both previews and verified folder-mode rename preparation.
// A caller must independently verify baselines, companions, and live folder entries
// before executing any file rename.
export function planRenames(files, occupiedNames, options = {}) {
  const occupied = new Set(occupiedNames.map(name => name.toLocaleLowerCase('en-US')));
  const counts = new Map();
  for (const name of occupiedNames) { const key = name.toLocaleLowerCase('en-US'); counts.set(key, (counts.get(key) || 0) + 1); }
  if (new Set(files.map(file => file.id)).size !== files.length) throw new Error('Duplicate source identity');
  for (const file of files) {
    occupied.add(file.name.toLocaleLowerCase('en-US'));
    if (file.companionName) occupied.add(file.companionName.toLocaleLowerCase('en-US'));
  }
  const templateCheck = validateRenameTemplate(options?.template ?? DEFAULT_RENAME_TEMPLATE);
  const result = new Map();
  // SAF enumeration and the device's locale must not influence suffixes.
  const compare = (a, b) => a < b ? -1 : a > b ? 1 : 0;
  const ordered = [...files].sort((a, b) => compare(a.correctedTime || '9999', b.correctedTime || '9999') || compare(a.name, b.name) || compare(a.id, b.id));
  for (const file of ordered) {
    let collisionCount = 0;
    const block = reason => result.set(file.id, { status: 'skip', jpeg: null, raw: null, reason, collisionCount });
    if (!templateCheck.valid) { block(templateCheck.reason); continue; }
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
    const origStemRaw = file.name.slice(0, -extension.length);
    if (rawExtension && origStemRaw.toLocaleLowerCase('en-US') !== file.companionName.slice(0, -rawExtension.length).toLocaleLowerCase('en-US')) { block('RAW companion stem does not match'); continue; }

    const values = {
      YYYY: match[1],
      MM: match[2],
      DD: match[3],
      HH: match[4],
      mm: match[5],
      ss: match[6],
      orig: sanitizeFilenameSegment(origStemRaw, 100) || 'photo',
      site: sanitizeFilenameSegment(file.site || '', 60) || 'Dive',
    };
    const own = new Set([file.name, file.companionName].filter(Boolean).map(name => name.toLocaleLowerCase('en-US')));
    const maxExtLen = Math.max(extension.length, rawExtension ? rawExtension.length : 0);
    const startSeq = templateCheck.hasSequence ? 1 : 0;
    let target = null;
    for (let sequence = startSeq; sequence <= 9999; sequence++) {
      const stem = renderStem(templateCheck.template, values, sequence, templateCheck.hasSequence);
      if (!stem || stem.length + maxExtLen > MAX_FILENAME_LENGTH || FORBIDDEN_CHARS.test(stem) || stem.includes('..')) {
        block(!stem ? 'Template produced an empty filename' : 'Generated filename is too long or invalid');
        break;
      }
      const jpeg = stem + extension, raw = rawExtension ? stem + rawExtension : null;
      // Avoid accidentally creating or ambiguously sharing a JPEG/ORF stem.
      const lower = stem.toLocaleLowerCase('en-US');
      if (!['.jpg', '.jpeg', '.orf'].some(suffix => occupied.has(lower + suffix) && (!own.has(lower + suffix) || (counts.get(lower + suffix) || 0) > 1))) {
        const unchanged = own.has(jpeg.toLocaleLowerCase('en-US')) && (!raw || own.has(raw.toLocaleLowerCase('en-US')));
        target = { status: unchanged ? 'unchanged' : 'planned', jpeg: unchanged ? file.name : jpeg, raw: unchanged && raw ? file.companionName : raw, reason: null, collisionCount };
        break;
      }
      collisionCount++;
    }
    if (!result.has(file.id)) {
      if (!target) { block('No collision-free name available'); continue; }
      occupied.add(target.jpeg.toLocaleLowerCase('en-US'));
      if (target.raw) occupied.add(target.raw.toLocaleLowerCase('en-US'));
      result.set(file.id, target);
    }
  }
  return files.map(file => ({ id: file.id, ...result.get(file.id) }));
}
