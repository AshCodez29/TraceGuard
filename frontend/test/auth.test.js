import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { test } from 'node:test';
import { createServer } from 'vite';
import react from '@vitejs/plugin-react';

const session = new Map();
globalThis.sessionStorage = {
  getItem: (key) => session.get(key) ?? null,
  setItem: (key, value) => session.set(key, String(value)),
  removeItem: (key) => session.delete(key),
};

test('AuthProvider restores the stored user after a page refresh', async (t) => {
  sessionStorage.setItem('tg_token', 'test-token');
  sessionStorage.setItem('tg_user', JSON.stringify({ username: 'ashani', role: 'ADMIN', organization: 'TraceGuard' }));
  const server = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false,
    plugins: [react()],
    appType: 'custom',
    server: { middlewareMode: true, hmr: false, ws: false },
  });
  t.after(() => server.close());
  const { AuthProvider, useAuth } = await server.ssrLoadModule('/src/auth/AuthContext.jsx');
  function SessionProbe() {
    const { user } = useAuth();
    return React.createElement('span', null, user ? `${user.username}:${user.role}` : 'signed out');
  }

  const html = renderToStaticMarkup(React.createElement(AuthProvider, null, React.createElement(SessionProbe)));
  assert.match(html, /ashani:ADMIN/);
});
