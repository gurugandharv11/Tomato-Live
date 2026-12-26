#!/usr/bin/env node
/**
 * Tomato Live Load Simulator (LOCAL / STAGING ONLY — NEVER run against production!)
 * Drives the ACTUAL HTTP APIs — never touches the database directly.
 *
 * Usage:
 *   BASE_URL=http://localhost:8080 WEBHOOK_SECRET=whsec_aiopen_r2_test RIDERS=100 ORDERS=300 WINDOW_SEC=120 node scripts/simulate-dispatch.js
 */
'use strict';

const crypto = require('node:crypto');

const BASE_URL = (process.env.BASE_URL || 'http://localhost:8080').replace(/\/$/, '');
const WEBHOOK_SECRET = process.env.WEBHOOK_SECRET || 'whsec_aiopen_r2_test';
const NUM_RIDERS = Number(process.env.RIDERS || 100);
const NUM_ORDERS = Number(process.env.ORDERS || 300);
const RIDER_CAPACITY = Number(process.env.RIDER_CAPACITY || 2);
const WINDOW_SEC = Number(process.env.WINDOW_SEC || 120);
const NUM_RESTAURANTS = 10;
const NUM_CUSTOMERS = 25;

if (!BASE_URL.includes('localhost') && !BASE_URL.includes('127.0.0.1') && process.env.ALLOW_NON_LOCAL !== 'true') {
  console.error('Safety guard: refusing to run load simulator against non-local URL without ALLOW_NON_LOCAL=true.');
  process.exit(1);
}

const metrics = {
  ordersCreated: 0,
  ordersReady: 0,
  ordersRateLimited429: 0,
  ordersHttp500: 0,
  ordersFailedOther: 0,
  offersAccepted: 0,
  offersRejected: 0,
  offersExpiredSimulated: 0,
  ordersPickedUp: 0,
  ordersDelivered: 0,
  http429Total: 0,
  http500Total: 0,
  duplicateAssignmentViolations: 0,
  capacityViolations: 0,
  latenciesMs: [],
  dispatchTimesMs: [],
  orderReadyAtMs: new Map(),
  orderToRider: new Map(),
  riderActiveCount: new Map(),
  ridersUsed: new Set(),
};

function signWebhook(rawBody, tsSeconds) {
  const hmac = crypto.createHmac('sha256', WEBHOOK_SECRET);
  hmac.update(`${tsSeconds}.${rawBody}`);
  return `t=${tsSeconds},v1=${hmac.digest('hex')}`;
}

async function api(path, { method = 'GET', token, body, headers = {} } = {}) {
  const start = performance.now();
  const h = { ...headers };
  if (token) h.Authorization = `Bearer ${token}`;
  let payload;
  if (body !== undefined) {
    if (typeof body === 'string') {
      payload = body;
      if (!h['Content-Type']) h['Content-Type'] = 'application/json';
    } else {
      payload = JSON.stringify(body);
      h['Content-Type'] = 'application/json';
    }
  }
  const res = await fetch(`${BASE_URL}${path}`, { method, headers: h, body: payload });
  metrics.latenciesMs.push(performance.now() - start);
  if (res.status === 429) metrics.http429Total++;
  if (res.status >= 500) metrics.http500Total++;
  const text = await res.text();
  let json = null;
  try { json = JSON.parse(text); } catch {}
  return { status: res.status, json, text };
}

function percentile(arr, p) {
  if (!arr.length) return '0.0';
  const sorted = [...arr].sort((a, b) => a - b);
  const idx = Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1);
  return sorted[idx].toFixed(1);
}

function avg(arr) {
  if (!arr.length) return '0.0';
  return (arr.reduce((a, b) => a + b, 0) / arr.length).toFixed(1);
}

