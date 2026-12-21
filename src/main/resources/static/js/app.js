(() => {
  'use strict';

  const prefersReduced = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
  const topbar = document.getElementById('topbar');
  const progressBar = document.getElementById('scrollProgress');
  const heroStage = document.getElementById('heroStage');
  const dispatchStack = document.getElementById('dispatchStack');
  const depthCards = Array.from(document.querySelectorAll('.depth-card'));
  const heroRiderPuck = document.getElementById('heroRiderPuck');
  const heroRoute = document.getElementById('demoRoute');
  const heroEta = document.getElementById('heroEta');

  // Pointer tilt state
  let pointerX = 0;
  let pointerY = 0;
  let smoothX = 0;
  let smoothY = 0;
  let smoothScroll = window.scrollY;
  let targetScroll = window.scrollY;

  window.addEventListener('scroll', () => {
    targetScroll = window.scrollY;
  }, { passive: true });

  window.addEventListener('pointermove', (e) => {
    const nx = (e.clientX / window.innerWidth) * 2 - 1;
    const ny = (e.clientY / window.innerHeight) * 2 - 1;
    pointerX = Math.max(-1, Math.min(1, nx));
    pointerY = Math.max(-1, Math.min(1, ny));
  }, { passive: true });

  // Smooth 3D scroll + pointer parallax loop
  const routeLength = heroRoute ? heroRoute.getTotalLength() : 0;
  let rideProgress = 0.35;

  function animate(now) {
    smoothScroll += (targetScroll - smoothScroll) * 0.1;
    smoothX += (pointerX - smoothX) * 0.08;
    smoothY += (pointerY - smoothY) * 0.08;

    const maxScroll = Math.max(1, document.documentElement.scrollHeight - window.innerHeight);
    const ratio = Math.min(1, Math.max(0, smoothScroll / maxScroll));

    if (progressBar) {
      progressBar.style.width = `${(ratio * 100).toFixed(2)}%`;
    }
    if (topbar) {
      topbar.classList.toggle('scrolled', smoothScroll > 16);
    }

    if (!prefersReduced) {
      if (heroStage) {
        const scrollTiltX = 11 - Math.min(18, smoothScroll * 0.026);
        const scrollTiltY = -12 + Math.min(18, smoothScroll * 0.022);
        const rotX = scrollTiltX - smoothY * 5.5;
        const rotY = scrollTiltY + smoothX * 6.5;
        const liftY = smoothScroll * 0.07;
        heroStage.style.transform = `translate3d(0, ${liftY.toFixed(1)}px, 0) rotateX(${rotX.toFixed(2)}deg) rotateY(${rotY.toFixed(2)}deg)`;
      }

      if (dispatchStack) {
        const rect = dispatchStack.getBoundingClientRect();
        const centerOffset = (rect.top + rect.height / 2 - window.innerHeight / 2) / window.innerHeight;
        const rotX = 10 + centerOffset * 10 - smoothY * 3;
        const rotY = 8 - centerOffset * 8 + smoothX * 4;
        dispatchStack.style.transform = `rotateX(${rotX.toFixed(2)}deg) rotateY(${rotY.toFixed(2)}deg)`;
      }

      for (const card of depthCards) {
        const rect = card.getBoundingClientRect();
        const vh = window.innerHeight || 1;
        const norm = (rect.top + rect.height / 2 - vh / 2) / vh;
        const depth = Number(card.dataset.depth || 1);
        const translateY = Math.max(-22, Math.min(22, norm * (8 + depth * 3.5)));
        const rotX = Math.max(-4.5, Math.min(4.5, norm * 4));
        card.style.transform = `perspective(1100px) translate3d(0, ${translateY.toFixed(1)}px, 0) rotateX(${rotX.toFixed(2)}deg)`;
      }

      // Gentle ambient motion of hero showcase puck along illustrative SVG curve
      if (heroRoute && heroRiderPuck && routeLength > 0) {
        rideProgress = (Math.sin(now * 0.00042) + 1) * 0.5;
        const pt = heroRoute.getPointAtLength(rideProgress * routeLength);
        heroRiderPuck.setAttribute('transform', `translate(${pt.x.toFixed(1)}, ${pt.y.toFixed(1)})`);
        if (heroEta) {
          const mins = Math.max(2, Math.round(16 - rideProgress * 12));
          heroEta.textContent = `${mins} min`;
        }
      }
    }

    requestAnimationFrame(animate);
  }
  requestAnimationFrame(animate);

  // Live backend health check
  const healthPill = document.getElementById('healthPill');
  const healthText = document.getElementById('healthText');
  async function checkHealth() {
    try {
      const res = await fetch('/api/health');
      if (res.ok) {
        const data = await res.json();
        healthPill.classList.add('is-up');
        healthPill.classList.remove('is-down');
        healthText.textContent = `API ${data.status || 'UP'}`;
        return;
      }
    } catch (_) {}
    healthPill.classList.add('is-down');
    healthPill.classList.remove('is-up');
    healthText.textContent = 'API Offline';
  }
  checkHealth();

  // Workbench Tabs
  const tabs = document.querySelectorAll('.wb-tab');
  const panels = document.querySelectorAll('.wb-panel');
  tabs.forEach((tab) => {
    tab.addEventListener('click', () => {
      tabs.forEach((t) => t.classList.remove('is-active'));
      panels.forEach((p) => p.classList.remove('is-active'));
      tab.classList.add('is-active');
      const target = document.getElementById(`tab-${tab.dataset.tab}`);
      if (target) target.classList.add('is-active');
    });
  });

  // Load real restaurants
  const loadRestaurantsBtn = document.getElementById('loadRestaurantsBtn');
  const restaurantsList = document.getElementById('restaurantsList');
  if (loadRestaurantsBtn && restaurantsList) {
    loadRestaurantsBtn.addEventListener('click', async () => {
      restaurantsList.innerHTML = '<p class="empty-note">Loading kitchens...</p>';
      try {
        const res = await fetch('/api/restaurants');
        const list = await res.json();
        if (!Array.isArray(list) || list.length === 0) {
          restaurantsList.innerHTML = '<p class="empty-note">No restaurants seeded yet. Use Eval Actors or register a kitchen.</p>';
          return;
        }
        restaurantsList.innerHTML = list.map((r) => `
          <div class="rest-card">
            <h4>${escapeHtml(r.name)}</h4>
            <p>${escapeHtml(r.cuisineType || 'Kitchen')} · ${escapeHtml(r.address || '')}</p>
            <code>${escapeHtml(r.id)}</code>
          </div>
        `).join('');
      } catch (err) {
        restaurantsList.innerHTML = `<p class="empty-note">Request failed: ${escapeHtml(err.message)}</p>`;
      }
    });
  }

  // Provision evaluation actors
  const provisionEvalBtn = document.getElementById('provisionEvalBtn');
  const evalOutput = document.getElementById('evalOutput');
  if (provisionEvalBtn && evalOutput) {
    provisionEvalBtn.addEventListener('click', async () => {
      evalOutput.textContent = '// Calling POST /api/eval/actors ...';
      try {
        const res = await fetch('/api/eval/actors', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            riders: 3,
            restaurants: 1,
            customers: 2,
            near: { lat: 28.6139, lng: 77.2090 },
            rider_capacity: 2
          })
        });
        const data = await res.json();
        evalOutput.textContent = JSON.stringify(data, null, 2);
      } catch (err) {
        evalOutput.textContent = `// Error: ${err.message}`;
      }
    });
  }

  // SSE live tracker
  let sseSource = null;
  const connectSseBtn = document.getElementById('connectSseBtn');
  const disconnectSseBtn = document.getElementById('disconnectSseBtn');
  const sseOutput = document.getElementById('sseOutput');
  if (connectSseBtn && sseOutput) {
    connectSseBtn.addEventListener('click', () => {
      const orderId = document.getElementById('trackOrderId').value.trim();
      const token = document.getElementById('trackToken').value.trim();
      if (!orderId || !token) {
        sseOutput.textContent = '// Provide both Order UUID and JWT token.';
        return;
      }
      if (sseSource) sseSource.close();
      sseOutput.textContent = `// Opening SSE stream for order ${orderId} ...\n`;
      const url = `/api/orders/${encodeURIComponent(orderId)}/track?token=${encodeURIComponent(token)}`;
      sseSource = new EventSource(url);
      sseSource.addEventListener('tracking', (evt) => {
        sseOutput.textContent += `${evt.data}\n`;
        sseOutput.scrollTop = sseOutput.scrollHeight;
      });
      sseSource.onerror = () => {
        sseOutput.textContent += '// SSE stream closed or unauthorized.\n';
        sseSource.close();
        sseSource = null;
      };
    });
  }
  if (disconnectSseBtn) {
    disconnectSseBtn.addEventListener('click', () => {
      if (sseSource) {
        sseSource.close();
        sseSource = null;
        sseOutput.textContent += '// Disconnected by user.\n';
      }
    });
  }

  // AI Support console
  const askSupportBtn = document.getElementById('askSupportBtn');
  const supportOutput = document.getElementById('supportOutput');
  if (askSupportBtn && supportOutput) {
    askSupportBtn.addEventListener('click', async () => {
      const orderId = document.getElementById('supportOrderId').value.trim();
      const token = document.getElementById('supportToken').value.trim();
      const question = document.getElementById('supportQuestion').value.trim();
      if (!orderId || !token || !question) {
        supportOutput.textContent = '// Provide Order UUID, JWT token, and question.';
        return;
      }
      supportOutput.textContent = '// Querying POST /api/support/ask ...';
      try {
        const res = await fetch('/api/support/ask', {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            'Authorization': `Bearer ${token}`
          },
          body: JSON.stringify({ orderId, question })
        });
        const data = await res.json();
        supportOutput.textContent = JSON.stringify(data, null, 2);
      } catch (err) {
        supportOutput.textContent = `// Error: ${err.message}`;
      }
    });
  }

  function escapeHtml(value) {
    return String(value ?? '').replace(/[&<>"']/g, (ch) => ({
      '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
    })[ch]);
  }
})();
