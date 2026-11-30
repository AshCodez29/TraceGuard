import React from 'react';
import { recommendationStatusMessage } from '../pages/presentation.js';

export function RecommendationRunStatus({ run }) {
  const message = recommendationStatusMessage(run);
  if (!message) return null;
  return React.createElement('p', { className: run.status === 'FAILED' ? 'err' : 'banner', role: 'status' }, message);
}
