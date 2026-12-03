// Read-only comparison of ExifTool metadata inventories from test copies.
// This is an audit aid, not a complete metadata validator or write permission.
const ignored = /^(SourceFile$|ExifTool:|System:|File:|Composite:)/;
const capture = new Set(['ExifIFD:DateTimeOriginal', 'ExifIFD:CreateDate', 'ExifIFD:OffsetTimeOriginal', 'ExifIFD:OffsetTimeDigitized']);
const coordinates = new Set(['GPS:GPSLatitude', 'GPS:GPSLatitudeRef', 'GPS:GPSLongitude', 'GPS:GPSLongitudeRef']);
const baseline = new Set(['XMP-pme:ProvenanceVersion', 'XMP-pme:OriginalCaptureTime', 'XMP-pme:OriginalCaptureTimeStatus', 'XMP-pme:OriginalFileName', 'XMP-pme:InitialJobId', 'XMP-pme:OriginalOffsetTime', 'XMP-pme:OriginalOffsetTimeStatus', 'XMP-pme:OriginalSubseconds', 'XMP-pme:OriginalSubsecondsStatus']);
const latest = new Set(['XMP-pme:LastAppliedJobId', 'XMP-pme:LastAppliedZone', 'XMP-pme:LastAppliedOffsetTime', 'XMP-pme:LastAppliedCaptureTime']);
const pointers = new Map([['IFD1:ThumbnailOffset', 'ThumbnailImage'], ['Olympus:PreviewImageStart', 'PreviewImage']]);

export function auditMetadata(before, after, options = {}) {
  if (!before || !after || typeof before !== 'object' || typeof after !== 'object') throw new TypeError('Metadata inventories are required');
  const result = { planned: [], relocated: [], unexpected: [] };
  const hasPriorProvenance = Object.keys(before).some(key => key.startsWith('XMP-pme:'));
  const keys = [...new Set([...Object.keys(before), ...Object.keys(after)])].sort();
  for (const key of keys) {
    if (ignored.test(key) || JSON.stringify(before[key]) === JSON.stringify(after[key])) continue;
    const had = Object.hasOwn(before, key), has = Object.hasOwn(after, key);
    const change = had ? has ? 'changed' : 'removed' : 'added';
    const frameDimension = key === 'IFD0:ImageWidth' ? options.addedFrameDimensions?.width : key === 'IFD0:ImageHeight' ? options.addedFrameDimensions?.height : null;
    const allowedCapture = capture.has(key) && (had || key === 'ExifIFD:OffsetTimeOriginal' && Object.hasOwn(before, 'ExifIFD:DateTimeOriginal') || key === 'ExifIFD:OffsetTimeDigitized' && Object.hasOwn(before, 'ExifIFD:CreateDate'));
    if (!had && has && Number.isSafeInteger(frameDimension) && frameDimension > 0 && after[key] === frameDimension) result.planned.push({ key, change });
    else if (has && options.captureTime === true && allowedCapture) result.planned.push({ key, change });
    else if (has && options.gpsMode === 'replace' && coordinates.has(key)) result.planned.push({ key, change });
    else if (!had && has && options.gpsMode === 'replace' && key === 'GPS:GPSVersionID') result.planned.push({ key, change });
    else if (has && options.description === true && key === 'XMP-dc:Description') result.planned.push({ key, change });
    else if (!had && has && !hasPriorProvenance && baseline.has(key)) result.planned.push({ key, change });
    else if (has && latest.has(key)) result.planned.push({ key, change });
    else if (has && (key === 'XMP-x:XMPToolkit' && !had || key === 'XMP-xmpMM:PreservedFileName' && (!had || before[key] === ''))) result.planned.push({ key, change });
    else if (had && has && pointers.has(key) && options.verifiedBinary?.[pointers.get(key)] === true && Number.isSafeInteger(before[key]) && before[key] >= 0 && Number.isSafeInteger(after[key]) && after[key] >= 0) result.relocated.push({ key, change });
    else result.unexpected.push({ key, change });
  }
  return result;
}
