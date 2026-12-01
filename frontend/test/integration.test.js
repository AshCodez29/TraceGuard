import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { test } from 'node:test';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { api } from '../src/api/index.js';
import { TOKEN_KEY } from '../src/api/client.js';
import { canWriteProject, parseEvidenceSample, recommendationAction, recommendationFailure, recommendationStatusMessage } from '../src/pages/presentation.js';
import { EvidenceSamples } from '../src/components/EvidenceSamples.js';
import { RecommendationRunStatus } from '../src/components/RecommendationRunStatus.js';
import viteConfig from '../vite.config.js';

const memory = new Map();
globalThis.sessionStorage = {
  getItem: (key) => memory.get(key) ?? null,
  setItem: (key, value) => memory.set(key, String(value)),
  removeItem: (key) => memory.delete(key),
};

test('Vite forwards API requests to the backend without removing the /api prefix', () => {
  const proxy = viteConfig.server.proxy['/api'];
  assert.equal(proxy.target, 'http://localhost:8080');
  assert.equal(proxy.rewrite, undefined);
});

test('API login is public; protected scan calls use bearer JWT and the synchronous POST contract', async (t) => {
  const calls = [];
  const originalFetch = globalThis.fetch;
  t.after(() => { globalThis.fetch = originalFetch; });
  globalThis.fetch = async (url, options) => {
    calls.push({ url, options });
    return new Response(JSON.stringify({ scan_id: 91, status: 'COMPLETED', issues_found: 2 }), { status: 201, headers: { 'Content-Type': 'application/json' } });
  };

  await api.login('reader', 'password');
  assert.equal(calls[0].url, '/api/auth/login');
  assert.equal(calls[0].options.headers.Authorization, undefined);
  assert.deepEqual(JSON.parse(calls[0].options.body), { username: 'reader', password: 'password' });

  sessionStorage.setItem(TOKEN_KEY, 'jwt-test-value');
  const scan = await api.startScan(17);
  assert.equal(scan.status, 'COMPLETED');
  assert.equal(calls[1].url, '/api/projects/17/scans');
  assert.equal(calls[1].options.method, 'POST');
  assert.equal(calls[1].options.body, undefined);
  assert.equal(calls[1].options.headers.Authorization, 'Bearer jwt-test-value');
});

test('recommendation retrieval is GET and generation is only an explicit POST with backend regeneration semantics', async (t) => {
  const calls = [];
  const originalFetch = globalThis.fetch;
  t.after(() => { globalThis.fetch = originalFetch; });
  sessionStorage.setItem(TOKEN_KEY, 'jwt-test-value');
  globalThis.fetch = async (url, options) => {
    calls.push({ url, options });
    return new Response(JSON.stringify({ scanId: 9, status: 'NOT_GENERATED', latestRun: null, history: [] }), { status: 200, headers: { 'Content-Type': 'application/json' } });
  };

  await api.recommendations(9);
  await api.recommendations(9, 31);
  await api.generateRecommendations(9);
  await api.generateRecommendations(9, true);
  assert.deepEqual(calls.map((x) => [x.url, x.options.method]), [
    ['/api/scans/9/recommendations', 'GET'],
    ['/api/scans/9/recommendations?runId=31', 'GET'],
    ['/api/scans/9/recommendations', 'POST'],
    ['/api/scans/9/recommendations', 'POST'],
  ]);
  assert.equal(calls[2].options.body, undefined);
  assert.deepEqual(JSON.parse(calls[3].options.body), { regenerate: true });
  assert.ok(calls.every((x) => x.options.headers.Authorization === 'Bearer jwt-test-value'));
});

test('scan detail, issue evidence, and full schema discovery use the documented backend routes', async (t) => {
  const calls = [];
  const originalFetch = globalThis.fetch;
  t.after(() => { globalThis.fetch = originalFetch; });
  sessionStorage.setItem(TOKEN_KEY, 'jwt-test-value');
  globalThis.fetch = async (url, options) => {
    calls.push({ url, options });
    return new Response(JSON.stringify({ scan_id: 23, tables: [] }), { status: 200, headers: { 'Content-Type': 'application/json' } });
  };
  await api.scan(23);
  await api.scanIssues(23);
  await api.discover({ engine: 'mysql', host: 'db.test', port: 3306, database: 'demo', username: 'reader', password: 'synthetic' });
  assert.deepEqual(calls.map((x) => [x.url, x.options.method]), [
    ['/api/scans/23', 'GET'], ['/api/scans/23/issues', 'GET'], ['/api/data-sources/discover', 'POST'],
  ]);
  assert.deepEqual(JSON.parse(calls[2].options.body), { engine: 'mysql', host: 'db.test', port: 3306, database: 'demo', username: 'reader', password: 'synthetic' });
  assert.ok(calls.every((x) => x.options.headers.Authorization === 'Bearer jwt-test-value'));
});

