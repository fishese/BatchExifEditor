import { sessionKey } from './session-identity.js';
import { lockChangedSessionClockSources, restoreSessionClockOverrides } from './session-clock.js';
import { lockRescannedSources, restoreMoves } from './resume-batch.js';

export const WORKSPACES_KEY = 'pme.workspaces.v1';
const MAX_WORKSPACES = 25;

function cloneJson(value, fallback) {
  try { return structuredClone(value); }
  catch {
    try { return JSON.parse(JSON.stringify(value)); }
    catch { return fallback; }
  }
}

function sanitizeBatch(batch) {
  if (!batch || typeof batch !== 'object' || Array.isArray(batch)) return null;
  const folderUri = typeof batch.folderUri === 'string' && batch.folderUri.startsWith('content://') ? batch.folderUri : '';
  const photoUris = Array.isArray(batch.photoUris)
    ? batch.photoUris.filter(uri => typeof uri === 'string' && uri.startsWith('content://'))
    : [];
  const sources = Array.isArray(batch.sources)
    ? batch.sources.filter(s => s && typeof s.uri === 'string').map(s => ({
      uri: s.uri,
      size: Number.isSafeInteger(s.size) ? s.size : -1,
      modified: Number.isSafeInteger(s.modified) ? s.modified : -1,
    }))
    : [];
  const moves = batch.moves && typeof batch.moves === 'object' && !Array.isArray(batch.moves)
    ? Object.fromEntries(Object.entries(batch.moves).filter(([uri, val]) => typeof uri === 'string' && typeof val === 'string'))
    : {};
  const sessionClockOverrides = batch.sessionClockOverrides && typeof batch.sessionClockOverrides === 'object' && !Array.isArray(batch.sessionClockOverrides)
    ? cloneJson(batch.sessionClockOverrides, {})
    : {};
  return {
    ...(folderUri ? { folderUri } : {}),
    ...(photoUris.length ? { photoUris } : {}),
    folder: typeof batch.folder === 'string' ? batch.folder : '',
    selectionMode: batch.selectionMode === 'files' ? 'files' : 'folder',
    sources,
    moves,
    needsRescan: Array.isArray(batch.needsRescan) ? batch.needsRescan.filter(uri => typeof uri === 'string') : [],
    offset: typeof batch.offset === 'string' ? batch.offset : '0',
    sessionClockOverrides,
    anchorClock: batch.anchorClock ? cloneJson(batch.anchorClock, null) : null,
    datePairing: batch.datePairing ? cloneJson(batch.datePairing, null) : null,
    gpsMode: ['replace', 'keep'].includes(batch.gpsMode) ? batch.gpsMode : 'replace',
    renameEnabled: batch.renameEnabled === true,
    mtimeEnabled: batch.mtimeEnabled === true,
    matchingMode: ['sequence', 'clock'].includes(batch.matchingMode) ? batch.matchingMode : 'sequence',
    timeAlignMode: ['dive-start', 'clock-offset'].includes(batch.timeAlignMode) ? batch.timeAlignMode : 'dive-start',
    batchGap: typeof batch.batchGap === 'string' ? batch.batchGap : '',
  };
}

export function readWorkspaces(storage) {
  try {
    const raw = JSON.parse(storage.getItem(WORKSPACES_KEY) || '[]');
    if (!Array.isArray(raw)) return [];
    return raw.filter(item => item && typeof item.id === 'string' && item.id && typeof item.name === 'string' && Array.isArray(item.sessions)).map(item => ({
      id: item.id,
      name: item.name,
      savedAt: typeof item.savedAt === 'string' ? item.savedAt : '',
      sessions: cloneJson(item.sessions, []),
      siteZone: typeof item.siteZone === 'string' ? item.siteZone : '',
      zoneSuggestions: item.zoneSuggestions && typeof item.zoneSuggestions === 'object' && !Array.isArray(item.zoneSuggestions) ? cloneJson(item.zoneSuggestions, {}) : {},
      batch: sanitizeBatch(item.batch),
    }));
  } catch {
    return [];
  }
}