async function run() {
  console.log(`\nTomato Live Load Simulator starting against ${BASE_URL}`);
  console.log(`   Riders: ${NUM_RIDERS} (cap ${RIDER_CAPACITY}) | Orders: ${NUM_ORDERS} | Restaurants: ${NUM_RESTAURANTS} | Window: ${WINDOW_SEC}s\n`);

  const health = await api('/api/health');
  if (health.status !== 200) {
    console.error(`Backend health check failed (${health.status}). Start the server first.`);
    process.exit(1);
  }

  const actorsRes = await api('/api/eval/actors', {
    method: 'POST',
    body: {
      riders: NUM_RIDERS,
      restaurants: NUM_RESTAURANTS,
      customers: NUM_CUSTOMERS,
      near: { lat: 28.6139, lng: 77.2090 },
      rider_capacity: RIDER_CAPACITY,
    },
  });
  if (actorsRes.status !== 200) {
    console.error(`Eval actors failed (${actorsRes.status}): ${actorsRes.text}`);
    process.exit(1);
  }
  const { riders, restaurants, customers } = actorsRes.json;
  const riderById = new Map(riders.map((r) => [r.id, r]));
  riders.forEach((r) => metrics.riderActiveCount.set(r.id, 0));

  const menus = {};
  for (const rest of restaurants) {
    const m = await api(`/api/restaurants/${rest.id}/menu`);
    menus[rest.id] = m.json?.[0]?.id;
  }

  // Start 5-second moving rider GPS heartbeats
  let running = true;
  const moveTimer = setInterval(async () => {
    if (!running) return;
    await Promise.allSettled(
      riders.map((r, idx) =>
        api(`/api/riders/${r.id}/location`, {
          method: 'POST',
          token: r.token,
          body: {
            lat: 28.6139 + Math.sin(Date.now() / 10000 + idx) * 0.015,
            lng: 77.2090 + Math.cos(Date.now() / 10000 + idx) * 0.015,
          },
        })
      )
    );
  }, 5000);

  const runStartedAt = performance.now();
  const activeDeliveries = []; // { orderId, rider, acceptedAtMs }

  // Phase A: Create all orders -> signed webhook -> ACCEPTED -> READY
  console.log(`Creating ${NUM_ORDERS} orders (per-user authenticated rate limit test)...`);
  const orderBatchSize = 20;
  for (let i = 0; i < NUM_ORDERS; i += orderBatchSize) {
    const slice = Array.from({ length: Math.min(orderBatchSize, NUM_ORDERS - i) }, (_, k) => i + k);
    await Promise.all(
      slice.map(async (idx) => {
        const rest = restaurants[idx % restaurants.length];
        const cust = customers[idx % customers.length];
        const itemId = menus[rest.id];

        const orderRes = await api('/api/orders', {
          method: 'POST',
          token: cust.token,
          headers: { 'Idempotency-Key': `sim-${Date.now()}-${idx}` },
          body: {
            restaurantId: rest.id,
            items: [{ menuItemId: itemId, quantity: 1 }],
          },
        });
        if (orderRes.status === 429) { metrics.ordersRateLimited429++; return; }
        if (orderRes.status >= 500) { metrics.ordersHttp500++; return; }
        if (orderRes.status !== 201) { metrics.ordersFailedOther++; return; }

        metrics.ordersCreated++;
        const orderId = orderRes.json.id;
        const total = Number(orderRes.json.total);

        const ts = Math.floor(Date.now() / 1000);
        const rawWh = JSON.stringify({
          id: `sim_evt_${orderId}`,
          type: 'payment.succeeded',
          data: { order_id: orderId, amount: total },
        });
        await api('/api/payments/webhook', {
          method: 'POST',
          headers: { 'X-Signature': signWebhook(rawWh, ts) },
          body: rawWh,
        });

        await api(`/api/orders/${orderId}/status`, {
          method: 'POST',
          token: rest.token,
          body: { status: 'ACCEPTED' },
        });

        const readyRes = await api(`/api/orders/${orderId}/status`, {
          method: 'POST',
          token: rest.token,
          body: { status: 'READY' },
        });
        if (readyRes.status === 200) {
          metrics.ordersReady++;
          metrics.orderReadyAtMs.set(orderId, performance.now());
        }
      })
    );
  }

  // Phase B: Poll rider offers, accept, pick up, and deliver to free rider capacity within window
  console.log(`Polling offers & progressing deliveries for up to ${WINDOW_SEC}s...`);
  const endAt = runStartedAt + WINDOW_SEC * 1000;
  while (performance.now() < endAt && metrics.ordersDelivered < metrics.ordersReady) {
    // 1. Poll offers and accept
    await Promise.allSettled(
      riders.map(async (r) => {
        const offersRes = await api(`/api/riders/${r.id}/offers`, { token: r.token });
        const offers = offersRes.json?.offers || [];
        for (const offer of offers) {
          if (Math.random() < 0.05) {
            metrics.offersExpiredSimulated++;
            continue;
          }
          const acceptRes = await api(`/api/riders/${r.id}/offers/${offer.offer_id}/accept`, {
            method: 'POST',
            token: r.token,
          });
          if (acceptRes.status === 200) {
            metrics.offersAccepted++;
            metrics.ridersUsed.add(r.id);
            const readyAt = metrics.orderReadyAtMs.get(offer.order_id);
            if (readyAt) metrics.dispatchTimesMs.push(performance.now() - readyAt);

            const prevRider = metrics.orderToRider.get(offer.order_id);
            if (prevRider && prevRider !== r.id) metrics.duplicateAssignmentViolations++;
            metrics.orderToRider.set(offer.order_id, r.id);

            const active = (metrics.riderActiveCount.get(r.id) || 0) + 1;
            metrics.riderActiveCount.set(r.id, active);
            if (active > r.capacity) metrics.capacityViolations++;

            activeDeliveries.push({ orderId: offer.order_id, rider: r, state: 'ASSIGNED', at: performance.now() });
          } else {
            metrics.offersRejected++;
          }
        }
      })
    );

    // 2. Progress deliveries: ASSIGNED -> PICKED_UP -> DELIVERED (frees rider capacity realistically)
    const now = performance.now();
    const toProgress = activeDeliveries.filter((d) => d.state !== 'DELIVERED' && now - d.at >= 1200);
    await Promise.allSettled(
      toProgress.slice(0, 40).map(async (d) => {
        if (d.state === 'ASSIGNED') {
          const p = await api(`/api/orders/${d.orderId}/status`, {
            method: 'POST',
            token: d.rider.token,
            body: { status: 'PICKED_UP' },
          });
          if (p.status === 200) {
            d.state = 'PICKED_UP';
            d.at = performance.now();
            metrics.ordersPickedUp++;
          }
        } else if (d.state === 'PICKED_UP') {
          const del = await api(`/api/orders/${d.orderId}/status`, {
            method: 'POST',
            token: d.rider.token,
            body: { status: 'DELIVERED' },
          });
          if (del.status === 200) {
            d.state = 'DELIVERED';
            d.at = performance.now();
            metrics.ordersDelivered++;
            const cur = metrics.riderActiveCount.get(d.rider.id) || 0;
            metrics.riderActiveCount.set(d.rider.id, Math.max(0, cur - 1));
          }
        }
      })
    );

    await new Promise((res) => setTimeout(res, 1500));
  }

  running = false;
  clearInterval(moveTimer);

  const elapsedSec = ((performance.now() - runStartedAt) / 1000).toFixed(1);
  const pendingUnassigned = Math.max(0, metrics.ordersReady - metrics.orderToRider.size);
  const utilizationPct = ((metrics.ridersUsed.size / Math.max(1, riders.length)) * 100).toFixed(1);

  console.log('\n================ PHASE 2 LOAD SIMULATION REPORT ================');
  console.log(`Duration (s):                     ${elapsedSec}`);
  console.log(`Total HTTP Requests / Throughput: ${metrics.latenciesMs.length} (${(metrics.latenciesMs.length / Math.max(0.1, Number(elapsedSec))).toFixed(1)} req/s)`);
  console.log(`Orders Created:                   ${metrics.ordersCreated} / ${NUM_ORDERS}`);
  console.log(`Orders Dispatched (READY):        ${metrics.ordersReady}`);
  console.log(`Orders Assigned:                  ${metrics.orderToRider.size}`);
  console.log(`Orders Picked Up:                 ${metrics.ordersPickedUp}`);
  console.log(`Orders Delivered:                 ${metrics.ordersDelivered}`);
  console.log(`Pending / Stuck READY Orders:     ${pendingUnassigned}`);
  console.log(`Rejected / Contended Accepts:     ${metrics.offersRejected}`);
  console.log(`Offers Left to Timeout (~5%):     ${metrics.offersExpiredSimulated}`);
  console.log(`Duplicate Assignment Violations:  ${metrics.duplicateAssignmentViolations}`);
  console.log(`Rider Capacity Violations:        ${metrics.capacityViolations}`);
  console.log(`HTTP 429 (Total / Orders):        ${metrics.http429Total} / ${metrics.ordersRateLimited429}`);
  console.log(`HTTP 500 (Total / Orders):        ${metrics.http500Total} / ${metrics.ordersHttp500}`);
  console.log(`Latency p50 / p95 / p99 (ms):     ${percentile(metrics.latenciesMs, 50)} / ${percentile(metrics.latenciesMs, 95)} / ${percentile(metrics.latenciesMs, 99)}`);
  console.log(`Avg Dispatch-to-Accept Time (s):  ${(Number(avg(metrics.dispatchTimesMs)) / 1000).toFixed(2)}`);
  console.log(`Rider Utilization:                ${metrics.ridersUsed.size}/${riders.length} (${utilizationPct}%)`);
  console.log('================================================================\n');

  if (metrics.duplicateAssignmentViolations > 0 || metrics.capacityViolations > 0 || metrics.http500Total > 0) {
    process.exit(1);
  }
}

run().catch((err) => {
  console.error('Simulator crashed:', err);
  process.exit(1);
});
