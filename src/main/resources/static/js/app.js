/* Tomato Live — Operations Platform Router, Auth, Search, Theme & Drawers */
window.TomatoApp = (() => {
  'use strict';

  const { esc, shortId, fmtCurrency, fmtTime, badgeClassForStatus } = window.TomatoApi;

  const ROUTES = {
    'my-orders': { title: 'My Orders', sub: 'Browse restaurants, place orders & track live', render: window.TomatoViews.renderCustomerOrders },
    kitchen: { title: 'Kitchen Queue', sub: 'Accept paid orders, mark READY & manage menu', render: window.TomatoViews.renderKitchenQueue },
    'rider-console': { title: 'Rider Console', sub: '5s GPS heartbeat, offers & active deliveries', render: window.TomatoViews.renderRiderConsole },
    overview: { title: 'Command Center', sub: 'Real-time PostgreSQL & Redis telemetry', render: window.TomatoViews.renderOverview },
    map: { title: 'Live Dispatch Map', sub: 'Real GPS markers from Redis GEO', render: window.TomatoViews.renderMap },
    orders: { title: 'Order Management', sub: 'Searchable, paginated order lifecycle table', render: window.TomatoViews.renderOrders },
    riders: { title: 'Rider Fleet', sub: 'Availability, heartbeat age, and capacity utilization', render: window.TomatoViews.renderRiders },
    dispatch: { title: 'Dispatch Monitor', sub: 'Offers, selection reasons, and assignment latency', render: window.TomatoViews.renderDispatch },
    tracking: { title: 'Customer Tracking', sub: 'Server-Sent Events (SSE) live delivery stream', render: window.TomatoViews.renderTracking },
    assistant: { title: 'AI Ops Assistant', sub: 'Database-grounded tool answers (never fabricated)', render: window.TomatoViews.renderAssistant },
    playground: { title: 'API Playground', sub: 'Interactive tester for all required endpoints', render: window.TomatoViews.renderPlayground },
    health: { title: 'System Health', sub: 'Backend, PostgreSQL, Redis, Streams & worker status', render: window.TomatoViews.renderHealth }
  };

  function homeRouteForRole(role) {
    if (role === 'CUSTOMER') return 'my-orders';
    if (role === 'RESTAURANT') return 'kitchen';
    if (role === 'RIDER') return 'rider-console';
    return 'overview';
  }

  function updateNavForRole() {
    const user = window.TomatoApi.getUser();
    const role = (user && window.TomatoApi.getToken()) ? user.role : 'GUEST';
    document.querySelectorAll('#sidebarNav [data-roles]').forEach((el) => {
      const allowed = el.dataset.roles.split(',').map((s) => s.trim());
      el.hidden = !allowed.includes(role);
    });
  }

  const ctx = {
    openDrawer,
    toast
  };

  const viewRoot = document.getElementById('viewRoot');
  const pageTitle = document.getElementById('pageTitle');
  const pageSubtitle = document.getElementById('pageSubtitle');

  function getRoute() {
    const hash = (window.location.hash || '').replace(/^#\/?/, '').split('?')[0];
    if (hash && ROUTES[hash]) {
      return hash;
    }
    const user = window.TomatoApi.getUser();
    return (user && window.TomatoApi.getToken()) ? homeRouteForRole(user.role) : 'overview';
  }

  async function renderActiveRoute() {
    let key = getRoute();
    const user = window.TomatoApi.getUser();
    const role = (user && window.TomatoApi.getToken()) ? user.role : 'GUEST';
    const adminOnly = ['overview', 'map', 'orders', 'riders', 'dispatch'];
    if (role !== 'ADMIN' && role !== 'GUEST' && adminOnly.includes(key)) {
      key = homeRouteForRole(role);
      window.location.hash = `#/${key}`;
    }
    const meta = ROUTES[key];
    pageTitle.textContent = meta.title;
    pageSubtitle.textContent = meta.sub;
    document.querySelectorAll('.nav-item[data-route]').forEach((el) => {
      el.classList.toggle('is-active', el.dataset.route === key);
    });
    closeMobileSidebar();
    await meta.render(viewRoot, ctx);
    bindDelegatedActions();
  }

  function bindDelegatedActions() {
    viewRoot.querySelectorAll('[data-open-auth]').forEach((btn) => {
      btn.addEventListener('click', openAuthModal);
    });
    viewRoot.querySelectorAll('[data-retry]').forEach((btn) => {
      btn.addEventListener('click', () => renderActiveRoute());
    });
    viewRoot.querySelectorAll('[data-open-order]').forEach((el) => {
      el.addEventListener('click', () => openOrderDrawer(el.dataset.openOrder));
    });
  }

  async function openOrderDrawer(orderId) {
    if (!orderId) return;
    openDrawer(`Order ${shortId(orderId)}`, orderId, '<div class="skeleton" style="height:160px"></div>');
    try {
      const { data } = await window.TomatoApi.request(`/api/ops/orders/${encodeURIComponent(orderId)}/timeline`);
      const o = data.order;
      const rl = data.riderLocation || {};
      const nextTransitions = {
        PLACED: ['ACCEPTED', 'CANCELLED'],
        ACCEPTED: ['READY', 'CANCELLED'],
        READY: ['PICKED_UP', 'CANCELLED'],
        PICKED_UP: ['DELIVERED']
      }[o.status] || [];

      document.getElementById('drawerBody').innerHTML = `
        <div style="display:flex;gap:8px;flex-wrap:wrap">
          <span class="badge ${badgeClassForStatus(o.status)}">${esc(o.status)}</span>
          <span class="badge ${badgeClassForStatus(o.paymentStatus)}">PAY: ${esc(o.paymentStatus)}</span>
          ${o.etaMinutes !== '' ? `<span class="badge badge-cyan">ETA: ${esc(o.etaMinutes)}m</span>` : ''}
        </div>
        <div class="kv-grid">
          <div class="kv"><small>Customer</small><strong>${esc(o.customerName)}</strong></div>
          <div class="kv"><small>Restaurant</small><strong>${esc(o.restaurantName)}</strong></div>
          <div class="kv"><small>Server Total</small><strong>${fmtCurrency(o.total)}</strong></div>
          <div class="kv"><small>Assigned Rider</small><strong>${esc(shortId(o.assignedRiderId))}</strong></div>
          <div class="kv"><small>Rider GPS</small><strong>${rl.available ? `${rl.lat.toFixed(4)}, ${rl.lng.toFixed(4)}` : 'Unavailable'}</strong></div>
          <div class="kv"><small>Created</small><strong>${esc(fmtTime(o.createdAt))}</strong></div>
        </div>

        ${nextTransitions.length ? `
          <div>
            <small class="mono-dim" style="display:block;margin-bottom:6px">Quick Status Action</small>
            <div class="toolbar">
              ${nextTransitions.map((st) => `<button class="btn ${st === 'CANCELLED' ? 'btn-danger' : 'btn-secondary'} btn-sm" data-transition-order="${esc(o.id)}" data-target-status="${st}">Move to ${st}</button>`).join('')}
              <button class="btn btn-primary btn-sm" id="drawerTrackLiveBtn">Track SSE</button>
            </div>
          </div>` : ''}

        <div>
          <h3 style="margin:0 0 8px;font-size:13px">Items</h3>
          <div class="table-wrap">
            <table>
              <tbody>
                ${(data.items || []).map((i) => `<tr><td>${esc(i.name)} × ${i.quantity}</td><td class="mono" style="text-align:right">${fmtCurrency(i.lineTotal)}</td></tr>`).join('')}
              </tbody>
            </table>
          </div>
        </div>

        <div>
          <h3 style="margin:0 0 10px;font-size:13px">Status Timeline</h3>
          <div class="timeline">
            ${(data.timeline || []).map((h) => `
              <div class="timeline-item">
                <strong>${esc(h.toStatus)}</strong>
                <p>${esc(h.reason || 'State updated')} ${h.actorRole ? `· ${esc(h.actorRole)}` : ''}</p>
                <small>${esc(fmtTime(h.createdAt))}</small>
              </div>`).join('')}
          </div>
        </div>`;

      document.getElementById('drawerBody').querySelectorAll('[data-transition-order]').forEach((btn) => {
        btn.addEventListener('click', () => {
          const target = btn.dataset.targetStatus;
          confirmDialog(
            `Transition to ${target}?`,
            `Order ${shortId(o.id)} will call POST /api/orders/${shortId(o.id)}/status with status ${target}.`,
            async () => {
              try {
                await window.TomatoApi.request(`/api/orders/${encodeURIComponent(o.id)}/status`, {
                  method: 'POST',
                  body: { status: target, reason: 'Updated from Ops Console' }
                });
                toast(`Order moved to ${target}`, 'success');
                openOrderDrawer(o.id);
                renderActiveRoute();
              } catch (err) {
                toast(err.message, 'error');
              }
            }
          );
        });
      });

      const trackBtn = document.getElementById('drawerTrackLiveBtn');
      if (trackBtn) {
        trackBtn.addEventListener('click', () => {
          ctx.trackOrderId = o.id;
          closeDrawer();
          window.location.hash = '#/tracking';
        });
      }
    } catch (err) {
      document.getElementById('drawerBody').innerHTML = `<p class="muted">${esc(err.message)}</p>`;
    }
  }

  function openDrawer(title, subtitle, bodyHtml) {
    document.getElementById('drawerTitle').textContent = title;
    document.getElementById('drawerSubtitle').textContent = subtitle || '';
    document.getElementById('drawerBody').innerHTML = bodyHtml;
    document.getElementById('drawerBackdrop').hidden = false;
    document.getElementById('detailDrawer').classList.add('is-open');
    document.getElementById('detailDrawer').setAttribute('aria-hidden', 'false');
  }

  function closeDrawer() {
    document.getElementById('drawerBackdrop').hidden = true;
    document.getElementById('detailDrawer').classList.remove('is-open');
    document.getElementById('detailDrawer').setAttribute('aria-hidden', 'true');
  }

  function toast(message, type = 'info') {
    const stack = document.getElementById('toastStack');
    const el = document.createElement('div');
    el.className = `toast ${type}`;
    el.textContent = message;
    stack.appendChild(el);
    setTimeout(() => { el.remove(); }, 3800);
  }

  function confirmDialog(title, message, onConfirm) {
    const modal = document.getElementById('confirmModal');
    document.getElementById('confirmTitle').textContent = title;
    document.getElementById('confirmMessage').textContent = message;
    modal.hidden = false;
    const cancelBtn = document.getElementById('confirmCancelBtn');
    const okBtn = document.getElementById('confirmOkBtn');
    const cleanup = () => { modal.hidden = true; okBtn.onclick = null; cancelBtn.onclick = null; };
    cancelBtn.onclick = cleanup;
    okBtn.onclick = async () => { cleanup(); await onConfirm(); };
  }

  /* Theme Switcher */
  function initTheme() {
    const saved = localStorage.getItem('tomato_theme') || 'dark';
    applyTheme(saved);
    document.getElementById('themeToggleBtn').addEventListener('click', () => {
      const next = document.documentElement.getAttribute('data-theme') === 'dark' ? 'light' : 'dark';
      applyTheme(next);
      localStorage.setItem('tomato_theme', next);
      if (getRoute() === 'map') renderActiveRoute();
    });
  }

  function applyTheme(theme) {
    document.documentElement.setAttribute('data-theme', theme);
    document.getElementById('themeIconDark').hidden = theme !== 'dark';
    document.getElementById('themeIconLight').hidden = theme === 'dark';
  }

  /* Profile & Auth */
  function updateProfileUi() {
    const user = window.TomatoApi.getUser();
    const avatar = document.getElementById('profileAvatar');
    const name = document.getElementById('profileName');
    const role = document.getElementById('profileRole');
    const email = document.getElementById('menuEmail');
    const badge = document.getElementById('menuRoleBadge');
    const actions = document.getElementById('profileActions');

    if (user && window.TomatoApi.getToken()) {
      avatar.textContent = (user.fullName || user.email || '?').slice(0, 2).toUpperCase();
      name.textContent = user.fullName || user.email;
      role.textContent = user.role;
      email.textContent = user.email;
      badge.textContent = user.role;
      actions.innerHTML = `
        <button class="menu-action" id="switchAcctBtn">Switch Account</button>
        <button class="menu-action danger" id="logoutBtn">Sign Out</button>`;
      document.getElementById('switchAcctBtn').addEventListener('click', openAuthModal);
      document.getElementById('logoutBtn').addEventListener('click', () => {
        if (window.TomatoViews.stopRiderAutoPing) window.TomatoViews.stopRiderAutoPing();
        window.TomatoApi.clearSession();
        updateProfileUi();
        loadNotifications();
        toast('Signed out', 'info');
        window.location.hash = '#/overview';
        renderActiveRoute();
      });
    } else {
      avatar.textContent = '?';
      name.textContent = 'Sign In';
      role.textContent = 'Guest';
      email.textContent = 'Not signed in';
      badge.textContent = 'GUEST';
      actions.innerHTML = '<button class="menu-action" id="openAuthBtn">Sign In / Register</button>';
      document.getElementById('openAuthBtn').addEventListener('click', openAuthModal);
    }
    updateNavForRole();
  }

  function openAuthModal() {
    document.getElementById('profilePopover').hidden = true;
    document.getElementById('authModal').hidden = false;
  }

  function closeAuthModal() {
    document.getElementById('authModal').hidden = true;
  }

  /* Notifications */
  async function loadNotifications() {
    const list = document.getElementById('notifList');
    const dot = document.getElementById('notifDot');
    const count = document.getElementById('notifCount');
    if (!window.TomatoApi.isAdmin()) {
      dot.hidden = true;
      count.textContent = '0';
      list.innerHTML = '<p class="empty-compact">Sign in as ADMIN to view live dispatch alerts.</p>';
      return;
    }
    try {
      const { data } = await window.TomatoApi.request('/api/ops/notifications');
      count.textContent = String(data.length);
      dot.hidden = data.length === 0;
      list.innerHTML = data.length === 0
        ? '<p class="empty-compact">No dispatch alerts yet.</p>'
        : data.map((n) => `
          <div class="notif-item" data-open-order="${esc(n.orderId)}">
            <strong>${esc(n.title)}</strong>
            <p>${esc(n.detail)}</p>
            <small>${esc(fmtTime(n.timestamp))}</small>
          </div>`).join('');
      list.querySelectorAll('[data-open-order]').forEach((el) => {
        el.addEventListener('click', () => {
          document.getElementById('notifPopover').hidden = true;
          openOrderDrawer(el.dataset.openOrder);
        });
      });
    } catch {}
  }

  /* Health Check */
  async function checkBackendHealth() {
    const dot = document.getElementById('sidebarHealthDot');
    const text = document.getElementById('sidebarHealthText');
    try {
      const { data } = await window.TomatoApi.request('/api/health', { token: '' });
      dot.className = 'status-dot is-up';
      text.textContent = `API ${data.status || 'UP'}`;
    } catch {
      dot.className = 'status-dot is-down';
      text.textContent = 'API Offline';
    }
  }

  /* Global Search */
  function openSearch() {
    document.getElementById('searchModal').hidden = false;
    const input = document.getElementById('globalSearchInput');
    input.value = '';
    renderSearchResults('');
    setTimeout(() => input.focus(), 20);
  }

  function renderSearchResults(q) {
    const box = document.getElementById('globalSearchResults');
    const term = q.trim().toLowerCase();
    const user = window.TomatoApi.getUser();
    const role = (user && window.TomatoApi.getToken()) ? user.role : 'GUEST';
    const adminOnly = ['overview', 'map', 'orders', 'riders', 'dispatch'];
    const roleRoutes = { 'my-orders': 'CUSTOMER', kitchen: 'RESTAURANT', 'rider-console': 'RIDER' };
    const matches = Object.entries(ROUTES)
      .filter(([key]) => {
        if (roleRoutes[key] && roleRoutes[key] !== role) return false;
        if (role !== 'ADMIN' && role !== 'GUEST' && adminOnly.includes(key)) return false;
        return true;
      })
      .filter(([, m]) => !term || m.title.toLowerCase().includes(term) || m.sub.toLowerCase().includes(term))
      .map(([key, m]) => `<div class="search-row" data-jump="#/${key}"><span><strong>${esc(m.title)}</strong> <small class="muted">· ${esc(m.sub)}</small></span><span class="mono-dim">View</span></div>`);

    if (/^[0-9a-f-]{8,}$/i.test(term)) {
      matches.unshift(`<div class="search-row" data-jump-order="${esc(term)}"><span><strong>Inspect Order</strong> <code class="mono">${esc(term)}</code></span><span class="badge badge-cyan">Lookup</span></div>`);
    }
    box.innerHTML = matches.join('') || '<p class="empty-compact">No matching modules.</p>';
    box.querySelectorAll('[data-jump]').forEach((row) => row.addEventListener('click', () => {
      document.getElementById('searchModal').hidden = true;
      window.location.hash = row.dataset.jump;
    }));
    box.querySelectorAll('[data-jump-order]').forEach((row) => row.addEventListener('click', () => {
      document.getElementById('searchModal').hidden = true;
      openOrderDrawer(row.dataset.jumpOrder);
    }));
  }

  /* Mobile Sidebar */
  function openMobileSidebar() {
    document.getElementById('sidebar').classList.add('is-open');
    document.getElementById('sidebarBackdrop').classList.add('is-open');
  }
  function closeMobileSidebar() {
    document.getElementById('sidebar').classList.remove('is-open');
    document.getElementById('sidebarBackdrop').classList.remove('is-open');
  }

  /* Bootstrap */
  function init() {
    initTheme();
    updateProfileUi();
    checkBackendHealth();
    loadNotifications();

    window.addEventListener('hashchange', renderActiveRoute);
    document.getElementById('refreshBtn').addEventListener('click', () => {
      renderActiveRoute();
      loadNotifications();
      checkBackendHealth();
    });
    document.getElementById('openSidebarBtn').addEventListener('click', openMobileSidebar);
    document.getElementById('closeSidebarBtn').addEventListener('click', closeMobileSidebar);
    document.getElementById('sidebarBackdrop').addEventListener('click', closeMobileSidebar);
    document.getElementById('closeDrawerBtn').addEventListener('click', closeDrawer);
    document.getElementById('drawerBackdrop').addEventListener('click', closeDrawer);

    document.getElementById('notifBtn').addEventListener('click', (e) => {
      e.stopPropagation();
      document.getElementById('profilePopover').hidden = true;
      const p = document.getElementById('notifPopover');
      p.hidden = !p.hidden;
      if (!p.hidden) loadNotifications();
    });
    document.getElementById('profileBtn').addEventListener('click', (e) => {
      e.stopPropagation();
      document.getElementById('notifPopover').hidden = true;
      const p = document.getElementById('profilePopover');
      p.hidden = !p.hidden;
    });
    document.addEventListener('click', () => {
      document.getElementById('notifPopover').hidden = true;
      document.getElementById('profilePopover').hidden = true;
    });

    // Auth Modal tabs & forms
    document.getElementById('closeAuthModalBtn').addEventListener('click', closeAuthModal);
    document.querySelectorAll('[data-auth-tab]').forEach((tab) => {
      tab.addEventListener('click', () => {
        document.querySelectorAll('[data-auth-tab]').forEach((t) => t.classList.remove('is-active'));
        tab.classList.add('is-active');
        const isLogin = tab.dataset.authTab === 'login';
        document.getElementById('loginForm').hidden = !isLogin;
        document.getElementById('registerForm').hidden = isLogin;
      });
    });

    document.getElementById('loginForm').addEventListener('submit', async (e) => {
      e.preventDefault();
      const errBox = document.getElementById('loginError');
      errBox.hidden = true;
      try {
        const { data } = await window.TomatoApi.request('/api/auth/login', {
          method: 'POST',
          token: '',
          body: {
            email: document.getElementById('loginEmail').value.trim(),
            password: document.getElementById('loginPassword').value
          }
        });
        if (window.TomatoViews.stopRiderAutoPing) window.TomatoViews.stopRiderAutoPing();
        window.TomatoApi.setSession(data);
        closeAuthModal();
        updateProfileUi();
        loadNotifications();
        toast(`Signed in as ${data.fullName} (${data.role})`, 'success');
        window.location.hash = `#/${homeRouteForRole(data.role)}`;
        renderActiveRoute();
      } catch (err) {
        errBox.textContent = err.message;
        errBox.hidden = false;
      }
    });

    document.getElementById('registerForm').addEventListener('submit', async (e) => {
      e.preventDefault();
      const errBox = document.getElementById('regError');
      errBox.hidden = true;
      try {
        const { data } = await window.TomatoApi.request('/api/auth/register', {
          method: 'POST',
          token: '',
          body: {
            fullName: document.getElementById('regName').value.trim(),
            email: document.getElementById('regEmail').value.trim(),
            password: document.getElementById('regPassword').value,
            role: document.getElementById('regRole').value
          }
        });
        if (window.TomatoViews.stopRiderAutoPing) window.TomatoViews.stopRiderAutoPing();
        window.TomatoApi.setSession(data);
        closeAuthModal();
        updateProfileUi();
        loadNotifications();
        toast(`Account created (${data.role})`, 'success');
        window.location.hash = `#/${homeRouteForRole(data.role)}`;
        renderActiveRoute();
      } catch (err) {
        errBox.textContent = err.message;
        errBox.hidden = false;
      }
    });

    // Global Search
    document.getElementById('globalSearchBtn').addEventListener('click', openSearch);
    document.getElementById('globalSearchInput').addEventListener('input', (e) => renderSearchResults(e.target.value));
    document.getElementById('searchModal').addEventListener('click', (e) => {
      if (e.target.id === 'searchModal') document.getElementById('searchModal').hidden = true;
    });

    document.addEventListener('keydown', (e) => {
      if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        openSearch();
      } else if (e.key === 'Escape') {
        document.getElementById('searchModal').hidden = true;
        closeAuthModal();
        closeDrawer();
      }
    });

    // Light auto-refresh on map only when visible (SSE used for tracking!)
    setInterval(() => {
      if (getRoute() === 'map' && window.TomatoApi.isAdmin() && !document.hidden) {
        window.TomatoViews.renderMap(viewRoot, ctx);
      }
    }, 10000);

    // Live ticking offer countdowns (derived from real server expiresAt timestamps)
    setInterval(() => {
      document.querySelectorAll('[data-expires-at]').forEach((el) => {
        const exp = new Date(el.dataset.expiresAt).getTime();
        const rem = Math.max(0, Math.round((exp - Date.now()) / 1000));
        el.textContent = rem > 0 ? `${rem}s` : 'EXPIRED';
      });
    }, 1000);

    renderActiveRoute();
  }

  document.addEventListener('DOMContentLoaded', init);
  return { toast, openOrderDrawer, openAuthModal };
})();