export function writeWorkspaces(storage, workspaces) {
  const encoded = JSON.stringify(workspaces);
  storage.setItem(WORKSPACES_KEY, encoded);
  if (storage.getItem(WORKSPACES_KEY) !== encoded) throw new Error('Could not verify saved session sets.');
}

export function defaultWorkspaceName({ sessions = [], folder = '', index = 1 }) {
  const firstSite = sessions.find(s => typeof s?.site === 'string' && s.site.trim())?.site.trim();
  const base = firstSite
    ? (sessions.length > 1 ? `${firstSite} +${sessions.length - 1}` : firstSite)
    : (folder && folder !== 'Selected photos' ? folder.replace(/^primary:/i, '') : `Session set ${index}`);
  return base.slice(0, 80);
}

export function upsertWorkspace(workspaces, snapshot, options = {}) {
  const existingIndex = options.id ? workspaces.findIndex(item => item.id === options.id) : -1;
  const id = existingIndex >= 0 ? options.id : (options.newId || crypto.randomUUID());
  const trimmed = typeof options.name === 'string' ? options.name.trim() : '';
  const name = (trimmed || (existingIndex >= 0 ? workspaces[existingIndex].name : defaultWorkspaceName({
    sessions: snapshot.sessions,
    folder: snapshot.batch?.folder,
    index: workspaces.length + 1,
  }))).slice(0, 80);
  const entry = {
    id,
    name,
    savedAt: options.savedAt || new Date().toISOString(),
    sessions: cloneJson(snapshot.sessions || [], []),
    siteZone: typeof snapshot.siteZone === 'string' ? snapshot.siteZone : '',
    zoneSuggestions: cloneJson(snapshot.zoneSuggestions || {}, {}),
    batch: sanitizeBatch(snapshot.batch),
  };
  if (existingIndex >= 0) {
    const next = [...workspaces];
    next[existingIndex] = entry;
    return { workspaces: next, saved: entry };
  }
  if (workspaces.length >= MAX_WORKSPACES) {
    throw new Error(`Remove an older saved set before saving more than ${MAX_WORKSPACES}.`);
  }
  return { workspaces: [entry, ...workspaces], saved: entry };
}

export function removeWorkspace(workspaces, id) {
  return workspaces.filter(item => item.id !== id);
}

export function workspaceProtectedPhotoUris(workspaces, excludeId = null) {
  const protectedUris = new Set();
  for (const item of workspaces || []) {
    if (item.id === excludeId) continue;
    for (const uri of item.batch?.photoUris || []) {
      if (typeof uri === 'string' && uri.startsWith('content://')) protectedUris.add(uri);
    }
  }
  return protectedUris;
}

export function workspaceProtectedFolderUris(workspaces, excludeId = null) {
  const protectedUris = new Set();
  for (const item of workspaces || []) {
    if (item.id === excludeId) continue;
    const uri = item.batch?.folderUri;
    if (typeof uri === 'string' && uri.startsWith('content://')) protectedUris.add(uri);
  }
  return protectedUris;
}

// Reconcile saved manual assignments and session clock overrides against
// currently loaded photos without bypassing source-hint or rescan locks.
export function applyWorkspaceToLoadedPhotos(workspace, currentPhotos, lockedUris = new Set()) {
  const sessions = workspace.sessions || [];
  const batch = workspace.batch;
  if (!batch || !currentPhotos.length) {
    return { moves: {}, overrides: restoreSessionClockOverrides(batch?.sessionClockOverrides, sessions), dropped: 0 };
  }
  const locked = new Set([...lockedUris, ...(batch.needsRescan || [])]);
  const overrides = restoreSessionClockOverrides(batch.sessionClockOverrides, sessions);
  lockChangedSessionClockSources(batch, currentPhotos, overrides, locked);
  const validSessions = new Set(sessions.map(sessionKey));
  const restored = lockRescannedSources(restoreMoves(batch, currentPhotos, validSessions), currentPhotos, locked);
  return { moves: restored.moves, overrides, dropped: restored.dropped };
}
