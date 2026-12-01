// Dev requests stay same-origin and are forwarded by Vite's /api proxy.
// Production may set VITE_API_BASE_URL when it does not provide same-origin routing.
const BASE = import.meta.env?.DEV ? '' : (import.meta.env?.VITE_API_BASE_URL || '');
export const TOKEN_KEY = 'tg_token';

export async function request(path, { method = 'GET', body } = {}) {
  const token = sessionStorage.getItem(TOKEN_KEY);
  let res;
  try {
    res = await fetch(BASE + path, {
      method,
      headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
      body: body ? JSON.stringify(body) : undefined,
    });
  } catch {
    throw new Error('Cannot reach the server. Check the API proxy and that the backend is running.');
  }
  if (res.status === 204) return null;
  let data = null;
  try { data = await res.json(); } catch { /* non-JSON body */ }
  if (res.status === 401 && path !== '/api/auth/login') {
    window.dispatchEvent(new Event('tg:unauth'));
    const error = new Error('Session expired. Please sign in again.');
    error.status = 401;
    error.code = data?.error || 'unauthorized';
    throw error;
  }
  if (!res.ok) {
    const e = new Error(data?.message || (res.status === 403 ? 'You do not have permission to do this.' : `Request failed (${res.status})`));
    e.status = res.status;
    e.code = data?.error || data?.code || null;
    throw e;
  }
  return data;
}
