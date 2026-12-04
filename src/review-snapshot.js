import { wallTimeNanoseconds } from './time-and-assignment.js';

function freeze(value) {
  if (value && typeof value === 'object') { for (const child of Object.values(value)) freeze(child); Object.freeze(value); }
  return value;
}

// Incomplete and strictly non-executable: no file may be applied from this.
export function createReviewSnapshot(items, gpsMode, options = {}) {
  if (!['replace', 'keep'].includes(gpsMode)) throw new Error('Unsupported GPS policy');
  const estimatedTimes = new Map();
  const timeKeys = items.map(({ session, corrected }) => {
    if (!session || !corrected) return null;
    let key;
    try { key = wallTimeNanoseconds(corrected); } catch { return null; }
    estimatedTimes.set(key, (estimatedTimes.get(key) || 0) + 1);
    return key;
  });
  const files = items.map(({ photo, session, corrected, clockOverride, baseline, assignment, zoneResolution, siteZone, zoneConfirmed, chosenInstant, renameEstimate }, index) => {
    const gps = session?.gps;
    const valid = gps && Number.isFinite(gps.latitude) && Number.isFinite(gps.longitude) && Math.abs(gps.latitude) <= 90 && Math.abs(gps.longitude) <= 180;
    const candidates = Array.isArray(zoneResolution?.candidates) ? zoneResolution.candidates : [];
    const assigned = Boolean(session);
    const renameRequested = assigned && options.renameEnabled;
    const renameCollisionCount = renameRequested ? renameEstimate?.collisionCount ?? 0 : 0;
    let rename = 'keep';
    if (renameRequested) {
      if (!renameEstimate || renameEstimate.status === 'skip') {
        rename = `unavailable: ${renameEstimate?.reason || 'missing time or source information'}`;
      } else if (renameEstimate.status === 'unchanged') {
        rename = 'keep (current names match the estimate)';
      } else {
        rename = `${renameEstimate.jpeg}${renameEstimate.raw ? ` + ${renameEstimate.raw}` : ''} (estimate)`;
      }
    }
    const selected = !assigned || !(zoneConfirmed ?? options.zoneConfirmed) || !corrected ? null : zoneResolution?.status === 'unique' && candidates.length === 1 ? candidates[0] : zoneResolution?.status === 'ambiguous' ? candidates.find(candidate => String(candidate.epochMillis) === String(chosenInstant)) : null;
    const offset = selected && Number.isInteger(selected.offsetMinutes) && Math.abs(selected.offsetMinutes) <= 840 ? selected.offsetMinutes : null;
    const offsetText = offset === null ? null : `${offset < 0 ? '-' : '+'}${String(Math.floor(Math.abs(offset) / 60)).padStart(2, '0')}:${String(Math.abs(offset) % 60).padStart(2, '0')}`;
    let mtime = 'keep';
    if (options.mtimeEnabled && assigned) {
      mtime = 'requires confirmed, unambiguous time';
      try { if (offset !== null && Number.isSafeInteger(selected.epochMillis)) mtime = new Date(selected.epochMillis).toISOString(); } catch {}
    }
    return {
      source: { uri: photo.uri, name: photo.name, size: photo.size, modified: photo.modified },
      currentTime: photo.captureTime ?? null,
      digitizedTime: photo.digitizedTime ?? null,
      metadataModifiedTime: photo.modifiedTime ?? null,
      cameraMake: photo.cameraMake ?? null,
      cameraModel: photo.cameraModel ?? null,
      imageWidth: Number.isSafeInteger(photo.imageWidth) && photo.imageWidth > 0 ? photo.imageWidth : null,
      imageHeight: Number.isSafeInteger(photo.imageHeight) && photo.imageHeight > 0 ? photo.imageHeight : null,
      currentSubseconds: photo.subseconds ?? null,
      currentOffset: photo.exifOffset ?? null,
      siteZone: assigned && siteZone ? siteZone : null,
      siteZoneConfirmed: assigned && Boolean(zoneConfirmed ?? options.zoneConfirmed),
      zoneStatus: assigned && siteZone ? (zoneResolution?.status ?? 'unresolved') : null,
      zoneCandidates: assigned ? candidates.map(c => ({ epochMillis: c.epochMillis, offsetMinutes: c.offsetMinutes })) : [],
      proposedOffset: offsetText,
      offsetAction: assigned ? (offsetText === null ? 'unresolved' : 'estimate') : 'keep',
      missingExifCaptureTime: !photo.captureTime && photo.provenance !== 'detected',
      estimatedTime: corrected ?? null,
      originalTime: baseline ?? null,
      baselineSource: baseline ? 'user-confirmed for review' : 'unverified',
      reportedBaseline: photo.embeddedBaseline ?? null,
      reportedSubseconds: photo.embeddedSubseconds ?? null,
      reportedOriginalOffset: photo.embeddedOriginalOffset ?? null,
      reportedOriginalFileName: photo.embeddedOriginalFileName ?? null,
      reportedInitialJobId: photo.embeddedInitialJobId ?? null,
      reportedLastAppliedJobId: photo.embeddedLastAppliedJobId ?? null,
      reportedLastAppliedZone: photo.embeddedLastAppliedZone ?? null,
      reportedLastAppliedOffset: photo.embeddedLastAppliedOffset ?? null,
      provenance: photo.provenance ?? 'unchecked',
      assignment: assignment || null,
      currentGps: photo.gps ? { latitude: photo.gps.latitude, longitude: photo.gps.longitude } : null,
      proposedGps: gpsMode === 'replace' && valid ? { latitude: gps.latitude, longitude: gps.longitude } : photo.gps ? { latitude: photo.gps.latitude, longitude: photo.gps.longitude } : null,
      gpsAction: gpsMode === 'replace' && valid ? 'replace' : 'keep',
      exifDescription: typeof photo.exifDescription === 'string' ? photo.exifDescription : null,
      exifDescriptionState: ['reported', 'not found', 'unreadable'].includes(photo.exifDescriptionState) ? photo.exifDescriptionState : 'not checked',
      xmpDescription: typeof photo.xmpDescription === 'string' ? photo.xmpDescription : null,
      xmpDescriptionState: ['reported', 'not found', 'no default text', 'needs review', 'unreadable'].includes(photo.xmpDescriptionState) ? photo.xmpDescriptionState : 'not checked',
      xmpDescriptionAlternatives: Number.isSafeInteger(photo.xmpDescriptionAlternatives) && photo.xmpDescriptionAlternatives >= 0 ? photo.xmpDescriptionAlternatives : 0,
      proposedDescription: session?.description ?? null,
      companion: photo.companion,
      companionName: photo.companionName ?? null,
      rename,
      renameCollisionCount,
      mtime,
      status: assigned ? 'needs review' : 'unassigned',
      warnings: assigned ? [
        ...(!options.allowMissingExif ? [
          'Photo provenance and original baseline are unverified',
          'Duplicate metadata and write fidelity are unverified',
        ] : []),
        ...(clockOverride ? [clockOverride.seconds === null ? 'Check the batch and session camera clock errors before preparing this photo' :
          `Session camera clock error: ${clockOverride.seconds} s${clockOverride.seconds !== clockOverride.batchSeconds ? ` (batch: ${clockOverride.batchSeconds} s)` : ''}`] : []),
        ...(photo.gpsWarning ? [photo.gpsWarning] : []),
        ...(session.gpsWarning && !valid ? [session.gpsWarning] : []),
        ...(gpsMode === 'replace' && !valid && !session.gpsWarning ? ['Assigned session has no usable coordinates'] : []),
        ...(options.renameEnabled ? ['Filename estimates assume source identity and pair recovery; both require verification'] : []),
        ...(photo.captureTime && photo.digitizedTime && photo.captureTime !== photo.digitizedTime ? ['EXIF digitized time differs from capture time; review its meaning before any edit'] : []),
        ...(photo.exifDescription && session.description ? ['An EXIF description exists; reconcile description fields before any edit'] : []),
        ...(['reported', 'no default text', 'needs review', 'unreadable'].includes(photo.xmpDescriptionState) && session.description ? ['XMP descriptions require reconciliation before any edit'] : []),
        ...(estimatedTimes.get(timeKeys[index]) > 1 ? ['Multiple assigned photos have this estimated capture time; filenames must remain unique'] : []),
        ...(!options.allowMissingExif && photo.exifOffset && offsetText === null ? ['Existing EXIF offset requires an explicit preserve, clear, or skip decision'] : []),
      ] : ['Unassigned photo: no changes planned', ...(photo.gpsWarning ? [photo.gpsWarning] : [])],
    };
  });
  const sizeSummary = (list, bytesForSize) => {
    let total = 0n, unknownSizes = 0;
    for (const file of list) {
      const bytes = bytesForSize(file.source.size);
      if (bytes === null) unknownSizes++;
      else total += bytes;
    }
    return { knownBytes: total > BigInt(Number.MAX_SAFE_INTEGER) ? null : Number(total), unknownSizes };
  };
  const knownSize = size => Number.isSafeInteger(size) && size >= 0 ? BigInt(size) : null;
  const assigned = files.filter(file => file.status !== 'unassigned');
  const size = sizeSummary(files, knownSize), backup = sizeSummary(assigned, knownSize);
  // Sum the per-photo allowance from PrivateDraftWorkflow.requiredBytes.
  const draftSpace = sizeSummary(assigned, size =>
    Number.isSafeInteger(size) && size > 0 ? 3n * BigInt(size) + 2n * 1024n * 1024n : null);
  return freeze({ version: 1, kind: 'non-executable-review', createdAt: new Date().toISOString(), gpsMode, ...size, backup, draftSpace, files });
}
