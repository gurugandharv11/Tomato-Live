#!/usr/bin/env node
/**
 * Tomato Live Load Simulator
 * Drives the ACTUAL HTTP APIs — never touches the database directly.
 *
 * Usage:
 *   BASE_URL=http://localhost:8080 WEBHOOK_SECRET=whsec_aiopen_r2_test node scripts/simulate-dispatch.js
 *
 * Options (env vars):
 *   BASE_URL        default: http://localhost:8080
 *   WEBHOOK_SECRET  default: whsec_aiopen_r2_test
 *   RIDERS          default: 100
 *   ORDERS          default: 200
 *   RIDER_CAPACITY  default: 2
 */
'use strict';

const crypto = require('node:crypto');

const BASE_URL = (process.env.BASE_URL || 'http://localhost:8080').replace(/\/$/, '');
const WEBHOOK_SECRET = process.env.WEBHOOK_SECRET || 'whsec_aiopen_r2_test';
const NUM_RIDERS = Number(process.env.RIDERS || 100);
const NUM_ORDERS = Number(process.env.ORDERS || 200);
const RIDER_CAPACITY = Number(process.env.RIDER_CAPACITY || 2);
const NUM_RESTAURANTS = 5;
const NUM_CUSTOMERS = 25;

const metrics = {
  ordersCreated: 0,
  ordersReady: 0,
  ordersRateLimited: 0,
  ordersFailed: 0,
  offersAccepted: 0,
  offersRejected: 0,
  offersExpiredSimulated: 0,
  duplicateAssignmentViolations: 0,
  capacityViolations: 0,
  latenciesMs: [],
  orderToRider: new Map(),
  riderActiveCount: new Map(),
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
  const text = await res.text();
  let json = null;
  try { json = JSON.parse(text); } catch {}
  return { status: res.status, json, text };
}

function percentile(arr, p) {
  if (!arr.length) return 0;
  const sorted = [...arr].sort((a, b) => a - b);
  const idx = Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1);
  return sorted[idx].toFixed(1);
}

