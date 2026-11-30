import React from 'react';
import { parseEvidenceSample } from '../pages/presentation.js';

export function EvidenceSamples({ samples = [] }) {
  if (!samples.length) return React.createElement('div', { className: 'sub' }, 'No evidence samples returned.');
  return React.createElement('div', { className: 'evidence-list' }, samples.map((sample, index) => React.createElement(
    'pre', { className: 'pre', key: sample.sample_id ?? index },
    JSON.stringify(parseEvidenceSample(sample.sample_json), null, 1),
  )));
}
