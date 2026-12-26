/* Tomato Live — All 9 Platform Module Views (Real APIs, Zero Mock Data) */
window.TomatoViews = (() => {
  'use strict';

  const { esc, shortId, fmtCurrency, fmtTime, fmtAgo, badgeClassForStatus } = window.TomatoApi;

  const PLAYGROUND_ENDPOINTS = [
    {
      id: 'create-order',
      method: 'POST',
      path: '/api/orders',
      label: '/api/orders',
      needsAuth: true,
      needsIdem: true,
      desc: 'Create order (requires CUSTOMER JWT + Idempotency-Key). Total is computed server-side.',
      body: JSON.stringify({
        restaurantId: '',
        items: [{ menuItemId: '', quantity: 1 }],
        deliveryAddress: 'Connaught Place, New Delhi',
        deliveryLat: 28.622,
        deliveryLng: 77.218
      }, null, 2)
    },
    {
      id: 'order-status',
      method: 'POST',
      path: '/api/orders/{id}/status',
      label: '/api/orders/:id/status',
      needsAuth: true,
      desc: 'Transition order lifecycle state (ACCEPTED requires verified payment).',
      body: JSON.stringify({ status: 'ACCEPTED', reason: 'Kitchen confirmed' }, null, 2)
    },
    {
      id: 'get-order',
      method: 'GET',
      path: '/api/orders/{id}',
      label: '/api/orders/:id',
      needsAuth: true,
      desc: 'Fetch single order by ID (authorized actor only).'
    },
    {
      id: 'track-order',
      method: 'GET',
      path: '/api/orders/{id}/track',
      label: '/api/orders/:id/track',
      needsAuth: true,
      isSse: true,
      desc: 'Subscribe to Server-Sent Events (SSE) live tracking stream.'
    },
    {
      id: 'rider-location',
      method: 'POST',
      path: '/api/riders/{id}/location',
      label: '/api/riders/:id/location',
      needsAuth: true,
      desc: 'Update rider GPS coordinates in Redis GEO and broadcast SSE ETA updates.',
      body: JSON.stringify({ lat: 28.6139, lng: 77.2090 }, null, 2)
    },
    {
      id: 'rider-offers',
      method: 'GET',
      path: '/api/riders/{id}/offers',
      label: '/api/riders/:id/offers',
      needsAuth: true,
      desc: 'Exact evaluator contract: { "offers": [{ "offer_id", "order_id" }] }.'
    },
    {
      id: 'accept-offer',
      method: 'POST',
      path: '/api/riders/{id}/offers/{offerId}/accept',
      label: '/api/riders/:id/offers/:offerId/accept',
      needsAuth: true,
      desc: 'Atomically accept delivery offer within 30s TTL window.',
      body: ''
    },
    {
      id: 'payment-webhook',
      method: 'POST',
      path: '/api/payments/webhook',
      label: '/api/payments/webhook',
      needsAuth: false,
      isWebhook: true,
      desc: 'Raw-body HMAC-SHA256 verified payment webhook. Enter your signing secret locally below (never stored on server).',
      body: JSON.stringify({
        id: `evt_${Date.now()}`,
        type: 'payment.succeeded',
        data: { order_id: '', amount: 250.00 }
      }, null, 2)
    },
    {
      id: 'support-ask',
      method: 'POST',
      path: '/api/support/ask',
      label: '/api/support/ask',
      needsAuth: true,
      desc: 'Database-grounded AI support for a specific customer order.',
      body: JSON.stringify({ orderId: '', question: 'Where is my order and why is there any delay?' }, null, 2)
    },
    {
      id: 'eval-actors',
      method: 'POST',
      path: '/api/eval/actors',
      label: '/api/eval/actors',
      needsAuth: false,
      desc: 'Provision evaluation riders, restaurants, and customers (EVAL_MODE=true only).',
      body: JSON.stringify({
        riders: 3,
        restaurants: 1,
        customers: 2,
        near: { lat: 28.6139, lng: 77.2090 },
        rider_capacity: 2
      }, null, 2)
    }
  ];

  function skeletonGrid(count = 6) {
    return `<div class="kpi-grid">${Array.from({ length: count }, () => `
      <div class="kpi-card">
        <div class="skeleton" style="width:55%;height:12px"></div>
        <div class="skeleton" style="width:42%;height:28px;margin-top:6px"></div>
        <div class="skeleton" style="width:70%;height:11px;margin-top:4px"></div>
      </div>`).join('')}</div>`;
  }

  function adminGate(message) {
    return `
      <div class="card">
        <div class="state-panel">
          <span class="badge badge-amber">ADMIN ACCESS REQUIRED</span>
          <h3>Sign in as an Administrator</h3>
          <p>${esc(message || 'This operations view reads live PostgreSQL & Redis telemetry protected by ROLE_ADMIN JWT authorization.')}</p>
          <button class="btn btn-primary" data-open-auth="1">Sign In</button>
        </div>
      </div>`;
  }

  function errorPanel(err) {
    return `
      <div class="card">
        <div class="state-panel">
          <span class="badge badge-red">${esc(err.code || 'ERROR')}</span>
          <h3>Could not load live data</h3>
          <p>${esc(err.message || 'Unexpected API error')}</p>
          ${err.status === 401 || err.status === 403 ? '<button class="btn btn-primary" data-open-auth="1">Sign In</button>' : '<button class="btn btn-secondary" data-retry="1">Retry</button>'}
        </div>
      </div>`;
  }

  /* =========================================================
     A. OPERATIONS COMMAND CENTER
     ========================================================= */
  async function renderOverview(root) {
    if (!window.TomatoApi.isAdmin()) {
      root.innerHTML = adminGate('Sign in with an ADMIN JWT to view real-time orders, rider utilization, dispatch latency, and delivery success metrics.');
      return;
    }
    root.innerHTML = skeletonGrid(9);
    try {
      const [{ data: d }, { data: alerts }] = await Promise.all([
        window.TomatoApi.request('/api/ops/dashboard'),
        window.TomatoApi.request('/api/ops/notifications')
      ]);

      const totalOrders = Math.max(1, d.totalOrders || 0);
      const totalRiders = Math.max(1, d.totalRiders || 0);
      const statuses = d.ordersByStatus || {};

      root.innerHTML = `
        <div class="kpi-grid">
          ${kpi('Total Orders Today', d.totalOrdersToday ?? 0, `${d.totalOrders ?? 0} total in DB`, 'cyan')}
          ${kpi('Active Deliveries', d.activeDeliveries ?? 0, `${d.assignments?.active ?? 0} active assignments`, 'cyan')}
          ${kpi('Pending Dispatch', d.pendingDispatch ?? 0, `surge ${d.surgeMultiplier ?? 1}x`, 'orange')}
          ${kpi('Available Riders', d.availableRiders ?? 0, 'online with capacity', 'green')}
          ${kpi('Busy Riders', d.busyRiders ?? 0, 'carrying active orders', 'amber')}
          ${kpi('Offline Riders', d.offlineRiders ?? 0, 'heartbeat > 60s', 'neutral')}
          ${kpi('Avg Dispatch Time', d.avgDispatchTimeSeconds != null ? `${d.avgDispatchTimeSeconds}s` : 'N/A', 'READY -> ASSIGNED', 'cyan')}
          ${kpi('Avg Delivery ETA', d.avgDeliveryEtaMinutes != null ? `${d.avgDeliveryEtaMinutes} min` : 'N/A', 'Haversine live estimate', 'cyan')}
          ${kpi('Delivery Success Rate', d.deliverySuccessRatePercent != null ? `${d.deliverySuccessRatePercent}%` : 'N/A', 'delivered / (delivered + cancelled)', 'green')}
        </div>

        <div class="grid-2">
          <div class="card">
            <div class="card-head">
              <h2>Order Pipeline Breakdown</h2>
              <span class="mono-dim">${fmtTime(d.timestamp)}</span>
            </div>
            <div class="card-body">
              <div class="bar-list">
                ${Object.entries(statuses).map(([st, count]) => barRow(st, count, totalOrders, st === 'DELIVERED' ? 'green' : st === 'CANCELLED' ? 'orange' : st === 'PICKED_UP' ? '' : 'amber')).join('')}
              </div>
            </div>
          </div>

          <div class="card">
            <div class="card-head">
              <h2>Rider Fleet &amp; Dispatch Offers</h2>
              <span class="badge badge-cyan">SSE: ${d.activeSseSubscribers ?? 0}</span>
            </div>
            <div class="card-body" style="display:flex;flex-direction:column;gap:18px">
              <div class="bar-list">
                ${barRow('Available Riders', d.availableRiders ?? 0, totalRiders, 'green')}
                ${barRow('Busy Riders', d.busyRiders ?? 0, totalRiders, 'amber')}
                ${barRow('Offline Riders', d.offlineRiders ?? 0, totalRiders, 'slate')}
              </div>
              <div class="kv-grid">
                <div class="kv"><small>Pending Offers</small><strong>${d.offers?.pending ?? 0}</strong></div>
                <div class="kv"><small>Accepted Offers</small><strong>${d.offers?.accepted ?? 0}</strong></div>
                <div class="kv"><small>Expired Offers</small><strong>${d.offers?.expired ?? 0}</strong></div>
                <div class="kv"><small>Exhausted Events</small><strong>${d.dispatchEvents?.exhausted ?? 0}</strong></div>
              </div>
            </div>
          </div>
        </div>

        <div class="card">
          <div class="card-head">
            <h2>Recent Dispatch Activity</h2>
            <a href="#/dispatch" class="btn btn-secondary btn-sm">Open Dispatch Monitor</a>
          </div>
          <div class="table-wrap">
            ${alerts.length === 0 ? '<p class="empty-compact">No dispatch events recorded yet. Mark an order READY to trigger asynchronous dispatch.</p>' : `
              <table>
                <thead><tr><th>Status</th><th>Order ID</th><th>Detail</th><th>Timestamp</th></tr></thead>
                <tbody>
                  ${alerts.slice(0, 8).map((a) => `
                    <tr class="clickable" data-open-order="${esc(a.orderId)}">
                      <td><span class="badge ${badgeClassForStatus(a.title.replace('Dispatch ', ''))}">${esc(a.title.replace('Dispatch ', ''))}</span></td>
                      <td class="mono">${esc(shortId(a.orderId))}</td>
                      <td>${esc(a.detail)}</td>
                      <td class="mono-dim">${esc(fmtTime(a.timestamp))}</td>
                    </tr>`).join('')}
                </tbody>
              </table>`}
          </div>
        </div>`;
    } catch (err) {
      root.innerHTML = errorPanel(err);
    }
  }

  function kpi(label, value, meta, tone) {
    const dotColor = tone === 'green' ? 'var(--green)' : tone === 'orange' ? 'var(--orange-solid)' : tone === 'amber' ? 'var(--amber)' : tone === 'neutral' ? 'var(--text-muted)' : 'var(--cyan-solid)';
    return `
      <div class="kpi-card">
        <div class="kpi-label"><span>${esc(label)}</span><span class="legend-dot" style="background:${dotColor};margin:0"></span></div>
        <div class="kpi-value">${esc(value)}</div>
        <div class="kpi-meta">${esc(meta)}</div>
      </div>`;
  }

  function barRow(label, value, total, colorClass) {
    const pct = total > 0 ? Math.min(100, Math.round((value / total) * 100)) : 0;
    return `
      <div class="bar-row">
        <div class="bar-meta"><span>${esc(label)}</span><strong>${value} (${pct}%)</strong></div>
        <div class="bar-track"><div class="bar-fill ${colorClass}" style="width:${pct}%"></div></div>
      </div>`;
  }

  /* =========================================================
     B. LIVE DISPATCH MAP (Leaflet + Offline SVG Geo Fallback)
     ========================================================= */
  let activeLeafletMap = null;
  let mapMarkersLayer = null;

  async function renderMap(root, ctx) {
    if (!window.TomatoApi.isAdmin()) {
      root.innerHTML = adminGate('Live Dispatch Map displays real Redis GEO rider positions, restaurant locations, and active delivery coordinates.');
      return;
    }

    const filterStatus = ctx.mapFilter || '';
    root.innerHTML = `
      <div class="map-layout">
        <div class="card">
          <div class="card-head">
            <div class="toolbar">
              <h2>Fleet &amp; Delivery Map</h2>
              <select class="input" id="mapStatusFilter">
                <option value="" ${filterStatus === '' ? 'selected' : ''}>All Riders</option>
                <option value="ONLINE" ${filterStatus === 'ONLINE' ? 'selected' : ''}>Online</option>
                <option value="BUSY" ${filterStatus === 'BUSY' ? 'selected' : ''}>Busy</option>
                <option value="OFFLINE" ${filterStatus === 'OFFLINE' ? 'selected' : ''}>Offline</option>
              </select>
            </div>
            <div class="map-legend">
              <span><i class="legend-dot" style="background:var(--cyan-solid)"></i>Online</span>
              <span><i class="legend-dot" style="background:var(--amber)"></i>Busy</span>
              <span><i class="legend-dot" style="background:var(--text-muted)"></i>Offline</span>
              <span><i class="legend-dot" style="background:var(--orange-solid)"></i>Kitchen</span>
              <span><i class="legend-dot" style="background:var(--green)"></i>Dropoff</span>
            </div>
          </div>
          <div class="map-canvas" id="dispatchMapCanvas"></div>
        </div>

        <div class="card">
          <div class="card-head"><h3>Selected Entity</h3><span class="mono-dim" id="mapUpdatedAt">—</span></div>
          <div class="card-body" id="mapInspector">
            <p class="empty-compact">Select a rider, restaurant, or delivery marker to inspect live details.</p>
          </div>
          <div class="card-head" style="border-top:1px solid var(--border)"><h3>Geo Counts</h3></div>
          <div class="card-body" id="mapCounts"><p class="empty-compact">Loading…</p></div>
        </div>
      </div>`;

    const filterEl = document.getElementById('mapStatusFilter');
    filterEl.addEventListener('change', () => {
      ctx.mapFilter = filterEl.value;
      renderMap(root, ctx);
    });

    try {
      const { data } = await window.TomatoApi.request('/api/ops/map');
      const riders = (data.riders || []).filter((r) => !filterStatus || r.status === filterStatus);
      const restaurants = data.restaurants || [];
      const deliveries = data.activeDeliveries || [];

      document.getElementById('mapUpdatedAt').textContent = fmtTime(data.timestamp);
      document.getElementById('mapCounts').innerHTML = `
        <div class="kv-grid">
          <div class="kv"><small>Riders with GPS</small><strong>${riders.length}</strong></div>
          <div class="kv"><small>Restaurants</small><strong>${restaurants.length}</strong></div>
          <div class="kv"><small>Active Deliveries</small><strong>${deliveries.length}</strong></div>
          <div class="kv"><small>Auto-refresh</small><strong>5s live</strong></div>
        </div>`;

      const inspector = document.getElementById('mapInspector');
      const showRider = (r) => {
        inspector.innerHTML = `
          <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px">
            <strong>${esc(r.name)}</strong>
            <span class="badge ${badgeClassForStatus(r.status)}">${esc(r.status)}</span>
          </div>
          <div class="kv-grid">
            <div class="kv"><small>Rider ID</small><strong>${esc(shortId(r.id))}</strong></div>
            <div class="kv"><small>Capacity</small><strong>${r.activeOrders}/${r.capacity}</strong></div>
            <div class="kv"><small>Latitude</small><strong>${Number(r.lat).toFixed(5)}</strong></div>
            <div class="kv"><small>Longitude</small><strong>${Number(r.lng).toFixed(5)}</strong></div>
            <div class="kv"><small>Source</small><strong>${esc(r.locationSource)}</strong></div>
            <div class="kv"><small>Heartbeat</small><strong>${esc(fmtAgo(r.heartbeatAgeSeconds))}</strong></div>
          </div>`;
      };
      const showRestaurant = (rest) => {
        inspector.innerHTML = `
          <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px">
            <strong>${esc(rest.name)}</strong>
            <span class="badge ${rest.open ? 'badge-green' : 'badge-red'}">${rest.open ? 'OPEN' : 'CLOSED'}</span>
          </div>
          <p class="muted" style="margin:0 0 10px;font-size:12.5px">${esc(rest.address)}</p>
          <div class="kv-grid">
            <div class="kv"><small>Cuisine</small><strong>${esc(rest.cuisineType || '—')}</strong></div>
            <div class="kv"><small>Coords</small><strong>${rest.lat.toFixed(4)}, ${rest.lng.toFixed(4)}</strong></div>
          </div>`;
      };
      const showOrder = (ord) => {
        inspector.innerHTML = `
          <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px">
            <strong>Order ${esc(shortId(ord.orderId))}</strong>
            <span class="badge ${badgeClassForStatus(ord.status)}">${esc(ord.status)}</span>
          </div>
          <div class="kv-grid">
            <div class="kv"><small>Total</small><strong>${fmtCurrency(ord.total)}</strong></div>
            <div class="kv"><small>Payment</small><strong>${esc(ord.paymentStatus)}</strong></div>
            <div class="kv"><small>Coords</small><strong>${ord.lat.toFixed(4)}, ${ord.lng.toFixed(4)}</strong></div>
            <div class="kv"><small>Rider</small><strong>${esc(shortId(ord.riderId))}</strong></div>
          </div>
          <button class="btn btn-secondary btn-sm btn-block" style="margin-top:12px" data-open-order="${esc(ord.orderId)}">Open Order Timeline</button>`;
      };

      const canvas = document.getElementById('dispatchMapCanvas');
      if (typeof window.L !== 'undefined' && canvas) {
        if (activeLeafletMap) {
          activeLeafletMap.remove();
          activeLeafletMap = null;
        }
        const tileUrl = 'https://tile.openstreetmap.org/{z}/{x}/{y}.png';

        const centerLat = restaurants[0]?.lat ?? riders[0]?.lat ?? 28.6139;
        const centerLng = restaurants[0]?.lng ?? riders[0]?.lng ?? 77.2090;
        activeLeafletMap = window.L.map(canvas, { zoomControl: true }).setView([centerLat, centerLng], 13);
        window.L.tileLayer(tileUrl, {
          attribution: '&copy; <a href="https://www.openstreetmap.org/copyright" target="_blank" rel="noopener">OpenStreetMap</a> contributors',
          maxZoom: 19
        }).addTo(activeLeafletMap);

        mapMarkersLayer = window.L.layerGroup().addTo(activeLeafletMap);
        const bounds = [];
        const restById = new Map(restaurants.map((r) => [r.id, r]));
        const riderById = new Map(riders.map((r) => [r.id, r]));

        // Draw real active delivery route polylines (rider -> restaurant -> customer) when coords exist
        deliveries.forEach((ord) => {
          const rest = restById.get(ord.restaurantId);
          const rider = ord.riderId ? riderById.get(ord.riderId) : null;
          if (rider && rest && ord.status === 'READY') {
            window.L.polyline([[rider.lat, rider.lng], [rest.lat, rest.lng], [ord.lat, ord.lng]], {
              color: '#06b6d4', weight: 2, opacity: 0.65, dashArray: '6 5'
            }).addTo(mapMarkersLayer);
          } else if (rider && ord.status === 'PICKED_UP') {
            window.L.polyline([[rider.lat, rider.lng], [ord.lat, ord.lng]], {
              color: '#10b981', weight: 2.5, opacity: 0.8
            }).addTo(mapMarkersLayer);
          } else if (rest) {
            window.L.polyline([[rest.lat, rest.lng], [ord.lat, ord.lng]], {
              color: '#f97316', weight: 1.5, opacity: 0.4, dashArray: '4 6'
            }).addTo(mapMarkersLayer);
          }
        });

        restaurants.forEach((rest) => {
          bounds.push([rest.lat, rest.lng]);
          const m = window.L.circleMarker([rest.lat, rest.lng], {
            radius: 9, color: '#ffffff', weight: 2, fillColor: '#f97316', fillOpacity: 0.95
          }).addTo(mapMarkersLayer);
          m.on('click', () => showRestaurant(rest));
          m.bindTooltip(rest.name);
        });

        deliveries.forEach((ord) => {
          bounds.push([ord.lat, ord.lng]);
          const m = window.L.circleMarker([ord.lat, ord.lng], {
            radius: 7, color: '#ffffff', weight: 2, fillColor: '#10b981', fillOpacity: 0.95
          }).addTo(mapMarkersLayer);
          m.on('click', () => showOrder(ord));
          m.bindTooltip(`Delivery ${shortId(ord.orderId)} · ${ord.status}`);
        });

        riders.forEach((r) => {
          bounds.push([r.lat, r.lng]);
          const fill = r.status === 'ONLINE' ? '#06b6d4' : r.status === 'BUSY' ? '#f59e0b' : '#64748b';
          const m = window.L.circleMarker([r.lat, r.lng], {
            radius: 8, color: '#04111a', weight: 2, fillColor: fill, fillOpacity: 0.95
          }).addTo(mapMarkersLayer);
          m.on('click', () => showRider(r));
          m.bindTooltip(`${r.name} · ${r.status} (${r.activeOrders}/${r.capacity})`);
        });

        if (bounds.length > 1) {
          activeLeafletMap.fitBounds(bounds, { padding: [36, 36], maxZoom: 15 });
        }
      } else {
        renderSvgFallbackMap(canvas, riders, restaurants, deliveries, { showRider, showRestaurant, showOrder });
      }
    } catch (err) {
      document.getElementById('dispatchMapCanvas').innerHTML = `
        <div class="state-panel">
          <h3>Could not load live fleet map</h3>
          <p>${esc(err.message)}</p>
          <button class="btn btn-secondary btn-sm" id="mapRetryBtn">Retry</button>
        </div>`;
      const retryBtn = document.getElementById('mapRetryBtn');
      if (retryBtn) retryBtn.addEventListener('click', () => renderMap(root, ctx));
    }
  }

  function renderSvgFallbackMap(container, riders, restaurants, deliveries) {
    const allPts = [
      ...restaurants.map((r) => ({ lat: r.lat, lng: r.lng })),
      ...riders.map((r) => ({ lat: r.lat, lng: r.lng })),
      ...deliveries.map((o) => ({ lat: o.lat, lng: o.lng }))
    ];
    if (allPts.length === 0) {
      container.innerHTML = '<div class="state-panel"><h3>No GPS coordinates yet</h3><p>No riders or restaurants currently report coordinates.</p></div>';
      return;
    }
    const minLat = Math.min(...allPts.map((p) => p.lat)) - 0.01;
    const maxLat = Math.max(...allPts.map((p) => p.lat)) + 0.01;
    const minLng = Math.min(...allPts.map((p) => p.lng)) - 0.01;
    const maxLng = Math.max(...allPts.map((p) => p.lng)) + 0.01;
    const projX = (lng) => 40 + ((lng - minLng) / Math.max(0.0001, maxLng - minLng)) * 720;
    const projY = (lat) => 460 - ((lat - minLat) / Math.max(0.0001, maxLat - minLat)) * 420;

    container.innerHTML = `
      <svg class="map-svg-fallback" viewBox="0 0 800 500">
        <defs><pattern id="opsGrid" width="40" height="40" patternUnits="userSpaceOnUse"><path d="M 40 0 L 0 0 0 40" fill="none" stroke="rgba(148,163,184,0.14)" stroke-width="1"/></pattern></defs>
        <rect width="800" height="500" fill="url(#opsGrid)"/>
        ${restaurants.map((r) => `<circle cx="${projX(r.lng)}" cy="${projY(r.lat)}" r="8" fill="#f97316" stroke="#fff" stroke-width="2"><title>${esc(r.name)}</title></circle>`).join('')}
        ${deliveries.map((o) => `<circle cx="${projX(o.lng)}" cy="${projY(o.lat)}" r="7" fill="#10b981" stroke="#fff" stroke-width="2"><title>Order ${esc(shortId(o.orderId))}</title></circle>`).join('')}
        ${riders.map((r) => `<circle cx="${projX(r.lng)}" cy="${projY(r.lat)}" r="7" fill="${r.status === 'ONLINE' ? '#06b6d4' : r.status === 'BUSY' ? '#f59e0b' : '#64748b'}" stroke="#04111a" stroke-width="2"><title>${esc(r.name)} (${esc(r.status)})</title></circle>`).join('')}
      </svg>`;
  }

  /* =========================================================
     C. ORDER MANAGEMENT (Searchable, Filtered, Paginated)
     ========================================================= */
  async function renderOrders(root, ctx) {
    if (!window.TomatoApi.isAdmin()) {
      root.innerHTML = adminGate('Sign in as ADMIN for searchable, paginated order management and full status timelines.');
      return;
    }

    const q = ctx.ordersQuery || '';
    const st = ctx.ordersStatus || '';
    const pay = ctx.ordersPay || '';
    const page = ctx.ordersPage || 0;

    root.innerHTML = `
      <div class="card">
        <div class="card-head">
          <div class="toolbar" style="width:100%">
            <input class="input input-grow" id="ordSearch" placeholder="Search order ID, customer, restaurant, rider…" value="${esc(q)}" />
            <select class="input" id="ordStatus">
              <option value="">All Statuses</option>
              ${['PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED'].map((s) => `<option value="${s}" ${st === s ? 'selected' : ''}>${s}</option>`).join('')}
            </select>
            <select class="input" id="ordPay">
              <option value="">All Payments</option>
              ${['PENDING', 'SUCCEEDED', 'FAILED', 'REFUNDED'].map((s) => `<option value="${s}" ${pay === s ? 'selected' : ''}>${s}</option>`).join('')}
            </select>
            <button class="btn btn-primary" id="ordFilterBtn">Filter</button>
          </div>
        </div>
        <div class="table-wrap" id="ordersTableBox"><div style="padding:22px"><div class="skeleton" style="height:120px"></div></div></div>
        <div class="pagination" id="ordersPagination"></div>
      </div>`;

    const apply = () => {
      ctx.ordersQuery = document.getElementById('ordSearch').value.trim();
      ctx.ordersStatus = document.getElementById('ordStatus').value;
      ctx.ordersPay = document.getElementById('ordPay').value;
      ctx.ordersPage = 0;
      renderOrders(root, ctx);
    };
    document.getElementById('ordFilterBtn').addEventListener('click', apply);
    document.getElementById('ordSearch').addEventListener('keydown', (e) => { if (e.key === 'Enter') apply(); });

    try {
      const params = new URLSearchParams({ page: String(page), size: '15' });
      if (q) params.set('q', q);
      if (st) params.set('status', st);
      if (pay) params.set('paymentStatus', pay);
      const { data } = await window.TomatoApi.request(`/api/ops/orders?${params.toString()}`);

      const box = document.getElementById('ordersTableBox');
      if (!data.items || data.items.length === 0) {
        box.innerHTML = '<div class="state-panel"><h3>No orders match</h3><p>Place an order via the API Playground or clear active filters.</p></div>';
      } else {
        box.innerHTML = `
          <table>
            <thead>
              <tr><th>Order ID</th><th>Customer</th><th>Restaurant</th><th>Amount</th><th>Payment</th><th>Status</th><th>Rider</th><th>Created</th><th>ETA</th></tr>
            </thead>
            <tbody>
              ${data.items.map((o) => `
                <tr class="clickable" data-open-order="${esc(o.id)}">
                  <td class="mono">${esc(shortId(o.id))}</td>
                  <td>${esc(o.customerName)}</td>
                  <td>${esc(o.restaurantName)}</td>
                  <td class="mono">${fmtCurrency(o.total)}</td>
                  <td><span class="badge ${badgeClassForStatus(o.paymentStatus)}">${esc(o.paymentStatus)}</span></td>
                  <td><span class="badge ${badgeClassForStatus(o.status)}">${esc(o.status)}</span></td>
                  <td class="mono-dim">${esc(shortId(o.assignedRiderId))}</td>
                  <td class="mono-dim">${esc(fmtTime(o.createdAt))}</td>
                  <td class="mono">${o.etaMinutes != null ? `${o.etaMinutes}m` : '—'}</td>
                </tr>`).join('')}
            </tbody>
          </table>`;
      }

      document.getElementById('ordersPagination').innerHTML = `
        <span>Page ${data.page + 1} of ${Math.max(1, data.totalPages)} · ${data.total} orders</span>
        <div class="toolbar">
          <button class="btn btn-secondary btn-sm" id="ordPrev" ${data.page <= 0 ? 'disabled' : ''}>Prev</button>
          <button class="btn btn-secondary btn-sm" id="ordNext" ${data.page + 1 >= data.totalPages ? 'disabled' : ''}>Next</button>
        </div>`;
      const prev = document.getElementById('ordPrev');
      const next = document.getElementById('ordNext');
      if (prev) prev.addEventListener('click', () => { ctx.ordersPage = page - 1; renderOrders(root, ctx); });
      if (next) next.addEventListener('click', () => { ctx.ordersPage = page + 1; renderOrders(root, ctx); });
    } catch (err) {
      root.innerHTML = errorPanel(err);
    }
  }

  /* =========================================================
     D. RIDER MANAGEMENT
     ========================================================= */
  async function renderRiders(root, ctx) {
    if (!window.TomatoApi.isAdmin()) {
      root.innerHTML = adminGate('Sign in as ADMIN to inspect rider availability, live Redis GEO coordinates, capacity, and delivery totals.');
      return;
    }

    const q = ctx.ridersQuery || '';
    const st = ctx.ridersStatus || '';

    root.innerHTML = `
      <div class="card">
        <div class="card-head">
          <div class="toolbar" style="width:100%">
            <input class="input input-grow" id="ridSearch" placeholder="Search rider ID, name, email, vehicle…" value="${esc(q)}" />
            <select class="input" id="ridStatus">
              <option value="">All Statuses</option>
              <option value="ONLINE" ${st === 'ONLINE' ? 'selected' : ''}>ONLINE</option>
              <option value="BUSY" ${st === 'BUSY' ? 'selected' : ''}>BUSY</option>
              <option value="OFFLINE" ${st === 'OFFLINE' ? 'selected' : ''}>OFFLINE</option>
            </select>
            <button class="btn btn-primary" id="ridFilterBtn">Filter</button>
          </div>
        </div>
        <div class="table-wrap" id="ridersTableBox"><div style="padding:22px"><div class="skeleton" style="height:120px"></div></div></div>
      </div>`;

    const apply = () => {
      ctx.ridersQuery = document.getElementById('ridSearch').value.trim();
      ctx.ridersStatus = document.getElementById('ridStatus').value;
      renderRiders(root, ctx);
    };
    document.getElementById('ridFilterBtn').addEventListener('click', apply);
    document.getElementById('ridSearch').addEventListener('keydown', (e) => { if (e.key === 'Enter') apply(); });

    try {
      const params = new URLSearchParams();
      if (q) params.set('q', q);
      if (st) params.set('status', st);
      const { data: riders } = await window.TomatoApi.request(`/api/ops/riders?${params.toString()}`);

      const box = document.getElementById('ridersTableBox');
      if (!riders.length) {
        box.innerHTML = '<div class="state-panel"><h3>No riders found</h3><p>Adjust filters or register/provision riders via /api/eval/actors.</p></div>';
        return;
      }

      box.innerHTML = `
        <table>
          <thead><tr><th>Rider ID</th><th>Name</th><th>Status</th><th>GPS Location</th><th>Capacity</th><th>Active</th><th>Heartbeat</th><th>Total Deliveries</th></tr></thead>
          <tbody>
            ${riders.map((r) => `
              <tr class="clickable" data-rider-json='${esc(JSON.stringify(r))}'>
                <td class="mono">${esc(shortId(r.id))}</td>
                <td><strong>${esc(r.name)}</strong><br><small class="mono-dim">${esc(r.vehicleType)}</small></td>
                <td><span class="badge ${badgeClassForStatus(r.status)}">${esc(r.status)}</span></td>
                <td class="mono-dim">${r.lat != null ? `${r.lat.toFixed(4)}, ${r.lng.toFixed(4)} <small>(${esc(r.locationSource)})</small>` : 'Unavailable'}</td>
                <td class="mono">${r.capacity}</td>
                <td class="mono">${r.activeOrders} / ${r.capacity}</td>
                <td class="mono-dim">${esc(fmtAgo(r.heartbeatAgeSeconds))}</td>
                <td class="mono">${r.totalDeliveries}</td>
              </tr>`).join('')}
          </tbody>
        </table>`;

      box.querySelectorAll('[data-rider-json]').forEach((row) => {
        row.addEventListener('click', () => {
          const r = JSON.parse(row.getAttribute('data-rider-json'));
          ctx.openDrawer(`Rider: ${r.name}`, r.id, `
            <div style="display:flex;gap:8px;align-items:center">
              <span class="badge ${badgeClassForStatus(r.status)}">${esc(r.status)}</span>
              <span class="badge badge-neutral">${esc(r.vehicleType)}</span>
              <span class="badge badge-cyan">${esc(r.locationSource)}</span>
            </div>
            <div class="kv-grid">
              <div class="kv"><small>Active / Capacity</small><strong>${r.activeOrders} / ${r.capacity}</strong></div>
              <div class="kv"><small>Completed Deliveries</small><strong>${r.totalDeliveries}</strong></div>
              <div class="kv"><small>Latitude</small><strong>${r.lat != null ? r.lat.toFixed(5) : 'Unavailable'}</strong></div>
              <div class="kv"><small>Longitude</small><strong>${r.lng != null ? r.lng.toFixed(5) : 'Unavailable'}</strong></div>
              <div class="kv"><small>Last Seen</small><strong>${esc(fmtTime(r.lastSeenAt))}</strong></div>
              <div class="kv"><small>Heartbeat Age</small><strong>${esc(fmtAgo(r.heartbeatAgeSeconds))}</strong></div>
            </div>
            <div class="bar-row">
              <div class="bar-meta"><span>Capacity Utilization</span><strong>${Math.round((r.activeOrders / Math.max(1, r.capacity)) * 100)}%</strong></div>
              <div class="bar-track"><div class="bar-fill ${r.activeOrders >= r.capacity ? 'orange' : ''}" style="width:${Math.round((r.activeOrders / Math.max(1, r.capacity)) * 100)}%"></div></div>
            </div>`);
        });
      });
    } catch (err) {
      root.innerHTML = errorPanel(err);
    }
  }

  /* =========================================================
     E. CUSTOMER LIVE TRACKING (Real SSE with Auto-Reconnect)
     ========================================================= */
  let trackingSse = null;
  let trackingRetryTimer = null;

  function renderTracking(root, ctx) {
    const savedOrder = ctx.trackOrderId || '';
    const token = window.TomatoApi.getToken();

    root.innerHTML = `
      <div class="card">
        <div class="card-head">
          <h2>Live SSE Order Tracking</h2>
          <span class="badge badge-neutral" id="sseStateBadge">DISCONNECTED</span>
        </div>
        <div class="card-body">
          <div class="toolbar">
            <input class="input input-grow" id="trkOrderId" placeholder="Order UUID" value="${esc(savedOrder)}" />
            <input class="input input-grow" id="trkToken" type="password" placeholder="Customer or Admin JWT (defaults to active session)" value="${esc(token)}" />
            <button class="btn btn-primary" id="trkConnectBtn">Connect SSE</button>
            <button class="btn btn-secondary" id="trkStopBtn">Disconnect</button>
          </div>
        </div>
      </div>

      <div class="card">
        <div class="card-head"><h3>Delivery Progress</h3><span class="mono" id="trkEta">ETA: —</span></div>
        <div class="card-body" style="display:flex;flex-direction:column;gap:18px">
          <div class="stepper" id="trkStepper">
            ${['PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED'].map((s) => `<div class="step-node" data-step="${s}"><strong>${s.replace('_', ' ')}</strong></div>`).join('')}
          </div>
          <div class="kv-grid">
            <div class="kv"><small>Order ID</small><strong id="trkMetaOrder">—</strong></div>
            <div class="kv"><small>Current Status</small><strong id="trkMetaStatus">—</strong></div>
            <div class="kv"><small>Assigned Rider</small><strong id="trkMetaRider">—</strong></div>
            <div class="kv"><small>Live GPS (Redis GEO)</small><strong id="trkMetaGps">—</strong></div>
            <div class="kv"><small>Last Event</small><strong id="trkMetaTime">—</strong></div>
            <div class="kv"><small>Order Total</small><strong id="trkMetaTotal">—</strong></div>
          </div>
        </div>
      </div>

      <div class="card">
        <div class="card-head"><h3>Raw SSE Frame Log</h3></div>
        <div class="card-body"><pre class="code-box" id="trkLog">// Subscribe to GET /api/orders/{id}/track to stream real-time events</pre></div>
      </div>`;

    const badge = document.getElementById('sseStateBadge');
    const logBox = document.getElementById('trkLog');

    const updateStepper = (status) => {
      const stages = ['PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED'];
      const idx = stages.indexOf(status);
      document.querySelectorAll('#trkStepper .step-node').forEach((node, i) => {
        node.classList.remove('is-done', 'is-current');
        if (idx >= 0) {
          if (i < idx) node.classList.add('is-done');
          else if (i === idx) node.classList.add('is-current');
        }
      });
    };

    const closeStream = () => {
      if (trackingRetryTimer) { clearTimeout(trackingRetryTimer); trackingRetryTimer = null; }
      if (trackingSse) { trackingSse.close(); trackingSse = null; }
      badge.className = 'badge badge-neutral';
      badge.textContent = 'DISCONNECTED';
    };

    const connect = async (attempt = 0) => {
      const orderId = document.getElementById('trkOrderId').value.trim();
      const jwt = document.getElementById('trkToken').value.trim() || window.TomatoApi.getToken();
      if (!orderId || !jwt) {
        window.TomatoApp.toast('Provide Order UUID and Customer/Admin JWT', 'error');
        return;
      }
      ctx.trackOrderId = orderId;
      closeStream();

      try {
        const { data: ord } = await window.TomatoApi.request(`/api/orders/${encodeURIComponent(orderId)}`, { token: jwt });
        document.getElementById('trkMetaOrder').textContent = ord.id;
        document.getElementById('trkMetaTotal').textContent = fmtCurrency(ord.total);
        document.getElementById('trkMetaStatus').textContent = ord.status;
        document.getElementById('trkMetaRider').textContent = ord.assignedRiderId || 'Unassigned';
        updateStepper(ord.status);
      } catch (err) {
        logBox.textContent = `// Could not load order metadata: ${err.message}\n`;
      }

      badge.className = 'badge badge-amber';
      badge.textContent = 'CONNECTING…';
      const url = `/api/orders/${encodeURIComponent(orderId)}/track?token=${encodeURIComponent(jwt)}`;
      trackingSse = new EventSource(url);

      trackingSse.onopen = () => {
        badge.className = 'badge badge-green';
        badge.textContent = 'LIVE SSE';
      };

      trackingSse.addEventListener('tracking', (evt) => {
        try {
          const payload = JSON.parse(evt.data);
          updateStepper(payload.status);
          document.getElementById('trkMetaOrder').textContent = payload.orderId || orderId;
          document.getElementById('trkMetaStatus').textContent = payload.status || '—';
          document.getElementById('trkMetaRider').textContent = payload.riderId || 'Unassigned';
          document.getElementById('trkMetaGps').textContent = payload.lat != null ? `${payload.lat.toFixed(5)}, ${payload.lng.toFixed(5)}` : 'Unavailable';
          document.getElementById('trkEta').textContent = payload.etaMinutes != null ? `ETA: ${payload.etaMinutes} min` : 'ETA: Unavailable';
          document.getElementById('trkMetaTime').textContent = fmtTime(payload.timestamp);
          logBox.textContent += `${evt.data}\n`;
          logBox.scrollTop = logBox.scrollHeight;
        } catch {}
      });

      trackingSse.onerror = () => {
        if (trackingSse) { trackingSse.close(); trackingSse = null; }
        badge.className = 'badge badge-orange';
        badge.textContent = attempt < 3 ? 'RECONNECTING…' : 'DISCONNECTED';
        logBox.textContent += '// Connection interrupted.\n';
        if (attempt < 3) {
          trackingRetryTimer = setTimeout(() => connect(attempt + 1), 3000);
        }
      };
    };

    document.getElementById('trkConnectBtn').addEventListener('click', () => connect(0));
    document.getElementById('trkStopBtn').addEventListener('click', closeStream);
  }

  /* =========================================================
     F. DISPATCH MONITORING
     ========================================================= */
  async function renderDispatch(root, ctx) {
    if (!window.TomatoApi.isAdmin()) {
      root.innerHTML = adminGate('Sign in as ADMIN to inspect delivery offers, dispatch attempts, distances, and assignment latency.');
      return;
    }

    const offerFilter = ctx.dispatchFilter || '';
    root.innerHTML = skeletonGrid(4);

    try {
      const qs = offerFilter ? `?status=${encodeURIComponent(offerFilter)}` : '';
      const { data } = await window.TomatoApi.request(`/api/ops/dispatch${qs}`);
      const s = data.summary || {};

      root.innerHTML = `
        <div class="kpi-grid">
          ${kpi('Pending Offers', s.pending ?? 0, 'active 30s TTL', 'amber')}
          ${kpi('Accepted Offers', s.accepted ?? 0, 'atomically assigned', 'green')}
          ${kpi('Expired Offers', s.expired ?? 0, 'rotated to next rider', 'orange')}
          ${kpi('Exhausted Attempts', s.exhaustedEvents ?? 0, 'no eligible rider nearby', 'neutral')}
        </div>

        <div class="card">
          <div class="card-head">
            <h2>Delivery Offers &amp; Selection Reasons</h2>
            <select class="input" id="dspFilter">
              <option value="">All Offers</option>
              ${['PENDING', 'ACCEPTED', 'EXPIRED', 'REJECTED', 'CANCELLED'].map((st) => `<option value="${st}" ${offerFilter === st ? 'selected' : ''}>${st}</option>`).join('')}
            </select>
          </div>
          <div class="table-wrap">
            ${(!data.offers || data.offers.length === 0) ? '<p class="empty-compact">No delivery offers recorded yet.</p>' : `
              <table>
                <thead><tr><th>Offer</th><th>Order</th><th>Rider</th><th>Status</th><th>TTL Left</th><th>Distance</th><th>Surge</th><th>Reason</th><th>Offered</th></tr></thead>
                <tbody>
                  ${data.offers.map((o) => {
                    const ttlSec = o.status === 'PENDING' && o.expiresAt ? Math.max(0, Math.round((new Date(o.expiresAt).getTime() - Date.now()) / 1000)) : null;
                    return `
                    <tr class="clickable" data-open-order="${esc(o.orderId)}">
                      <td class="mono">${esc(shortId(o.id))}</td>
                      <td class="mono">${esc(shortId(o.orderId))}</td>
                      <td class="mono">${esc(shortId(o.riderId))}</td>
                      <td><span class="badge ${badgeClassForStatus(o.status)}">${esc(o.status)}</span></td>
                      <td class="mono" ${ttlSec != null ? `data-expires-at="${esc(o.expiresAt)}"` : ''}>${ttlSec != null ? `${ttlSec}s` : '—'}</td>
                      <td class="mono">${o.distanceKm != null ? `${o.distanceKm} km` : '—'}</td>
                      <td class="mono">${o.surgeScore != null ? `${o.surgeScore}x` : '—'}</td>
                      <td>${esc(o.reason)}</td>
                      <td class="mono-dim">${esc(fmtTime(o.offeredAt))}</td>
                    </tr>`;
                  }).join('')}
                </tbody>
              </table>`}
          </div>
        </div>

        <div class="grid-even">
          <div class="card">
            <div class="card-head"><h3>Assignment History</h3></div>
            <div class="table-wrap">
              ${(!data.assignments || data.assignments.length === 0) ? '<p class="empty-compact">No assignments yet.</p>' : `
                <table>
                  <thead><tr><th>Order</th><th>Rider</th><th>Status</th><th>Dispatch Latency</th></tr></thead>
                  <tbody>
                    ${data.assignments.map((a) => `
                      <tr class="clickable" data-open-order="${esc(a.orderId)}">
                        <td class="mono">${esc(shortId(a.orderId))}</td>
                        <td class="mono">${esc(shortId(a.riderId))}</td>
                        <td><span class="badge ${badgeClassForStatus(a.status)}">${esc(a.status)}</span></td>
                        <td class="mono">${a.processingTimeSeconds != null ? `${a.processingTimeSeconds}s` : '—'}</td>
                      </tr>`).join('')}
                  </tbody>
                </table>`}
            </div>
          </div>

          <div class="card">
            <div class="card-head"><h3>Dispatch Worker Attempts</h3></div>
            <div class="table-wrap">
              ${(!data.dispatchEvents || data.dispatchEvents.length === 0) ? '<p class="empty-compact">No dispatch events logged yet.</p>' : `
                <table>
                  <thead><tr><th>Order</th><th>Status</th><th>Reason</th><th>Time</th></tr></thead>
                  <tbody>
                    ${data.dispatchEvents.slice(0, 25).map((e) => `
                      <tr class="clickable" data-open-order="${esc(e.orderId)}">
                        <td class="mono">${esc(shortId(e.orderId))}</td>
                        <td><span class="badge ${badgeClassForStatus(e.status)}">${esc(e.status)}</span></td>
                        <td>${esc(e.reason)}</td>
                        <td class="mono-dim">${esc(fmtTime(e.createdAt))}</td>
                      </tr>`).join('')}
                  </tbody>
                </table>`}
            </div>
          </div>
        </div>`;

      document.getElementById('dspFilter').addEventListener('change', (e) => {
        ctx.dispatchFilter = e.target.value;
        renderDispatch(root, ctx);
      });
    } catch (err) {
      root.innerHTML = errorPanel(err);
    }
  }

  /* =========================================================
     G. API PLAYGROUND (All 10 Mandatory Endpoints)
     ========================================================= */
  let pgSse = null;

  function renderPlayground(root, ctx) {
    const selectedId = ctx.pgEndpointId || PLAYGROUND_ENDPOINTS[0].id;
    const ep = PLAYGROUND_ENDPOINTS.find((x) => x.id === selectedId) || PLAYGROUND_ENDPOINTS[0];

    root.innerHTML = `
      <div class="playground-layout">
        <div class="card">
          <div class="card-head"><h3>Required Endpoints</h3></div>
          <div class="endpoint-list">
            ${PLAYGROUND_ENDPOINTS.map((item) => `
              <button class="endpoint-item ${item.id === ep.id ? 'is-active' : ''}" data-pg-id="${item.id}">
                <span class="method-tag method-${item.method}">${item.method}</span>
                <span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${esc(item.label)}</span>
              </button>`).join('')}
          </div>
        </div>

        <div class="card">
          <div class="card-head">
            <div class="toolbar">
              <span class="method-tag method-${ep.method}">${ep.method}</span>
              <strong class="mono">${esc(ep.path)}</strong>
            </div>
            <span class="mono-dim" id="pgStatusMeta">Ready</span>
          </div>
          <div class="card-body" style="display:flex;flex-direction:column;gap:12px">
            <p class="muted" style="margin:0;font-size:12.5px">${esc(ep.desc)}</p>

            <label class="field">
              <span>Resolved Request Path</span>
              <input class="input mono" id="pgPath" value="${esc(ep.path)}" />
            </label>

            ${ep.needsAuth ? `
              <label class="field">
                <span>Bearer JWT Token</span>
                <input class="input mono" type="password" id="pgToken" value="${esc(window.TomatoApi.getToken())}" placeholder="Paste JWT or sign in" />
              </label>` : ''}

            ${ep.needsIdem ? `
              <label class="field">
                <span>Idempotency-Key Header</span>
                <input class="input mono" id="pgIdem" value="pg-${Date.now()}" />
              </label>` : ''}

            ${ep.isWebhook ? `
              <label class="field">
                <span>Webhook Signing Secret (local browser Web Crypto only — never exposed from server)</span>
                <input class="input mono" type="password" id="pgWebhookSecret" placeholder="Enter your configured PAYMENT_WEBHOOK_SECRET" />
              </label>` : ''}

            ${ep.method === 'POST' ? `
              <label class="field">
                <span>JSON Request Body</span>
                <textarea class="input" id="pgBody">${esc(ep.body || '')}</textarea>
              </label>` : ''}

            <div class="toolbar">
              <button class="btn btn-primary" id="pgSendBtn">${ep.isSse ? 'Open SSE Stream' : 'Send Request'}</button>
              ${ep.isSse ? '<button class="btn btn-secondary" id="pgCloseSseBtn">Close Stream</button>' : ''}
            </div>

            <div>
              <span class="mono-dim" style="display:block;margin-bottom:6px">Response</span>
              <pre class="code-box" id="pgOutput">// Actual JSON response will appear here</pre>
            </div>
          </div>
        </div>
      </div>`;

    root.querySelectorAll('[data-pg-id]').forEach((btn) => {
      btn.addEventListener('click', () => {
        if (pgSse) { pgSse.close(); pgSse = null; }
        ctx.pgEndpointId = btn.dataset.pgId;
        renderPlayground(root, ctx);
      });
    });

    document.getElementById('pgSendBtn').addEventListener('click', async () => {
      const path = document.getElementById('pgPath').value.trim();
      const out = document.getElementById('pgOutput');
      const meta = document.getElementById('pgStatusMeta');

      if (ep.isSse) {
        if (pgSse) pgSse.close();
        const jwt = (document.getElementById('pgToken')?.value || '').trim();
        out.textContent = `// Connecting SSE ${path}...\n`;
        pgSse = new EventSource(`${path}?token=${encodeURIComponent(jwt)}`);
        meta.textContent = 'SSE OPEN';
        pgSse.addEventListener('tracking', (evt) => { out.textContent += `${evt.data}\n`; });
        pgSse.onerror = () => { meta.textContent = 'SSE CLOSED'; out.textContent += '// Closed or unauthorized.\n'; pgSse.close(); pgSse = null; };
        return;
      }

      const headers = {};
      const token = (document.getElementById('pgToken')?.value || '').trim();
      if (ep.needsIdem) headers['Idempotency-Key'] = document.getElementById('pgIdem').value.trim();
      const rawBody = ep.method === 'POST' ? document.getElementById('pgBody').value : undefined;
      if (rawBody !== undefined) headers['Content-Type'] = 'application/json';

      if (ep.isWebhook) {
        const secret = document.getElementById('pgWebhookSecret').value;
        if (!secret) {
          out.textContent = '// Enter a webhook signing secret to generate X-Signature using HMAC-SHA256.';
          return;
        }
        const ts = Math.floor(Date.now() / 1000);
        headers['X-Signature'] = await window.TomatoApi.signWebhook(secret, ts, rawBody || '');
      }

      meta.textContent = 'Sending…';
      try {
        const res = await window.TomatoApi.request(path, {
          method: ep.method,
          token: ep.needsAuth ? token : '',
          headers,
          rawBody
        });
        meta.textContent = `HTTP ${res.status} · ${res.latencyMs}ms`;
        out.textContent = JSON.stringify(res.data, null, 2);
      } catch (err) {
        meta.textContent = `HTTP ${err.status || 'ERR'} · ${err.latencyMs || 0}ms`;
        out.textContent = typeof err.payload === 'string' ? err.payload : JSON.stringify(err.payload, null, 2);
      }
    });

    const closeBtn = document.getElementById('pgCloseSseBtn');
    if (closeBtn) closeBtn.addEventListener('click', () => {
      if (pgSse) { pgSse.close(); pgSse = null; document.getElementById('pgStatusMeta').textContent = 'SSE CLOSED'; }
    });
  }

  /* =========================================================
     H. AI OPERATIONS ASSISTANT
     ========================================================= */
  function renderAssistant(root, ctx) {
    const history = ctx.chatHistory || [];
    const formatSource = (src) => {
      if (src === 'greeting') return { label: 'Conversational', cls: 'badge-green' };
      if (src === 'openai') return { label: 'OpenAI + Tools', cls: 'badge-cyan' };
      if (src === 'deterministic-db-fallback') return { label: 'Verified DB Fallback', cls: 'badge-amber' };
      return { label: src || 'Status', cls: 'badge-neutral' };
    };

    root.innerHTML = `
      <div class="chat-layout">
        <div class="card" style="display:flex;flex-direction:column">
          <div class="card-head">
            <h2>AI Operations Assistant</h2>
            <div class="toolbar">
              <span class="badge badge-cyan">DB &amp; Tool Grounded</span>
              ${history.length > 0 ? '<button class="btn btn-secondary btn-sm" id="chatClearBtn">Clear Chat</button>' : ''}
            </div>
          </div>
          <div class="chat-messages" id="chatMessages">
            ${history.length === 0 ? `
              <div class="state-panel" style="padding:36px 12px">
                <h3>Ask grounded operational questions</h3>
                <p>Greetings respond naturally. Order and dispatch questions query real PostgreSQL &amp; Redis records via <code>POST /api/ops/assistant</code> (ADMIN) or <code>POST /api/support/ask</code>.</p>
              </div>` : history.map((m, idx) => {
                const badge = m.source ? formatSource(m.source) : null;
                return `
                <div class="chat-bubble ${m.role}">
                  <div class="chat-meta">
                    <strong>${m.role === 'user' ? 'You' : 'Tomato Live Assistant'}</strong>
                    ${badge ? `<span class="badge ${badge.cls}">${esc(badge.label)}</span>` : ''}
                    ${m.time ? `<span class="mono-dim" style="margin-left:auto">${esc(m.time)}</span>` : ''}
                  </div>
                  <div>${esc(m.text)}</div>
                  ${m.validationFallback ? '<div class="mono-dim" style="margin-top:6px;font-size:11px">Note: AI provider output contradicted verified order status and was replaced with the database template.</div>' : ''}
                  ${m.retryPrompt ? `<button class="btn btn-secondary btn-sm" style="margin-top:8px" data-retry-idx="${idx}">Retry</button>` : ''}
                  ${m.data && Object.keys(m.data).length > 0 ? `<details style="margin-top:8px"><summary class="mono-dim" style="cursor:pointer">Inspect verified tool data</summary><pre class="code-box" style="margin-top:6px;max-height:200px">${esc(JSON.stringify(m.data, null, 2))}</pre></details>` : ''}
                </div>`;
              }).join('')}
            ${ctx.chatPending ? `
              <div class="chat-bubble assistant">
                <div class="chat-meta"><strong>Tomato Live Assistant</strong><span class="badge badge-neutral">Checking</span></div>
                <div class="typing-indicator" aria-label="Assistant is typing"><span></span><span></span><span></span></div>
              </div>` : ''}
          </div>
          <div class="chat-composer">
            <input class="input" id="chatOrderId" style="width:200px" placeholder="Optional Order UUID" value="${esc(ctx.chatOrderId || '')}" />
            <input class="input input-grow" id="chatQuestion" placeholder="Say Hi, or ask about delayed orders, dispatch performance, or a specific order..." />
            <button class="btn btn-primary" id="chatSendBtn" ${ctx.chatPending ? 'disabled' : ''}>${ctx.chatPending ? 'Sending...' : 'Ask'}</button>
          </div>
        </div>

        <div class="card">
          <div class="card-head"><h3>Quick Prompts</h3></div>
          <div class="card-body" style="display:flex;flex-direction:column;gap:8px">
            ${[
              'Hi',
              'Kaise ho?',
              'Which orders are delayed?',
              'What is causing delivery delays?',
              'Summarize dispatch performance',
              'Where is my order?'
            ].map((p) => `<button class="prompt-chip" data-prompt="${esc(p)}">${esc(p)}</button>`).join('')}
          </div>
        </div>
      </div>`;

    const msgBox = document.getElementById('chatMessages');
    if (msgBox) msgBox.scrollTop = msgBox.scrollHeight;

    const send = async (overrideQ, overrideOid) => {
      if (ctx.chatPending) return;
      const q = (overrideQ !== undefined ? overrideQ : document.getElementById('chatQuestion').value).trim();
      const oid = (overrideOid !== undefined ? overrideOid : document.getElementById('chatOrderId').value).trim();
      if (!q) return;
      ctx.chatOrderId = oid;
      if (!window.TomatoApi.getToken()) {
        window.TomatoApp.toast('Please sign in first to query the assistant.', 'error');
        return;
      }

      const nowTime = new Date().toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
      history.push({ role: 'user', text: oid ? `[Order ${shortId(oid)}] ${q}` : q, time: nowTime });
      ctx.chatHistory = history;
      ctx.chatPending = true;
      renderAssistant(root, ctx);

      try {
        let res;
        if (window.TomatoApi.isAdmin()) {
          res = await window.TomatoApi.request('/api/ops/assistant', {
            method: 'POST',
            body: { question: q, orderId: oid || null }
          });
        } else {
          if (!oid) throw new Error('Customer role requires an Order UUID to query /api/support/ask.');
          res = await window.TomatoApi.request('/api/support/ask', {
            method: 'POST',
            body: { orderId: oid, question: q }
          });
        }
        history.push({
          role: 'assistant',
          text: res.data.answer,
          source: res.data.source,
          validationFallback: Boolean(res.data.validationFallback),
          data: res.data.data,
          time: new Date().toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
        });
      } catch (err) {
        history.push({
          role: 'assistant',
          text: `Error: ${err.message}`,
          source: err.code || 'ERROR',
          retryPrompt: { q, oid },
          time: new Date().toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
        });
      } finally {
        ctx.chatPending = false;
      }
      ctx.chatHistory = history;
      renderAssistant(root, ctx);
    };

    const clearBtn = document.getElementById('chatClearBtn');
    if (clearBtn) {
      clearBtn.addEventListener('click', () => {
        ctx.chatHistory = [];
        ctx.chatPending = false;
        renderAssistant(root, ctx);
      });
    }
    document.getElementById('chatSendBtn').addEventListener('click', () => send());
    document.getElementById('chatQuestion').addEventListener('keydown', (e) => { if (e.key === 'Enter') send(); });
    root.querySelectorAll('[data-prompt]').forEach((chip) => {
      chip.addEventListener('click', () => send(chip.dataset.prompt));
    });
    root.querySelectorAll('[data-retry-idx]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const entry = history[Number(btn.dataset.retryIdx)];
        if (entry && entry.retryPrompt) send(entry.retryPrompt.q, entry.retryPrompt.oid);
      });
    });
  }

  /* =========================================================
     I. SYSTEM HEALTH
     ========================================================= */
  async function renderHealth(root) {
    if (!window.TomatoApi.isAdmin()) {
      // Public non-sensitive fallback showing only /api/health
      try {
        const { data, latencyMs } = await window.TomatoApi.request('/api/health', { token: '' });
        root.innerHTML = `
          <div class="kpi-grid">
            ${kpi('Backend Health', data.status || 'UP', `latency ${latencyMs}ms`, 'green')}
          </div>
          ${adminGate('Detailed database, Redis, queue, and worker telemetry are restricted to ADMIN users.')}`;
      } catch (err) {
        root.innerHTML = errorPanel(err);
      }
      return;
    }

    root.innerHTML = skeletonGrid(6);
    try {
      const { data: h } = await window.TomatoApi.request('/api/ops/system-health');
      const db = h.database || {};
      const rd = h.redis || {};
      const q = h.queue || {};
      const w = h.worker || {};

      root.innerHTML = `
        <div class="kpi-grid">
          ${kpi('Overall Status', h.status || 'UNKNOWN', fmtTime(h.timestamp), h.status === 'UP' ? 'green' : 'orange')}
          ${kpi('PostgreSQL', db.status || 'UNKNOWN', db.latencyMs != null ? `${db.latencyMs}ms ping` : (db.error || '—'), db.status === 'UP' ? 'green' : 'orange')}
          ${kpi('Redis', rd.status || 'UNKNOWN', rd.latencyMs != null ? `${rd.latencyMs}ms PING` : (rd.mode || rd.error || '—'), rd.status === 'UP' ? 'green' : 'amber')}
          ${kpi('Redis Stream Queue', q.streamLength ?? 0, q.streamKey || '—', 'cyan')}
          ${kpi('Worker Processed', w.processedCount ?? 0, `errors: ${w.errorCount ?? 0}`, 'cyan')}
          ${kpi('Active SSE Clients', h.sse?.activeSubscribers ?? 0, 'open /track streams', 'green')}
        </div>

        <div class="grid-even">
          <div class="card">
            <div class="card-head"><h3>Dispatch Worker Activity</h3><span class="badge ${w.groupReady ? 'badge-green' : 'badge-amber'}">${w.groupReady ? 'GROUP READY' : 'STANDBY'}</span></div>
            <div class="card-body">
              <div class="kv-grid">
                <div class="kv"><small>Consumer Name</small><strong>${esc(w.consumerName || 'disabled')}</strong></div>
                <div class="kv"><small>Consumer Group</small><strong>${esc(w.consumerGroup || q.consumerGroup || '—')}</strong></div>
                <div class="kv"><small>Last Poll</small><strong>${esc(w.lastPollAt ? fmtTime(w.lastPollAt) : '—')}</strong></div>
                <div class="kv"><small>Last Error</small><strong>${esc(w.lastError || 'None')}</strong></div>
              </div>
            </div>
          </div>

          <div class="card">
            <div class="card-head"><h3>Recent Exhausted / Error Events</h3></div>
            <div class="table-wrap">
              ${(!h.recentErrors || h.recentErrors.length === 0) ? '<p class="empty-compact">No recent dispatch errors or exhausted events.</p>' : `
                <table>
                  <thead><tr><th>Status</th><th>Order</th><th>Message</th><th>Time</th></tr></thead>
                  <tbody>
                    ${h.recentErrors.map((e) => `
                      <tr class="clickable" data-open-order="${esc(e.orderId)}">
                        <td><span class="badge ${badgeClassForStatus(e.status)}">${esc(e.status)}</span></td>
                        <td class="mono">${esc(shortId(e.orderId))}</td>
                        <td>${esc(e.message)}</td>
                        <td class="mono-dim">${esc(fmtTime(e.createdAt))}</td>
                      </tr>`).join('')}
                  </tbody>
                </table>`}
            </div>
          </div>
        </div>`;
    } catch (err) {
      root.innerHTML = errorPanel(err);
    }
  }

  /* =========================================================
     ROLE WORKSPACES (CUSTOMER, RESTAURANT, RIDER)
     ========================================================= */
  let riderAutoPingTimer = null;

  function requireRole(roleName, description) {
    return `
      <div class="card">
        <div class="state-panel">
          <span class="badge badge-amber">${esc(roleName)} ACCOUNT REQUIRED</span>
          <h3>Sign in as a ${esc(roleName)}</h3>
          <p>${esc(description)}</p>
          <button class="btn btn-primary" data-open-auth="1">Sign In</button>
        </div>
      </div>`;
  }

  async function renderCustomerOrders(root, ctx) {
    const user = window.TomatoApi.getUser();
    if (!user || !window.TomatoApi.getToken() || user.role !== 'CUSTOMER') {
      root.innerHTML = requireRole('CUSTOMER', 'Sign in with a CUSTOMER account to browse restaurants, place real orders, track live SSE progress, and ask AI support.');
      return;
    }

    root.innerHTML = skeletonGrid(3);
    try {
      const [restRes, ordRes] = await Promise.all([
        window.TomatoApi.request('/api/restaurants'),
        window.TomatoApi.request('/api/orders')
      ]);
      const restaurants = (restRes.data || []).filter((r) => r.open !== false);
      const orders = ordRes.data || [];
      const selectedRestId = ctx.custSelectedRestId && restaurants.some((r) => r.id === ctx.custSelectedRestId)
        ? ctx.custSelectedRestId
        : (restaurants[0]?.id || '');
      ctx.custSelectedRestId = selectedRestId;

      let menu = [];
      if (selectedRestId) {
        const menuRes = await window.TomatoApi.request(`/api/restaurants/${encodeURIComponent(selectedRestId)}/menu`);
        menu = menuRes.data || [];
      }

      root.innerHTML = `
        <div class="kpi-grid">
          ${kpi('My Orders', orders.length, 'total placed', 'cyan')}
          ${kpi('Active Orders', orders.filter((o) => !['DELIVERED', 'CANCELLED'].includes(o.status)).length, 'in progress', 'amber')}
          ${kpi('Delivered', orders.filter((o) => o.status === 'DELIVERED').length, 'completed', 'green')}
        </div>

        <div class="grid-2">
          <div class="card">
            <div class="card-head">
              <h2>Place an Order</h2>
              <span class="badge badge-cyan">Server-Calculated Total</span>
            </div>
            <div class="card-body" style="display:flex;flex-direction:column;gap:12px">
              ${restaurants.length === 0 ? '<p class="empty-compact">No open restaurants available right now.</p>' : `
                <label class="field">
                  <span>Restaurant</span>
                  <select class="input" id="custRestSelect">
                    ${restaurants.map((r) => `<option value="${esc(r.id)}" ${r.id === selectedRestId ? 'selected' : ''}>${esc(r.name)} (${esc(r.cuisineType || 'Kitchen')})</option>`).join('')}
                  </select>
                </label>
                <label class="field">
                  <span>Menu Item</span>
                  <select class="input" id="custItemSelect">
                    ${menu.length === 0 ? '<option value="">No items available</option>' : menu.map((m) => `<option value="${esc(m.id)}">${esc(m.name)} — ${fmtCurrency(m.price)}</option>`).join('')}
                  </select>
                </label>
                <div class="toolbar">
                  <label class="field" style="width:110px">
                    <span>Quantity</span>
                    <input class="input" id="custQtyInput" type="number" min="1" max="20" value="1" />
                  </label>
                  <label class="field" style="flex:1">
                    <span>Delivery Address</span>
                    <input class="input" id="custAddrInput" placeholder="Connaught Place, New Delhi" value="Connaught Place, New Delhi" />
                  </label>
                </div>
                <button class="btn btn-primary" id="custPlaceOrderBtn" ${menu.length === 0 ? 'disabled' : ''}>Place Order</button>
                <small class="muted">Creates order with an automatic Idempotency-Key. Payment must be verified via signed webhook before the restaurant can accept.</small>
              `}
            </div>
          </div>

          <div class="card">
            <div class="card-head">
              <h2>My Orders</h2>
              <span class="mono-dim">${orders.length} records</span>
            </div>
            <div class="table-wrap">
              ${orders.length === 0 ? '<p class="empty-compact">No orders yet. Place your first order on the left.</p>' : `
                <table>
                  <thead><tr><th>Order</th><th>Status</th><th>Payment</th><th>Total</th><th>Actions</th></tr></thead>
                  <tbody>
                    ${orders.map((o) => `
                      <tr>
                        <td class="mono">${esc(shortId(o.id))}</td>
                        <td><span class="badge ${badgeClassForStatus(o.status)}">${esc(o.status)}</span></td>
                        <td><span class="badge ${badgeClassForStatus(o.paymentStatus)}">${esc(o.paymentStatus)}</span></td>
                        <td class="mono">${fmtCurrency(o.total)}</td>
                        <td style="white-space:nowrap;display:flex;gap:6px">
                          <button class="btn btn-secondary btn-sm" data-cust-track="${esc(o.id)}">Track Live</button>
                          <button class="btn btn-secondary btn-sm" data-cust-ask="${esc(o.id)}">Ask AI</button>
                          ${['PLACED', 'ACCEPTED'].includes(o.status) ? `<button class="btn btn-secondary btn-sm" data-cust-cancel="${esc(o.id)}">Cancel</button>` : ''}
                        </td>
                      </tr>`).join('')}
                  </tbody>
                </table>`}
            </div>
          </div>
        </div>`;

      const restSel = document.getElementById('custRestSelect');
      if (restSel) {
        restSel.addEventListener('change', () => {
          ctx.custSelectedRestId = restSel.value;
          renderCustomerOrders(root, ctx);
        });
      }

      const placeBtn = document.getElementById('custPlaceOrderBtn');
      if (placeBtn) {
        placeBtn.addEventListener('click', async () => {
          const itemId = document.getElementById('custItemSelect').value;
          const qty = Math.max(1, Number(document.getElementById('custQtyInput').value || 1));
          const addr = document.getElementById('custAddrInput').value.trim();
          if (!itemId) return;
          placeBtn.disabled = true;
          try {
            const idem = `web-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
            const { data } = await window.TomatoApi.request('/api/orders', {
              method: 'POST',
              headers: { 'Idempotency-Key': idem },
              body: {
                restaurantId: selectedRestId,
                items: [{ menuItemId: itemId, quantity: qty }],
                deliveryAddress: addr || undefined
              }
            });
            window.TomatoApp.toast(`Order ${shortId(data.id)} placed (${fmtCurrency(data.total)})`, 'success');
            renderCustomerOrders(root, ctx);
          } catch (err) {
            window.TomatoApp.toast(err.message, 'error');
            placeBtn.disabled = false;
          }
        });
      }

      root.querySelectorAll('[data-cust-track]').forEach((btn) => {
        btn.addEventListener('click', () => {
          ctx.trackOrderId = btn.dataset.custTrack;
          window.location.hash = '#/tracking';
        });
      });
      root.querySelectorAll('[data-cust-ask]').forEach((btn) => {
        btn.addEventListener('click', () => {
          ctx.chatOrderId = btn.dataset.custAsk;
          window.location.hash = '#/assistant';
        });
      });
      root.querySelectorAll('[data-cust-cancel]').forEach((btn) => {
        btn.addEventListener('click', async () => {
          try {
            await window.TomatoApi.request(`/api/orders/${encodeURIComponent(btn.dataset.custCancel)}/status`, {
              method: 'POST',
              body: { status: 'CANCELLED', reason: 'Cancelled by customer' }
            });
            window.TomatoApp.toast('Order cancelled', 'info');
            renderCustomerOrders(root, ctx);
          } catch (err) {
            window.TomatoApp.toast(err.message, 'error');
          }
        });
      });
    } catch (err) {
      root.innerHTML = errorPanel(err);
    }
  }

  async function renderKitchenQueue(root, ctx) {
    const user = window.TomatoApi.getUser();
    if (!user || !window.TomatoApi.getToken() || user.role !== 'RESTAURANT') {
      root.innerHTML = requireRole('RESTAURANT', 'Sign in with a RESTAURANT account to manage incoming orders, accept paid orders, mark orders READY for dispatch, and manage your menu.');
      return;
    }

    root.innerHTML = skeletonGrid(3);
    try {
      const ordRes = await window.TomatoApi.request('/api/orders');
      const orders = ordRes.data || [];
      let menu = [];
      if (user.actorId) {
        try {
          const menuRes = await window.TomatoApi.request(`/api/restaurants/${encodeURIComponent(user.actorId)}/menu`);
          menu = menuRes.data || [];
        } catch {}
      }

      root.innerHTML = `
        <div class="kpi-grid">
          ${kpi('Incoming (PLACED)', orders.filter((o) => o.status === 'PLACED').length, 'awaiting acceptance', 'amber')}
          ${kpi('Preparing (ACCEPTED)', orders.filter((o) => o.status === 'ACCEPTED').length, 'in kitchen', 'cyan')}
          ${kpi('Ready for Pickup', orders.filter((o) => o.status === 'READY').length, 'dispatched to riders', 'green')}
        </div>

        <div class="card">
          <div class="card-head">
            <h2>Kitchen Order Queue</h2>
            <span class="mono-dim">${orders.length} total</span>
          </div>
          <div class="table-wrap">
            ${orders.length === 0 ? '<p class="empty-compact">No incoming orders yet.</p>' : `
              <table>
                <thead><tr><th>Order</th><th>Status</th><th>Payment</th><th>Total</th><th>Placed</th><th>Actions</th></tr></thead>
                <tbody>
                  ${orders.map((o) => `
                    <tr>
                      <td class="mono">${esc(shortId(o.id))}</td>
                      <td><span class="badge ${badgeClassForStatus(o.status)}">${esc(o.status)}</span></td>
                      <td><span class="badge ${badgeClassForStatus(o.paymentStatus)}">${esc(o.paymentStatus)}</span></td>
                      <td class="mono">${fmtCurrency(o.total)}</td>
                      <td class="mono-dim">${esc(fmtTime(o.placedAt))}</td>
                      <td style="white-space:nowrap;display:flex;gap:6px">
                        ${o.status === 'PLACED' ? `<button class="btn btn-primary btn-sm" data-rest-status="ACCEPTED" data-oid="${esc(o.id)}" ${o.paymentStatus !== 'SUCCEEDED' ? 'title="Payment must be verified via webhook first"' : ''}>Accept</button>` : ''}
                        ${o.status === 'ACCEPTED' ? `<button class="btn btn-primary btn-sm" data-rest-status="READY" data-oid="${esc(o.id)}">Mark READY</button>` : ''}
                        ${['PLACED', 'ACCEPTED'].includes(o.status) ? `<button class="btn btn-secondary btn-sm" data-rest-status="CANCELLED" data-oid="${esc(o.id)}">Cancel</button>` : ''}
                      </td>
                    </tr>`).join('')}
                </tbody>
              </table>`}
          </div>
        </div>

        <div class="grid-2">
          <div class="card">
            <div class="card-head"><h3>Menu Items (${menu.length})</h3></div>
            <div class="table-wrap">
              ${menu.length === 0 ? '<p class="empty-compact">No menu items yet. Add one on the right.</p>' : `
                <table>
                  <thead><tr><th>Item</th><th>Price</th></tr></thead>
                  <tbody>${menu.map((m) => `<tr><td><strong>${esc(m.name)}</strong><br/><small class="muted">${esc(m.description || '')}</small></td><td class="mono">${fmtCurrency(m.price)}</td></tr>`).join('')}</tbody>
                </table>`}
            </div>
          </div>

          <div class="card">
            <div class="card-head"><h3>Add Menu Item</h3></div>
            <div class="card-body" style="display:flex;flex-direction:column;gap:10px">
              <input class="input" id="menuNameInput" placeholder="Item name (e.g. Paneer Tikka Bowl)" />
              <input class="input" id="menuDescInput" placeholder="Short description" />
              <input class="input" id="menuPriceInput" type="number" step="0.01" min="1" placeholder="Price (INR)" />
              <button class="btn btn-primary" id="menuAddBtn">Add Item</button>
            </div>
          </div>
        </div>`;

      root.querySelectorAll('[data-rest-status]').forEach((btn) => {
        btn.addEventListener('click', async () => {
          try {
            await window.TomatoApi.request(`/api/orders/${encodeURIComponent(btn.dataset.oid)}/status`, {
              method: 'POST',
              body: { status: btn.dataset.restStatus }
            });
            window.TomatoApp.toast(`Order marked ${btn.dataset.restStatus}`, 'success');
            renderKitchenQueue(root, ctx);
          } catch (err) {
            window.TomatoApp.toast(err.message, 'error');
          }
        });
      });

      const addBtn = document.getElementById('menuAddBtn');
      if (addBtn) {
        addBtn.addEventListener('click', async () => {
          const name = document.getElementById('menuNameInput').value.trim();
          const description = document.getElementById('menuDescInput').value.trim();
          const price = Number(document.getElementById('menuPriceInput').value);
          if (!name || !price || price <= 0) {
            window.TomatoApp.toast('Enter valid item name and price.', 'error');
            return;
          }
          try {
            await window.TomatoApi.request(`/api/restaurants/${encodeURIComponent(user.actorId)}/menu`, {
              method: 'POST',
              body: { name, description, price }
            });
            window.TomatoApp.toast(`Added "${name}" to menu`, 'success');
            renderKitchenQueue(root, ctx);
          } catch (err) {
            window.TomatoApp.toast(err.message, 'error');
          }
        });
      }
    } catch (err) {
      root.innerHTML = errorPanel(err);
    }
  }

  async function renderRiderConsole(root, ctx) {
    const user = window.TomatoApi.getUser();
    if (!user || !window.TomatoApi.getToken() || user.role !== 'RIDER') {
      root.innerHTML = requireRole('RIDER', 'Sign in with a RIDER account to publish live 5s GPS pings, accept delivery offers, and complete deliveries.');
      return;
    }

    root.innerHTML = skeletonGrid(3);
    try {
      const [offersRes, ordersRes] = await Promise.all([
        window.TomatoApi.request(`/api/riders/${encodeURIComponent(user.actorId)}/offers`),
        window.TomatoApi.request('/api/orders')
      ]);
      const offers = offersRes.data?.offers || [];
      const orders = ordersRes.data || [];
      const activeOrders = orders.filter((o) => !['DELIVERED', 'CANCELLED'].includes(o.status));
      const latVal = ctx.riderLat ?? 28.6139;
      const lngVal = ctx.riderLng ?? 77.2090;

      root.innerHTML = `
        <div class="kpi-grid">
          ${kpi('Pending Offers', offers.length, '30s accept window', offers.length > 0 ? 'amber' : 'cyan')}
          ${kpi('Active Deliveries', activeOrders.length, 'assigned to you', 'cyan')}
          ${kpi('Completed', orders.filter((o) => o.status === 'DELIVERED').length, 'delivered orders', 'green')}
        </div>

        <div class="card">
          <div class="card-head">
            <h2>Live GPS Heartbeat</h2>
            <span class="badge ${riderAutoPingTimer ? 'badge-green' : 'badge-neutral'}">${riderAutoPingTimer ? 'AUTO-PING 5S ON' : 'MANUAL'}</span>
          </div>
          <div class="card-body">
            <div class="toolbar">
              <input class="input" id="riderLatInput" type="number" step="0.0001" value="${esc(latVal)}" style="width:150px" placeholder="Latitude" />
              <input class="input" id="riderLngInput" type="number" step="0.0001" value="${esc(lngVal)}" style="width:150px" placeholder="Longitude" />
              <button class="btn btn-primary" id="riderPingBtn">Send GPS Ping</button>
              <button class="btn btn-secondary" id="riderAutoPingBtn">${riderAutoPingTimer ? 'Stop Auto-Ping' : 'Start Auto-Ping (5s)'}</button>
            </div>
            <small class="muted">Keep pings active within 60 seconds to remain ONLINE in Redis GEO and eligible for dispatch offers.</small>
          </div>
        </div>

        <div class="grid-2">
          <div class="card">
            <div class="card-head"><h3>Pending Offers</h3><span class="mono-dim">${offers.length} active</span></div>
            <div class="table-wrap">
              ${offers.length === 0 ? '<p class="empty-compact">No pending delivery offers right now. Send a GPS ping to stay online.</p>' : `
                <table>
                  <thead><tr><th>Offer ID</th><th>Order ID</th><th>Action</th></tr></thead>
                  <tbody>
                    ${offers.map((of) => `
                      <tr>
                        <td class="mono">${esc(shortId(of.offer_id))}</td>
                        <td class="mono">${esc(shortId(of.order_id))}</td>
                        <td><button class="btn btn-primary btn-sm" data-accept-offer="${esc(of.offer_id)}">Accept Offer</button></td>
                      </tr>`).join('')}
                  </tbody>
                </table>`}
            </div>
          </div>

          <div class="card">
            <div class="card-head"><h3>My Assigned Deliveries</h3></div>
            <div class="table-wrap">
              ${activeOrders.length === 0 ? '<p class="empty-compact">No active deliveries assigned yet.</p>' : `
                <table>
                  <thead><tr><th>Order</th><th>Status</th><th>Action</th></tr></thead>
                  <tbody>
                    ${activeOrders.map((o) => `
                      <tr>
                        <td class="mono">${esc(shortId(o.id))}</td>
                        <td><span class="badge ${badgeClassForStatus(o.status)}">${esc(o.status)}</span></td>
                        <td>
                          ${o.status === 'READY' ? `<button class="btn btn-primary btn-sm" data-rider-status="PICKED_UP" data-oid="${esc(o.id)}">Mark Picked Up</button>` : ''}
                          ${o.status === 'PICKED_UP' ? `<button class="btn btn-primary btn-sm" data-rider-status="DELIVERED" data-oid="${esc(o.id)}">Mark Delivered</button>` : ''}
                        </td>
                      </tr>`).join('')}
                  </tbody>
                </table>`}
            </div>
          </div>
        </div>`;

      const sendPing = async (silent) => {
        const cur = window.TomatoApi.getUser();
        if (!cur || !window.TomatoApi.getToken() || cur.role !== 'RIDER') {
          stopRiderAutoPing();
          return;
        }
        const lat = Number(document.getElementById('riderLatInput')?.value ?? ctx.riderLat ?? 28.6139);
        const lng = Number(document.getElementById('riderLngInput')?.value ?? ctx.riderLng ?? 77.2090);
        ctx.riderLat = lat;
        ctx.riderLng = lng;
        try {
          await window.TomatoApi.request(`/api/riders/${encodeURIComponent(cur.actorId)}/location`, {
            method: 'POST',
            body: { lat, lng }
          });
          if (!silent) window.TomatoApp.toast(`GPS ping sent (${lat.toFixed(4)}, ${lng.toFixed(4)})`, 'success');
        } catch (err) {
          if (!silent) window.TomatoApp.toast(err.message, 'error');
        }
      };

      document.getElementById('riderPingBtn').addEventListener('click', () => sendPing(false));
      document.getElementById('riderAutoPingBtn').addEventListener('click', () => {
        if (riderAutoPingTimer) {
          clearInterval(riderAutoPingTimer);
          riderAutoPingTimer = null;
          window.TomatoApp.toast('Auto-ping stopped', 'info');
        } else {
          sendPing(false);
          riderAutoPingTimer = setInterval(() => sendPing(true), 5000);
          window.TomatoApp.toast('Auto-ping started (every 5s)', 'success');
        }
        renderRiderConsole(root, ctx);
      });

      root.querySelectorAll('[data-accept-offer]').forEach((btn) => {
        btn.addEventListener('click', async () => {
          try {
            await window.TomatoApi.request(`/api/riders/${encodeURIComponent(user.actorId)}/offers/${encodeURIComponent(btn.dataset.acceptOffer)}/accept`, {
              method: 'POST'
            });
            window.TomatoApp.toast('Offer accepted! Order assigned to you.', 'success');
            renderRiderConsole(root, ctx);
          } catch (err) {
            window.TomatoApp.toast(err.message, 'error');
            renderRiderConsole(root, ctx);
          }
        });
      });

      root.querySelectorAll('[data-rider-status]').forEach((btn) => {
        btn.addEventListener('click', async () => {
          try {
            await window.TomatoApi.request(`/api/orders/${encodeURIComponent(btn.dataset.oid)}/status`, {
              method: 'POST',
              body: { status: btn.dataset.riderStatus }
            });
            window.TomatoApp.toast(`Order marked ${btn.dataset.riderStatus}`, 'success');
            renderRiderConsole(root, ctx);
          } catch (err) {
            window.TomatoApp.toast(err.message, 'error');
          }
        });
      });
    } catch (err) {
      root.innerHTML = errorPanel(err);
    }
  }

  function stopRiderAutoPing() {
    if (riderAutoPingTimer) {
      clearInterval(riderAutoPingTimer);
      riderAutoPingTimer = null;
    }
  }

  return {
    stopRiderAutoPing,
    renderCustomerOrders,
    renderKitchenQueue,
    renderRiderConsole,
    renderOverview,
    renderMap,
    renderOrders,
    renderRiders,
    renderTracking,
    renderDispatch,
    renderPlayground,
    renderAssistant,
    renderHealth
  };
})();
