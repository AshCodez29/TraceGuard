import { request as r } from './client.js';
const j = (method, body) => ({ method, body });

// Every call below is an endpoint documented in the backend integration guide.
export const api = {
  login: (username, password) => r('/api/auth/login', j('POST', { username, password })), // -> { accessToken, user }
  logout: () => r('/api/auth/logout', j('POST')),
  projects: () => r('/api/projects'),
  createProject: (b) => r('/api/projects', j('POST', b)),
  project: (id) => r(`/api/projects/${id}`),
  updateProject: (id, b) => r(`/api/projects/${id}`, j('PATCH', b)),
  connections: (id) => r(`/api/projects/${id}/connections`),
  addConnection: (id, b) => r(`/api/projects/${id}/connections`, j('POST', b)),
  validate: (b) => r('/api/data-sources/validate', j('POST', b)),
  discover: (b) => r('/api/data-sources/discover', j('POST', b)),
  schema: (id) => r(`/api/projects/${id}/schema`),
  scans: (id) => r(`/api/projects/${id}/scans`),
  startScan: (id) => r(`/api/projects/${id}/scans`, j('POST')), // synchronous: returns the COMPLETED scan
  scan: (id) => r(`/api/scans/${id}`),
  scanIssues: (scanId) => r(`/api/scans/${scanId}/issues`),     // issues + evidence
  recommendations: (scanId, runId) => r(`/api/scans/${scanId}/recommendations${runId ? `?runId=${encodeURIComponent(runId)}` : ''}`),
  generateRecommendations: (scanId, regenerate = false) => r(`/api/scans/${scanId}/recommendations`, regenerate ? j('POST', { regenerate: true }) : { method: 'POST' }),
  users: () => r('/api/users'),
  createUser: (b) => r('/api/users', j('POST', b)),
  updateUser: (id, b) => r(`/api/users/${id}`, j('PATCH', b)),
};