async function run() {
  console.log(`\nTomato Live Simulator starting against ${BASE_URL}`);
  console.log(`   Riders: ${NUM_RIDERS} (capacity ${RIDER_CAPACITY}) | Orders: ${NUM_ORDERS} | Restaurants: ${NUM_RESTAURANTS}\n`);

  const health = await api('/api/health');
  if (health.status !== 200) {
    console.error(`Backend health check failed (${health.status}). Start the server first.`);
    process.exit(1);
  }

  // 1. Provision actors via mandatory eval hook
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
  riders.forEach((r) => metrics.riderActiveCount.set(r.id, 0));

  // Fetch menu item IDs for each restaurant
  const menus = {};
  for (const rest of restaurants) {
    const m = await api(`/api/restaurants/${rest.id}/menu`);
    menus[rest.id] = m.json?.[0]?.id;
  }

  // 2. Start 5-second moving rider GPS heartbeats
  let running = true;
  const moveTimer = setInterval(async () => {
    if (!running) return;
    await Promise.allSettled(
      riders.slice(0, NUM_RIDERS).map((r, idx) =>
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
  // 3. Create orders -> signed payment webhook -> ACCEPTED -> READY
  console.log(`Creating ${NUM_ORDERS} orders and triggering async dispatch...`);
  const orderBatchSize = 20;
  for (let i = 0; i < NUM_ORDERS; i += orderBatchSize) {
    const slice = Array.from({ length: Math.min(orderBatchSize, NUM_ORDERS - i) }, (_, k) => i + k);
    await Promise.all(
      slice.map(async (idx) => {
        const rest = restaurants[idx % restaurants.length];
        const cust = customers[idx % customers.length];
        const simIp = `10.20.0.${(idx % NUM_CUSTOMERS) + 1}`;
        const itemId = menus[rest.id];

        const orderRes = await api('/api/orders', {
          method: 'POST',
          token: cust.token,
          headers: { 'Idempotency-Key': `sim-${Date.now()}-${idx}`, 'X-Forwarded-For': simIp },
          body: {
            restaurantId: rest.id,
            items: [{ menuItemId: itemId, quantity: 1 }],
          },
        });
        if (orderRes.status === 429) {
          metrics.ordersRateLimited++;
          return;
        }
        if (orderRes.status !== 201) {
          metrics.ordersFailed++;
          return;
        }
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
          headers: { 'X-Signature': signWebhook(rawWh, ts), 'X-Forwarded-For': simIp },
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
        if (readyRes.status === 200) metrics.ordersReady++;
      })
    );
  }

  // 4. Poll rider offers & simulate acceptances / intentional timeouts
  console.log('Polling rider offers and accepting assignments (30s window)...');
  const endAt = Date.now() + 30_000;
  while (Date.now() < endAt) {
    await Promise.allSettled(
      riders.map(async (r) => {
        const offersRes = await api(`/api/riders/${r.id}/offers`, { token: r.token });
        const offers = offersRes.json?.offers || [];
        for (const offer of offers) {
          // Intentionally let ~10% time out to exercise offer expiration & re-dispatch
          if (Math.random() < 0.1) {
            metrics.offersExpiredSimulated++;
            continue;
          }
          const acceptRes = await api(`/api/riders/${r.id}/offers/${offer.offer_id}/accept`, {
            method: 'POST',
            token: r.token,
          });
          if (acceptRes.status === 200) {
            metrics.offersAccepted++;
            const prevRider = metrics.orderToRider.get(offer.order_id);
            if (prevRider && prevRider !== r.id) {
              metrics.duplicateAssignmentViolations++;
            }
            metrics.orderToRider.set(offer.order_id, r.id);
            const active = (metrics.riderActiveCount.get(r.id) || 0) + 1;
            metrics.riderActiveCount.set(r.id, active);
            if (active > r.capacity) metrics.capacityViolations++;
          } else {
            metrics.offersRejected++;
          }
        }
      })
    );
    await new Promise((res) => setTimeout(res, 1500));
  }

  running = false;
  clearInterval(moveTimer);

  const elapsedSec = ((performance.now() - runStartedAt) / 1000).toFixed(1);
  console.log('\n================ SIMULATION REPORT ================');
  console.log(`Duration (s):                     ${elapsedSec}`);
  console.log(`Total HTTP Requests:              ${metrics.latenciesMs.length} (${(metrics.latenciesMs.length / Math.max(0.1, Number(elapsedSec))).toFixed(1)} req/s)`);
  console.log(`Orders Created:                   ${metrics.ordersCreated}`);
  console.log(`Orders Rate Limited (429):        ${metrics.ordersRateLimited}`);
  console.log(`Orders Failed (non-201/429):      ${metrics.ordersFailed}`);
  console.log(`Orders Marked READY:              ${metrics.ordersReady}`);
  console.log(`Successful Assignments:           ${metrics.offersAccepted}`);
  console.log(`Rejected/Contended Accepts:       ${metrics.offersRejected}`);
  console.log(`Offers Left to Timeout (~10%):    ${metrics.offersExpiredSimulated}`);
  console.log(`Duplicate Assignment Violations:  ${metrics.duplicateAssignmentViolations}`);
  console.log(`Rider Capacity Violations:        ${metrics.capacityViolations}`);
  console.log(`Latency p50 / p95 / p99 (ms):     ${percentile(metrics.latenciesMs, 50)} / ${percentile(metrics.latenciesMs, 95)} / ${percentile(metrics.latenciesMs, 99)}`);
  console.log('===================================================\n');

  if (metrics.duplicateAssignmentViolations > 0 || metrics.capacityViolations > 0) {
    process.exit(1);
  }
}

run().catch((err) => {
  console.error('Simulator crashed:', err);
  process.exit(1);
});
