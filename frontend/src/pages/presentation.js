export function parseEvidenceSample(sample) {
  let value = sample;
  try { if (typeof sample === 'string') value = JSON.parse(sample); }
  catch { return { raw: String(sample ?? '') }; }
  if (value == null || typeof value !== 'object') return { value };
  if (Array.isArray(value)) return value;
  const { _traceguard, ...safe } = value;
  return safe;
}

// Project list responses omit assignment access_level. Only expose writes where the UI can
// establish permission from the contract; the backend remains authoritative for every request.
export function canWriteProject(user, project) {
  if (!user || !project) return false;
  return user.role === 'ADMIN' || (user.role === 'DEVELOPER' && project.owner_username === user.username);
}

export function recommendationAction(status) {
  if (!status || status === 'NOT_GENERATED') return 'generate';
  if (status === 'IN_PROGRESS' || status === 'NO_FINDINGS') return null;
  return 'regenerate';
}

export function recommendationFailure(error) {
  if (error?.status === 429) return 'AI recommendation capacity is currently full. Try again shortly.';
  if (error?.code === 'RATE_LIMITED') return 'Google temporarily rate-limited this request. No automatic retry was made; try again later.';
  if (error?.status === 504) return 'Recommendation generation reached its time limit. Any saved partial results remain available.';
  if (error?.status === 502) return 'The recommendation provider could not complete this request. Any saved partial results remain available.';
  if (error?.status === 403) return 'You do not have permission to access recommendations for this scan.';
  if (error?.status === 404) return 'This scan or recommendation run was not found.';
  return error?.message || 'Recommendation request failed.';
}

export function recommendationStatusMessage(run) {
  if (!run) return '';
  if (run.errorCode === 'STALE_RUN_RECOVERED') return 'A previous interrupted run was recovered. Saved results are preserved.';
  if (run.status === 'PARTIAL') return `Partial results: ${run.completedFindings} of ${run.totalFindings} findings have recommendations.`;
  if (run.status === 'FAILED') return `Generation failed${run.errorCode ? ` (${run.errorCode})` : ''}. You can retry with a new run.`;
  if (run.status === 'IN_PROGRESS') return 'A recommendation run is still in progress. Refresh to check its status.';
  if (run.status === 'NO_FINDINGS') return 'This scan has no findings to recommend against.';
  return '';
}
