/* Tomato Live — API Client & Formatting Helpers */
window.TomatoApi = (() => {
  'use strict';

  const TOKEN_KEY = 'tomato_live_jwt';
  const USER_KEY = 'tomato_live_user';

  function getToken() {
    try { return localStorage.getItem(TOKEN_KEY) || ''; } catch { return ''; }
  }

  function getUser() {
    try {
      const raw = localStorage.getItem(USER_KEY);
      return raw ? JSON.parse(raw) : null;
    } catch { return null; }
  }

  function setSession(authResponse) {
    if (!authResponse || !authResponse.token) return;
    localStorage.setItem(TOKEN_KEY, authResponse.token);
    localStorage.setItem(USER_KEY, JSON.stringify({
      userId: authResponse.userId,
      actorId: authResponse.actorId,
      email: authResponse.email,
      fullName: authResponse.fullName,
      role: authResponse.role
    }));
  }

  function clearSession() {
    localStorage.removeItem(TOKEN_KEY);
    localStorage.removeItem(USER_KEY);
  }

  function isAdmin() {
    const u = getUser();
    return Boolean(u && u.role === 'ADMIN' && getToken());
  }

  async function request(path, options = {}) {
    const {
      method = 'GET',
      body = undefined,
      headers = {},
      token = getToken(),
      rawBody = undefined
    } = options;

    const reqHeaders = { ...headers };
    if (token && !reqHeaders.Authorization) {
      reqHeaders.Authorization = `Bearer ${token}`;
    }

    let payload = rawBody;
    if (rawBody === undefined && body !== undefined) {
      payload = JSON.stringify(body);
      if (!reqHeaders['Content-Type']) reqHeaders['Content-Type'] = 'application/json';
    }

    const start = performance.now();
    const res = await fetch(path, { method, headers: reqHeaders, body: payload });
    const latencyMs = Math.round(performance.now() - start);
    const text = await res.text();
    let json = null;
    try { json = text ? JSON.parse(text) : null; } catch { json = null; }

    if (!res.ok) {
      const err = new Error((json && json.message) || `HTTP ${res.status}`);
      err.status = res.status;
      err.code = (json && json.errorCode) || `HTTP_${res.status}`;
      err.payload = json || text;
      err.latencyMs = latencyMs;
      throw err;
    }
    return { status: res.status, data: json, raw: text, latencyMs };
  }

  // Client-side HMAC-SHA256 signer strictly for API Playground webhook testing
  async function signWebhook(secret, timestampSeconds, rawBody) {
    if (!window.crypto || !window.crypto.subtle) {
      throw new Error('Web Crypto API unavailable in this browser context');
    }
    const enc = new TextEncoder();
    const key = await window.crypto.subtle.importKey(
      'raw',
      enc.encode(secret),
      { name: 'HMAC', hash: 'SHA-256' },
      false,
      ['sign']
    );
    const sig = await window.crypto.subtle.sign('HMAC', key, enc.encode(`${timestampSeconds}.${rawBody}`));
    const hex = Array.from(new Uint8Array(sig)).map((b) => b.toString(16).padStart(2, '0')).join('');
    return `t=${timestampSeconds},v1=${hex}`;
  }

  function esc(val) {
    return String(val ?? '').replace(/[&<>"']/g, (c) => ({
      '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
    }[c]));
  }

  function shortId(id) {
    if (!id) return '—';
    const s = String(id);
    return s.length > 10 ? `${s.slice(0, 8)}…` : s;
  }

  function fmtCurrency(val) {
    if (val === null || val === undefined || val === '') return '—';
    return `₹${Number(val).toFixed(2)}`;
  }

  function fmtTime(iso) {
    if (!iso) return '—';
    try {
      const d = new Date(iso);
      return d.toLocaleString(undefined, { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit', second: '2-digit' });
    } catch { return String(iso); }
  }

  function fmtAgo(seconds) {
    if (seconds === null || seconds === undefined) return '—';
    if (seconds < 60) return `${seconds}s ago`;
    if (seconds < 3600) return `${Math.floor(seconds / 60)}m ago`;
    return `${Math.floor(seconds / 3600)}h ago`;
  }

  function badgeClassForStatus(status) {
    const s = String(status || '').toUpperCase();
    if (['DELIVERED', 'SUCCEEDED', 'ACCEPTED', 'UP', 'ONLINE', 'COMPLETED', 'ASSIGNED'].includes(s)) return 'badge-green';
    if (['PICKED_UP', 'READY', 'DISPATCHED', 'ACTIVE'].includes(s)) return 'badge-cyan';
    if (['PLACED', 'PENDING', 'BUSY', 'DEGRADED'].includes(s)) return 'badge-amber';
    if (['EXPIRED', 'EXHAUSTED'].includes(s)) return 'badge-orange';
    if (['CANCELLED', 'FAILED', 'REJECTED', 'DOWN'].includes(s)) return 'badge-red';
    return 'badge-neutral';
  }

  return {
    getToken,
    getUser,
    setSession,
    clearSession,
    isAdmin,
    request,
    signWebhook,
    esc,
    shortId,
    fmtCurrency,
    fmtTime,
    fmtAgo,
    badgeClassForStatus
  };
})();
