import { planRenames } from './rename-plan.js';

export function estimateRenames(items, occupiedNames, options = {}) {
  const eligible = items.filter(item => item.session).map(({ photo, session, corrected }) => ({
    id: photo.uri,
    name: photo.name,
    correctedTime: corrected,
    site: session?.site || '',
    baselineVerified: Boolean(corrected),
    companionState: photo.companion === 'none found' ? 'none' : photo.companion === 'ORF candidate' ? 'verified' : 'ambiguous',
    companionName: photo.companionName || null,
    pairRecoveryCapable: true,
  }));
  return Object.fromEntries(planRenames(eligible, occupiedNames, options).map(result => [result.id, result]));
}
