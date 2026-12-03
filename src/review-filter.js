// Filters only the already-frozen review snapshot; it never changes the plan.
export function filterReviewFiles(files, filter) {
  switch (filter) {
    case 'all': return files;
    case 'assigned': return files.filter(file => file.status !== 'unassigned');
    case 'unassigned': return files.filter(file => file.status === 'unassigned');
    case 'missing-time': return files.filter(file => !file.currentTime);
    case 'existing-gps': return files.filter(file => file.currentGps !== null);
    case 'raw-companion': return files.filter(file => file.companion === 'ORF candidate' || file.companion === 'ambiguous ORF');
    case 'rename-collision': return files.filter(file => file.renameCollisionCount > 0);
    case 'exif-description': return files.filter(file => file.exifDescriptionState === 'reported');
    case 'xmp-description': return files.filter(file => file.xmpDescriptionState === 'reported' || file.xmpDescriptionState === 'no default text');
    default: throw new Error('Unknown review filter');
  }
}