test('401 clears protected request flow through the unauthenticated event and errors retain safe status codes', async (t) => {
  const originalFetch = globalThis.fetch;
  const originalWindow = globalThis.window;
  t.after(() => { globalThis.fetch = originalFetch; globalThis.window = originalWindow; });
  let eventName;
  globalThis.window = { dispatchEvent: (event) => { eventName = event.type; } };
  globalThis.fetch = async () => new Response(JSON.stringify({ error: 'unauthorized', message: 'Authentication required' }), { status: 401, headers: { 'Content-Type': 'application/json' } });
  await assert.rejects(api.projects(), (error) => error.status === 401);
  assert.equal(eventName, 'tg:unauth');

  globalThis.fetch = async () => new Response(JSON.stringify({ error: 'generation_capacity_reached', message: 'Try later' }), { status: 429, headers: { 'Content-Type': 'application/json' } });
  await assert.rejects(api.generateRecommendations(4), (error) => error.status === 429 && error.code === 'generation_capacity_reached');
  assert.match(recommendationFailure({ status: 429 }), /capacity/i);
});

test('403 authorization failures remain visible and do not clear the authenticated session', async (t) => {
  const originalFetch = globalThis.fetch;
  const originalWindow = globalThis.window;
  t.after(() => { globalThis.fetch = originalFetch; globalThis.window = originalWindow; });
  let eventName = null;
  globalThis.window = { dispatchEvent: (event) => { eventName = event.type; } };
  sessionStorage.setItem(TOKEN_KEY, 'jwt-test-value');
  let authorization;
  globalThis.fetch = async (_url, options) => {
    authorization = options.headers.Authorization;
    return new Response(JSON.stringify({ error: 'forbidden', message: 'Insufficient permissions' }), { status: 403, headers: { 'Content-Type': 'application/json' } });
  };

  await assert.rejects(api.schema(17), (error) => error.status === 403 && error.message === 'Insufficient permissions');
  assert.equal(eventName, null);
  assert.equal(authorization, 'Bearer jwt-test-value');
  assert.equal(sessionStorage.getItem(TOKEN_KEY), 'jwt-test-value');
});

test('evidence renderer accepts JSON strings or objects, strips internal metadata, and escapes sample text', () => {
  const html = renderToStaticMarkup(React.createElement(EvidenceSamples, { samples: [
    { sample_id: 1, sample_json: '{"order_id":7,"_traceguard":{"internal":true}}' },
    { sample_id: 2, sample_json: { customer: '<script>alert(1)</script>' } },
  ] }));
  assert.match(html, /order_id/);
  assert.doesNotMatch(html, /_traceguard/);
  assert.match(html, /&lt;script&gt;/);
  assert.deepEqual(parseEvidenceSample('[1,2]'), [1, 2]);
  assert.deepEqual(parseEvidenceSample('{bad json'), { raw: '{bad json' });
});

test('recommendation status renderer explains partial and failed runs', () => {
  const partial = renderToStaticMarkup(React.createElement(RecommendationRunStatus, { run: { status: 'PARTIAL', completedFindings: 2, totalFindings: 5 } }));
  const failed = renderToStaticMarkup(React.createElement(RecommendationRunStatus, { run: { status: 'FAILED', errorCode: 'PROVIDER_UNAVAILABLE' } }));
  assert.match(partial, /2 of 5 findings/);
  assert.match(failed, /Generation failed/);
  assert.match(failed, /retry with a new run/);
});

test('role-aware write visibility and recommendation terminal states match the backend contract', () => {
  const owner = { username: 'dev', role: 'DEVELOPER' };
  assert.equal(canWriteProject(owner, { owner_username: 'dev' }), true);
  assert.equal(canWriteProject(owner, { owner_username: 'other' }), false);
  assert.equal(canWriteProject({ username: 'auditor', role: 'AUDITOR' }, { owner_username: 'auditor' }), false);
  assert.equal(canWriteProject({ username: 'admin', role: 'ADMIN' }, { owner_username: 'other' }), true);
  assert.equal(recommendationAction('NOT_GENERATED'), 'generate');
  assert.equal(recommendationAction('PARTIAL'), 'regenerate');
  assert.equal(recommendationAction('FAILED'), 'regenerate');
  assert.equal(recommendationAction('IN_PROGRESS'), null);
  assert.match(recommendationStatusMessage({ status: 'PARTIAL', completedFindings: 2, totalFindings: 4 }), /2 of 4/);
  assert.match(recommendationStatusMessage({ status: 'FAILED', errorCode: 'PROVIDER_UNAVAILABLE' }), /retry/i);
  assert.match(recommendationStatusMessage({ status: 'PARTIAL', errorCode: 'STALE_RUN_RECOVERED' }), /preserved/i);
  assert.match(recommendationFailure({ status: 502, code: 'RATE_LIMITED' }), /rate-limited/i);
});

test('ordinary scan flow and recommendation panel loading do not trigger Gemini generation', async () => {
  const source = await readFile(new URL('../src/pages/Pages.jsx', import.meta.url), 'utf8');
  const scanPage = source.slice(source.indexOf('function ScansFor'), source.indexOf('export function Schema'));
  const recommendationPanel = source.slice(source.indexOf('function RecommendationPanel'), source.indexOf('export const Soon'));
  const loadEffect = recommendationPanel.slice(recommendationPanel.indexOf('useEffect('), recommendationPanel.indexOf('const generate = async'));
  assert.doesNotMatch(scanPage, /generateRecommendations/);
  assert.match(loadEffect, /api\.recommendations\(/);
  assert.doesNotMatch(loadEffect, /generateRecommendations/);
  assert.match(recommendationPanel.slice(recommendationPanel.indexOf('const generate = async')), /api\.generateRecommendations\(/);
});
