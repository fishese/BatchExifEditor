import { planRenames } from './rename-plan.js';

// Illustrative only: a folder scan does not verify baselines, source identity,
// pair recoverability or concurrent collisions. These names cannot authorize work.
export function estimateRenames(items, occupiedNames) {
  const eligible = items.filter(item => item.session).map(({ photo, corrected }) => ({
    id: photo.uri,
    name: photo.name,
    correctedTime: corrected,
    baselineVerified: Boolean(corrected), // Assumption for an estimate only.
    companionState: photo.companion === 'none found' ? 'none' : photo.companion === 'ORF candidate' ? 'verified' : 'ambiguous',
    companionName: photo.companionName || null,
    pairRecoveryCapable: true, // Assumption for an estimate only.
  }));
  return Object.fromEntries(planRenames(eligible, occupiedNames).map(result => [result.id, result]));
}
