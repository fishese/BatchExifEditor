const mediaDocument = /^content:\/\/com\.android\.providers\.media\.documents\/document\/image(?:%3[aA]|:)(\d+)$/;
const externalDocument = /^content:\/\/com\.android\.externalstorage\.documents\/document\/([^/?#]+)$/;
const externalTree = /^content:\/\/com\.android\.externalstorage\.documents\/tree\/([^/?#]+)(?:\/document\/([^/?#]+))?$/;

function decodeDocumentId(encoded) {
  try { return decodeURIComponent(encoded); }
  catch { return null; }
}

export function isPhoneFixtureTree(uri, fixtureName) {
  if (typeof uri !== 'string') return false;
  const match = externalTree.exec(uri);
  if (!match || decodeDocumentId(match[1]) !== 'primary:testexif') return false;
  if (fixtureName === undefined) return match[2] === undefined;
  return /^pme-phone-process-[a-f0-9]{32}\.jpg$/.test(fixtureName)
    && decodeDocumentId(match[2]) === `primary:testexif/${fixtureName}`;
}

export function isFixturePickerUri(uri, fixtureNames, phoneFolder, fixtureMediaIds = []) {
  if (typeof uri !== 'string') return false;
  const mediaId = mediaDocument.exec(uri)?.[1];
  if (mediaId) return phoneFolder !== 'testexif' || fixtureMediaIds.includes(mediaId);
  if (phoneFolder !== 'testexif') return false;
  const encodedId = externalDocument.exec(uri)?.[1];
  if (!encodedId) return false;
  const id = decodeDocumentId(encodedId);
  return fixtureNames.some(name => /^pme-phone-process-[a-f0-9]{32}\.jpg$/.test(name) && id === `primary:testexif/${name}`);
}

export function orderedPhoneFixtureUris(uris, fixtureNames, fixtureMediaIds) {
  if (!Array.isArray(uris) || uris.length !== fixtureNames.length || new Set(uris).size !== uris.length) return null;
  const ordered = fixtureNames.map((name, index) => {
    const matching = uris.filter(uri => isFixturePickerUri(uri, [name], 'testexif', [fixtureMediaIds[index]]));
    return matching.length === 1 ? matching[0] : null;
  });
  return ordered.every(Boolean) && new Set(ordered).size === uris.length ? ordered : null;
}
