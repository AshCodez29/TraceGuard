import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { test } from 'node:test';
import { createServer } from 'vite';
import react from '@vitejs/plugin-react';

test('Overview renders incomplete dashboard arrays with safe defaults', async (t) => {
  const server = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false,
    plugins: [react()],
    appType: 'custom',
    server: { middlewareMode: true, hmr: false, ws: false },
  });
  t.after(() => server.close());

  const { OverviewContent, loadOverviewSummary } = await server.ssrLoadModule('/src/pages/Pages.jsx');
  const { Async } = await server.ssrLoadModule('/src/components/ui.jsx');
  const scan = { scan_id: 44, status: 'COMPLETED', issues_found: 3, started_at: '2026-11-30T10:00:00Z' };
  const html = renderToStaticMarkup(React.createElement(OverviewContent, {
    data: {
      projects: [{ project: { project_id: 7, name: 'Orders' }, scans: [scan] }],
      scans: [{ ...scan, project_id: 7, project_name: 'Orders' }],
      findings: null,
      failures: undefined,
      // recentScans and findingFailures intentionally omitted to reproduce the old summary shape.
    },
    onOpenScan: () => {},
    onOpenProject: () => {},
  }));

  assert.match(html, /Accessible projects/);
  assert.match(html, /Recent scans shown/);
  assert.match(html, />1</);
  assert.match(html, /#44/);
  assert.match(html, /No findings in the recent scans/);

  const empty = await loadOverviewSummary([]);
  assert.deepEqual(empty, { projects: [], scans: [], recentScans: [], findings: [], failures: [], findingFailures: 0 });
  const emptyHtml = renderToStaticMarkup(React.createElement(OverviewContent, { data: empty }));
  assert.match(emptyHtml, /No scans yet/);

  const undefinedHtml = renderToStaticMarkup(React.createElement(Async, { state: { loading: false, data: undefined }, children: () => 'should not render' }));
  assert.match(undefinedHtml, /role="alert"/);
  assert.match(undefinedHtml, /request returned no data/i);
  assert.match(renderToStaticMarkup(React.createElement(Async, { state: { loading: true } })), /aria-busy="true"/);
  assert.match(renderToStaticMarkup(React.createElement(Async, { state: { loading: false, data: [] }, empty: 'Nothing in this dashboard.' })), /Nothing in this dashboard/);
  assert.match(renderToStaticMarkup(React.createElement(Async, { state: { loading: false, error: new Error('Dashboard request failed') } })), /Dashboard request failed/);
});

test('a failed dashboard request leaves other project scan data visible', async (t) => {
  const server = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false,
    plugins: [react()],
    appType: 'custom',
    server: { middlewareMode: true, hmr: false, ws: false },
  });
  t.after(() => server.close());
  const { OverviewContent, loadOverviewSummary } = await server.ssrLoadModule('/src/pages/Pages.jsx');
  const data = await loadOverviewSummary([
    { project_id: 1, name: 'Unavailable project' },
    { project_id: 2, name: 'Available project' },
  ], {
    scans: async (projectId) => {
      if (projectId === 1) throw new Error('Scan history offline');
      return [{ scan_id: 22, status: 'COMPLETED', issues_found: 1 }];
    },
    scanIssues: async () => { throw new Error('Findings offline'); },
  });

  assert.deepEqual(data.failures, ['Unavailable project']);
  assert.equal(data.findingFailures, 1);
  assert.equal(data.recentScans.length, 1);
  const html = renderToStaticMarkup(React.createElement(OverviewContent, { data }));
  assert.match(html, /Scan history could not be loaded for: Unavailable project/);
  assert.match(html, /Findings could not be loaded for 1 recent scan/);
  assert.match(html, /#22/);
});
