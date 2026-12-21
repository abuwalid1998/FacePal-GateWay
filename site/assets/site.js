/* FacePal website (ADR-0065, ADR-0066). No dependencies.
   Sections marked data-pin map their scroll distance to steps, data-scrub to a value, data-run
   play once when seen. Pinned sections follow the scroll through a damped value, so a flick of
   the wheel glides instead of jumping. Under prefers-reduced-motion: reduce nothing is pinned or
   animated: the page shows every step and the final state of each figure. */
(() => {
  "use strict";

  const doc = document.documentElement;
  doc.classList.add("js");
  const reduced = window.matchMedia("(prefers-reduced-motion: reduce)");
  const motion = !reduced.matches;
  if (motion) doc.classList.add("motion");

  const SVG_NS = "http://www.w3.org/2000/svg";
  const $ = (s, r = document) => r.querySelector(s);
  const $$ = (s, r = document) => Array.from(r.querySelectorAll(s));
  const clamp = (v, lo = 0, hi = 1) => Math.min(hi, Math.max(lo, v));
  const lerp = (a, b, t) => a + (b - a) * t;
  const easeInOut = (t) => (t < 0.5 ? 4 * t * t * t : 1 - Math.pow(-2 * t + 2, 3) / 2);
  const easeOut = (t) => 1 - Math.pow(1 - t, 3);
  const smooth = (a, b, v) => { const t = clamp((v - a) / (b - a)); return t * t * (3 - 2 * t); };
  const barHeight = () => ($(".bar") ? $(".bar").offsetHeight : 0);

  /* ---------------- theme ---------------- */

  const THEME_KEY = "facepal-theme";
  const themeButton = $(".theme");
  const deviceDark = window.matchMedia("(prefers-color-scheme: dark)");
  const themeNames = { auto: "follows your device", light: "light", dark: "dark" };

  function setTheme(mode, save) {
    if (mode === "auto") delete doc.dataset.theme;
    else doc.dataset.theme = mode;
    themeButton.dataset.mode = mode;
    themeButton.setAttribute("aria-label", "Colour theme: " + themeNames[mode]);
    themeButton.title = "Colour theme: " + themeNames[mode];
    if (save) {
      try {
        if (mode === "auto") localStorage.removeItem(THEME_KEY);
        else localStorage.setItem(THEME_KEY, mode);
      } catch (e) { /* private mode: the choice lasts for this page only */ }
    }
    window.dispatchEvent(new Event("facepal-theme"));
  }

  let storedTheme = null;
  try { storedTheme = localStorage.getItem(THEME_KEY); } catch (e) { storedTheme = null; }
  setTheme(storedTheme === "light" || storedTheme === "dark" ? storedTheme : "auto", false);
  themeButton.addEventListener("click", () => {
    // The first press always changes what the reader sees.
    const order = deviceDark.matches ? ["auto", "light", "dark"] : ["auto", "dark", "light"];
    const next = order[(order.indexOf(themeButton.dataset.mode) + 1) % order.length];
    setTheme(next, true);
  });
  deviceDark.addEventListener("change", () => window.dispatchEvent(new Event("facepal-theme")));

  /* ---------------- menu and current section ---------------- */

  const menuButton = $(".menu");
  const menu = $("#menu");
  menuButton.addEventListener("click", () => {
    const open = menu.classList.toggle("open");
    menuButton.setAttribute("aria-expanded", String(open));
  });
  menu.addEventListener("click", (e) => {
    if (e.target.closest("a")) {
      menu.classList.remove("open");
      menuButton.setAttribute("aria-expanded", "false");
    }
  });

  /* In-page links glide to their section. Only links glide: scripts and the keyboard still jump. */
  if (motion) {
    document.addEventListener("click", (e) => {
      const a = e.target.closest("a[href^='#']");
      if (!a || e.defaultPrevented || e.button !== 0 || e.metaKey || e.ctrlKey || e.shiftKey) return;
      const target = document.getElementById(a.getAttribute("href").slice(1));
      if (!target) return;
      e.preventDefault();
      target.scrollIntoView({ behavior: "smooth", block: "start" });
      history.pushState(null, "", a.getAttribute("href"));
      if (!target.hasAttribute("tabindex")) target.setAttribute("tabindex", "-1");
      target.focus({ preventScroll: true });
    });
  }

  const navLinks = $$("#menu a");
  const navObserver = new IntersectionObserver((entries) => {
    for (const entry of entries) {
      if (!entry.isIntersecting) continue;
      for (const a of navLinks) a.classList.toggle("here", a.getAttribute("href") === "#" + entry.target.id);
    }
  }, { rootMargin: "-45% 0px -50% 0px" });
  for (const a of navLinks) {
    const target = document.getElementById(a.getAttribute("href").slice(1));
    if (target) navObserver.observe(target);
  }

  /* ---------------- reveal, play once, count up ---------------- */

  for (const group of $$("[data-run]")) {
    Array.from(group.children).forEach((child, i) => child.style.setProperty("--i", i));
  }
  for (const pre of $$(".code[data-type] code")) {
    pre.innerHTML = pre.innerHTML.split("\n")
      .map((line, i) => `<span class="ln" style="--i:${i}">${line || " "}</span>`).join("");
    pre.parentElement.setAttribute("data-run", "");
  }

  const formatCount = (value, decimals) =>
    value.toLocaleString("en-US", { minimumFractionDigits: decimals, maximumFractionDigits: decimals });

  function countUp(el) {
    const target = parseFloat(el.dataset.count);
    const decimals = parseInt(el.dataset.decimals || "0", 10);
    if (!motion || !(target > 0)) { el.textContent = formatCount(target, decimals); return; }
    const start = performance.now();
    const duration = 1400;
    const tick = (now) => {
      const t = clamp((now - start) / duration);
      el.textContent = formatCount(target * easeOut(t), decimals);
      if (t < 1) requestAnimationFrame(tick);
    };
    requestAnimationFrame(tick);
  }

  const seenObserver = new IntersectionObserver((entries) => {
    for (const entry of entries) {
      if (!entry.isIntersecting) continue;
      const el = entry.target;
      seenObserver.unobserve(el);
      if (el.hasAttribute("data-count")) countUp(el);
      if (el.classList.contains("reveal")) el.classList.add("seen");
      if (el.hasAttribute("data-run")) el.classList.add("run");
    }
  }, { rootMargin: "0px 0px -12% 0px", threshold: 0.12 });
  for (const el of $$(".reveal, [data-run], [data-count]")) {
    if (el.hasAttribute("data-count")) el.textContent = formatCount(parseFloat(el.dataset.count), parseInt(el.dataset.decimals || "0", 10));
    if (motion) seenObserver.observe(el);
    else el.classList.add("seen", "run");
  }

  /* ---------------- scroll loop ---------------- */

  /* Each handler returns true while it is still gliding towards where the scroll is; the loop
     keeps running until every handler has settled, then sleeps until the next scroll. */
  const onFrame = [];
  let queued = false;
  let lastTime = 0;
  function frame(now) {
    queued = false;
    const dt = lastTime ? Math.min(64, now - lastTime) : 16.7;
    lastTime = now;
    const vh = window.innerHeight;
    let moving = false;
    for (const fn of onFrame) if (fn(vh, dt)) moving = true;
    if (moving) requestFrame();
    else lastTime = 0;
  }
  function requestFrame() {
    if (!queued) { queued = true; requestAnimationFrame(frame); }
  }
  window.addEventListener("scroll", requestFrame, { passive: true });
  window.addEventListener("resize", requestFrame);

  /* A value that eases towards its target, the same speed at any frame rate. A long jump (a menu
     link, the end key) lands at once rather than replaying every step on the way. */
  function damped(rate = 0.16) {
    let value = null;
    return (target, dt) => {
      if (value === null || !motion || Math.abs(target - value) > 0.6) value = target;
      else value += (target - value) * (1 - Math.pow(1 - rate, dt / 16.7));
      if (Math.abs(target - value) < 0.0004) value = target;
      return value;
    };
  }

  const progressBar = $(".progress span");
  const progress = damped(0.2);
  onFrame.push((vh, dt) => {
    const max = document.documentElement.scrollHeight - vh;
    const target = max > 0 ? clamp(window.scrollY / max) : 0;
    const p = progress(target, dt);
    progressBar.style.setProperty("--p", p.toFixed(4));
    return p !== target;
  });

  /* The bar is see-through over the blue hero and turns solid once the hero has gone by. */
  const bar = $(".bar");
  const heroSection = $(".hero");
  const arc = $(".hero-arc");
  const arcY = damped(0.12);
  onFrame.push((vh, dt) => {
    const r = heroSection.getBoundingClientRect();
    const past = r.bottom <= barHeight() + 1;
    bar.classList.toggle("solid", past);
    heroSection.classList.toggle("past", window.scrollY > vh * 0.15);
    if (!motion || !arc) return false;
    const target = clamp(-r.top / Math.max(1, r.height));
    const p = arcY(target, dt);
    arc.style.setProperty("--arc-y", (p * vh * 0.35).toFixed(1) + "px");
    arc.style.setProperty("--arc-r", (p * -8).toFixed(2) + "deg");
    return p !== target;
  });

  /* How far a pinned section has scrolled: 0 when it sticks, 1 when it lets go. */
  function pinProgress(section, vh) {
    const r = section.getBoundingClientRect();
    const bar = barHeight();
    return clamp((bar - r.top) / Math.max(1, r.height - vh + bar));
  }
  /* Scroll so that a pinned section shows step i, part f of the way through it. */
  function scrollToStep(section, i, n, f) {
    const vh = window.innerHeight;
    const r = section.getBoundingClientRect();
    const bar = barHeight();
    const p = (i + f) / n;
    const topWanted = bar - p * (r.height - vh + bar);
    window.scrollTo({ top: window.scrollY + r.top - topWanted, behavior: "smooth" });
  }
  function addTicks(host, n) {
    const ticks = document.createElement("div");
    ticks.className = "ticks";
    ticks.setAttribute("aria-hidden", "true");
    for (let i = 0; i < n; i++) ticks.appendChild(document.createElement("i"));
    host.appendChild(ticks);
    const items = Array.from(ticks.children);
    /* pos runs from 0 to n: each tick fills while its step is shown. */
    return (pos) => items.forEach((t, k) => t.style.setProperty("--f", clamp(pos - k).toFixed(3)));
  }
  /* One step shown; those before it leave upwards, those after wait below. */
  function showStep(items, i) {
    items.forEach((li, k) => {
      li.classList.toggle("on", k === i);
      li.classList.toggle("gone", k < i);
    });
  }

  /* ---------------- the hero: a face's geometry becomes one signature ---------------- */

  function heroMesh() {
    const hero = $(".hero");
    const canvas = $(".mesh");
    const ctx = canvas.getContext("2d");
    if (!ctx) return;

    let seed = 7;
    const rand = () => { seed = (seed * 16807) % 2147483647; return (seed - 1) / 2147483646; };
    const face = [];
    const add = (x, y) => face.push([x, y]);
    for (let i = 0; i < 30; i++) {
      const a = (i / 30) * Math.PI * 2;
      const s = Math.sin(a);
      add(0.68 * Math.cos(a) * (1 - 0.24 * Math.max(0, s)), 0.92 * s);
    }
    for (const side of [-1, 1]) {
      for (let i = 0; i < 8; i++) {
        const a = (i / 8) * Math.PI * 2;
        add(side * 0.27 + 0.12 * Math.cos(a), -0.12 + 0.055 * Math.sin(a));
      }
      for (let i = 0; i < 5; i++) {
        const u = i / 4;
        add(side * (0.13 + 0.3 * u), -0.3 - 0.05 * Math.sin(u * Math.PI));
      }
    }
    [[0, -0.06], [0, 0.04], [0, 0.13], [-0.07, 0.2], [0.07, 0.2], [0, 0.22]].forEach(([x, y]) => add(x, y));
    for (let i = 0; i < 6; i++) {
      const x = -0.22 + (0.44 * i) / 5;
      const k = 1 - Math.pow(x / 0.22, 2);
      add(x, 0.43 - 0.015 * k);
      if (i > 0 && i < 5) add(x, 0.45 + 0.06 * k);
    }
    let guard = 0;
    while (face.length < 112 && guard++ < 5000) {
      const x = (rand() * 2 - 1) * 0.62;
      const y = (rand() * 2 - 1) * 0.86;
      if ((x * x) / 0.36 + (y * y) / 0.74 > 1) continue;
      if (face.some(([px, py]) => Math.hypot(px - x, py - y) < 0.085)) continue;
      add(x, y);
    }

    const edges = [];
    const seen = new Set();
    face.forEach(([x, y], i) => {
      face.map(([px, py], j) => [Math.hypot(px - x, py - y), j])
        .sort((a, b) => a[0] - b[0]).slice(1, 4)
        .forEach(([, j]) => {
          const key = i < j ? i + "-" + j : j + "-" + i;
          if (!seen.has(key)) { seen.add(key); edges.push([i, j]); }
        });
    });

    const n = face.length;
    const cols = 16;
    const rows = Math.ceil(n / cols);
    const order = face.map((p, i) => i).sort((a, b) => face[a][1] - face[b][1] || face[a][0] - face[b][0]);
    const grid = new Array(n);
    order.forEach((pointIndex, k) => {
      const r = Math.floor(k / cols);
      const c = k % cols;
      grid[pointIndex] = [(c - (cols - 1) / 2) * 0.105, (r - (rows - 1) / 2) * 0.12 - 0.12];
    });
    const bits = face.map(() => rand() > 0.5);
    const scatter = face.map(() => { const a = rand() * Math.PI * 2; const d = 1.2 + rand() * 0.8; return [Math.cos(a) * d, Math.sin(a) * d]; });

    const b64url = (s) => btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
    const jwsLines = [
      b64url('{"alg":"ES256","typ":"facepal-approval+jws"}') + ".",
      b64url('{"request_id":"pr_7Hq2","amount":"87.50","currency":"ILS",') + "…",
    ];

    // The hero is the brand's blue in both themes, so the mesh is drawn in white and ice blue.
    const colours = { teal: "rgba(255,255,255,0.95)", olive: "#9be7ff", muted: "rgba(255,255,255,0.78)" };

    let width = 0;
    let height = 0;
    let dpr = 1;
    const resize = () => {
      dpr = Math.min(2, window.devicePixelRatio || 1);
      width = canvas.clientWidth;
      height = canvas.clientHeight;
      canvas.width = Math.round(width * dpr);
      canvas.height = Math.round(height * dpr);
    };
    resize();

    const born = performance.now();
    let morph = 0;
    let visible = true;

    /* The face turns to look at the pointer, its points step aside from it, and a tap sends a
       pulse through the mesh. Pointer values ease, so the face turns rather than snaps. */
    const look = { x: 0, y: 0, tx: 0, ty: 0, px: -1e4, py: -1e4, near: 0, tnear: 0 };
    const pulses = [];
    const stage = $(".hero-stage");
    const toCanvas = (e) => {
      const r = canvas.getBoundingClientRect();
      return [e.clientX - r.left, e.clientY - r.top, r];
    };
    if (motion) {
      stage.addEventListener("pointermove", (e) => {
        const [x, y, r] = toCanvas(e);
        look.tx = clamp((x - r.width / 2) / (r.width / 2), -1.4, 1.4);
        look.ty = clamp((y - r.height / 2) / (r.height / 2), -1.4, 1.4);
        look.px = x;
        look.py = y;
        look.tnear = 1;
      }, { passive: true });
      stage.addEventListener("pointerleave", () => { look.tx = 0; look.ty = 0; look.tnear = 0; });
      stage.addEventListener("pointerdown", (e) => {
        if (e.target.closest("a, button")) return;
        const [x, y] = toCanvas(e);
        pulses.push({ x, y, born: performance.now() });
        if (pulses.length > 4) pulses.shift();
      });
    }

    function draw(now) {
      if (!width || !height) return;
      const intro = motion ? easeInOut(clamp((now - born) / 1700)) : 1;
      const t = easeInOut(morph);
      const time = motion ? now / 1000 : 0;
      const unit = Math.min(width, height * 1.05) * 0.42;
      const cx = width / 2;
      const cy = height / 2;
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
      ctx.clearRect(0, 0, width, height);

      look.x += (look.tx - look.x) * 0.07;
      look.y += (look.ty - look.y) * 0.07;
      look.near += (look.tnear - look.near) * 0.08;
      const yaw = look.x * 0.42 * (1 - t);
      const pitch = look.y * 0.3 * (1 - t);
      const cosY = Math.cos(yaw), sinY = Math.sin(yaw), cosP = Math.cos(pitch), sinP = Math.sin(pitch);
      while (pulses.length && now - pulses[0].born > 1400) pulses.shift();

      const pos = face.map(([fx, fy], i) => {
        const breathe = motion ? Math.sin(time * 1.3 + fx * 3) * 0.006 * (1 - t) : 0;
        // The face is a shallow dome: turning it moves near points more than far ones.
        const z = 0.42 * Math.sqrt(Math.max(0, 1 - (fx / 0.7) ** 2 - (fy / 0.95) ** 2));
        const rx = fx * cosY + z * sinY;
        const rz = -fx * sinY + z * cosY;
        const ry = fy * cosP - rz * sinP;
        let x = lerp(scatter[i][0], rx, intro);
        let y = lerp(scatter[i][1], ry + breathe, intro);
        x = lerp(x, grid[i][0], t);
        y = lerp(y, grid[i][1], t);
        let sx = cx + x * unit;
        let sy = cy + y * unit;
        // Points step aside from the pointer, and ride out on a tap's pulse.
        const dx = sx - look.px, dy = sy - look.py;
        const d = Math.hypot(dx, dy) || 1;
        const push = look.near * (1 - t) * 26 * Math.max(0, 1 - d / 120) ** 2;
        sx += (dx / d) * push;
        sy += (dy / d) * push;
        for (const pulse of pulses) {
          const age = (now - pulse.born) / 1400;
          const px = sx - pulse.x, py = sy - pulse.y;
          const pd = Math.hypot(px, py) || 1;
          const wave = Math.exp(-(((pd - age * unit * 1.6) / 22) ** 2)) * (1 - age) * 16;
          sx += (px / pd) * wave;
          sy += (py / pd) * wave;
        }
        return [sx, sy];
      });

      const lineAlpha = 0.55 * clamp(1 - t * 1.7) * intro;
      if (lineAlpha > 0.01) {
        ctx.strokeStyle = colours.teal;
        ctx.globalAlpha = lineAlpha;
        ctx.lineWidth = 1;
        ctx.beginPath();
        for (const [a, b] of edges) { ctx.moveTo(pos[a][0], pos[a][1]); ctx.lineTo(pos[b][0], pos[b][1]); }
        ctx.stroke();
      }

      const scanY = cy + (Math.sin(time * 0.9) * 0.95) * unit;
      if (motion && t < 0.9) {
        ctx.globalAlpha = 0.35 * (1 - t) * intro;
        ctx.strokeStyle = colours.olive;
        ctx.lineWidth = 2;
        ctx.beginPath();
        ctx.moveTo(cx - unit * 0.8, scanY);
        ctx.lineTo(cx + unit * 0.8, scanY);
        ctx.stroke();
      }

      for (let i = 0; i < n; i++) {
        const [x, y] = pos[i];
        const near = motion ? clamp(1 - Math.abs(y - scanY) / 26) * (1 - t) : 0;
        const r = 1.8 + 1.4 * t + 1.6 * near;
        ctx.globalAlpha = intro;
        ctx.beginPath();
        ctx.arc(x, y, r, 0, Math.PI * 2);
        if (t > 0.55 && !bits[i]) {
          ctx.strokeStyle = colours.teal;
          ctx.lineWidth = 1.5;
          ctx.stroke();
        } else {
          ctx.fillStyle = near > 0.3 ? colours.olive : colours.teal;
          ctx.fill();
        }
      }

      if (t > 0.5) {
        const a = smooth(0.5, 0.95, t);
        ctx.globalAlpha = a;
        ctx.fillStyle = colours.muted;
        const size = Math.max(10, Math.min(13, unit * 0.055));
        ctx.font = `${size}px "IBM Plex Mono", ui-monospace, monospace`;
        ctx.textAlign = "center";
        const maxWidth = Math.min(width - 24, unit * 2.2);
        jwsLines.forEach((line, k) => {
          let text = line;
          while (ctx.measureText(text).width > maxWidth && text.length > 8) text = text.slice(0, -2) + "…";
          ctx.fillText(text, cx, cy + (rows / 2) * 0.12 * unit + size * 1.8 * (k + 1));
        });
      }
      ctx.globalAlpha = 1;
    }

    let running = false;
    const loop = (now) => {
      draw(now);
      if (motion && visible) requestAnimationFrame(loop);
      else running = false;
    };
    const start = () => { if (!running) { running = true; requestAnimationFrame(loop); } };

    new IntersectionObserver((entries) => {
      visible = entries[0].isIntersecting;
      if (visible) start();
    }).observe(canvas);

    window.addEventListener("resize", () => { resize(); draw(performance.now()); });
    if (motion) {
      const glide = damped(0.14);
      onFrame.push((vh, dt) => {
        const target = pinProgress(hero, vh);
        const p = glide(target, dt);
        morph = smooth(0.18, 0.78, p);
        hero.dataset.phase = morph > 0.5 ? "wire" : "phone";
        return p !== target;
      });
    }
    start();
    if (document.fonts) document.fonts.ready.then(() => draw(performance.now()));
  }

  /* ---------------- headline words light up as you read ---------------- */

  function scrubWords() {
    for (const h of $$(".scrub-words")) {
      const words = h.textContent.trim().split(/\s+/);
      h.setAttribute("aria-label", h.textContent.trim());
      h.innerHTML = words.map((w) => `<span class="w" aria-hidden="true">${w}</span>`).join(" ");
      if (!motion) continue;
      const spans = $$(".w", h);
      const glide = damped(0.14);
      onFrame.push((vh, dt) => {
        const r = h.getBoundingClientRect();
        const target = clamp((vh * 0.9 - r.top) / (vh * 0.55));
        const p = glide(target, dt);
        const n = spans.length;
        spans.forEach((s, i) => s.style.setProperty("--o", (0.14 + 0.86 * clamp(p * (n + 2) - i, 0, 1)).toFixed(3)));
        return p !== target;
      });
    }
  }

  /* ---------------- diagrams: nodes, wires, a route and a packet ---------------- */

  function makeGraph(svg, nodeSelector, overrides) {
    const nodes = new Map();
    for (const g of $$(nodeSelector, svg)) nodes.set(g.dataset.id, { el: g, p: [Number(g.dataset.x), Number(g.dataset.y)] });

    function elbow(a, b, o) {
      const [x1, y1] = a;
      const [x2, y2] = b;
      if (x1 === x2 || y1 === y2) return [a, b];
      const mode = o.mode || (Math.abs(x2 - x1) >= Math.abs(y2 - y1) ? "h" : "v");
      if (mode === "hv") return [a, [x2, y1], b];
      if (mode === "vh") return [a, [x1, y2], b];
      if (mode === "h") { const m = o.mid !== undefined ? o.mid : (x1 + x2) / 2; return [a, [m, y1], [m, y2], b]; }
      const m = o.mid !== undefined ? o.mid : (y1 + y2) / 2;
      return [a, [x1, m], [x2, m], b];
    }
    function segment(a, b) {
      if (overrides[a + ">" + b] || !overrides[b + ">" + a]) return elbow(nodes.get(a).p, nodes.get(b).p, overrides[a + ">" + b] || {});
      return elbow(nodes.get(b).p, nodes.get(a).p, overrides[b + ">" + a]).reverse();
    }
    function routePoints(ids) {
      const points = [nodes.get(ids[0]).p];
      for (let i = 1; i < ids.length; i++) points.push(...segment(ids[i - 1], ids[i]).slice(1));
      return points;
    }
    const toPath = (points) => "M" + points.map((p) => p[0] + " " + p[1]).join("L");

    function drawWires(pairs) {
      const layer = $(".wires", svg);
      const done = new Set();
      for (const [a, b] of pairs) {
        const key = [a, b].sort().join("|");
        if (done.has(key) || !nodes.has(a) || !nodes.has(b)) continue;
        done.add(key);
        const path = document.createElementNS(SVG_NS, "path");
        path.setAttribute("d", toPath(segment(a, b)));
        layer.appendChild(path);
      }
    }

    const trailLayer = $(".trail", svg);
    const trail = document.createElementNS(SVG_NS, "path");
    trailLayer.appendChild(trail);
    const packet = $(".packet", svg);
    let current = null;
    let length = 0;

    function show(ids, f) {
      const key = ids.join(">");
      if (key !== current) {
        current = key;
        for (const node of nodes.values()) node.el.classList.remove("lit", "here");
        ids.forEach((id) => nodes.get(id).el.classList.add("lit"));
        nodes.get(ids[ids.length - 1]).el.classList.add("here");
        trail.setAttribute("d", toPath(routePoints(ids)));
        length = ids.length > 1 ? trail.getTotalLength() : 0;
        trail.style.strokeDasharray = String(length);
      }
      const travelled = length * f;
      trail.style.strokeDashoffset = String(length - travelled);
      const at = length ? trail.getPointAtLength(travelled) : { x: nodes.get(ids[0]).p[0], y: nodes.get(ids[0]).p[1] };
      packet.setAttribute("transform", `translate(${at.x} ${at.y})`);
      // The node lights up as the packet reaches it.
      if (ids.length > 1) nodes.get(ids[ids.length - 1]).el.classList.toggle("here", f > 0.97);
    }
    return { nodes, drawWires, show };
  }

  function pinnedRoutes(section, svg, nodeSelector, stopSelector, routeAttr, overrides, wirePairs) {
    const stops = $$(stopSelector, section);
    const routes = stops.map((li) => li.getAttribute(routeAttr).split(">"));
    const graph = makeGraph(svg, nodeSelector, overrides);
    const pairs = wirePairs.slice();
    for (const r of routes) for (let i = 1; i < r.length; i++) pairs.push([r[i - 1], r[i]]);
    graph.drawWires(pairs);
    const n = stops.length;
    section.style.setProperty("--steps", n);

    const stopFor = (id) => {
      let i = -1;
      routes.forEach((r, k) => { if (r[r.length - 1] === id) i = i < 0 ? k : i; });
      if (i < 0) i = routes.findIndex((r) => r.includes(id));
      return i;
    };
    for (const [id, node] of graph.nodes) {
      const go = () => {
        const i = stopFor(id) >= 0 ? stopFor(id) : stopFor(node.el.dataset.near || "");
        if (i < 0) return;
        if (motion) scrollToStep(section, i, n, 0.8);
        else {
          graph.show(routes[i], 1);
          stops[i].scrollIntoView({ behavior: "auto", block: "nearest" });
        }
      };
      node.el.addEventListener("click", go);
      node.el.addEventListener("keydown", (e) => { if (e.key === "Enter" || e.key === " ") { e.preventDefault(); go(); } });
    }

    if (!motion) { graph.show(routes[0], 1); return; }
    const ticks = addTicks($(".section-head, .dive-text", section), n);
    const glide = damped();
    let last = -1;
    onFrame.push((vh, dt) => {
      const target = pinProgress(section, vh);
      const p = glide(target, dt);
      const pos = p * n;
      const i = Math.min(n - 1, Math.floor(pos));
      const f = easeInOut(clamp((pos - i) / 0.7));
      if (i !== last) { showStep(stops, i); last = i; }
      ticks(pos);
      graph.show(routes[i], f);
      return p !== target;
    });
  }

  function solutionDesign() {
    const section = $("#design");
    const svg = $("svg", section);
    $("[data-id='app']", svg).dataset.near = "sdk";
    $("[data-id='checkout']", svg).dataset.near = "till";
    pinnedRoutes(section, svg, "g.node", "li[data-route]", "data-route",
      { "edge>trust": { mid: 640 }, "txn>conn": { mid: 910 }, "notif>till": { mid: 342 } },
      [["app", "sdk"], ["checkout", "edge"]]);
  }

  function stateMachine() {
    const section = $("#states");
    const svg = $("svg", section);
    const edges = {
      "CREATED>AUTHORISED": {}, "CREATED>HELD": { mode: "h", mid: 160 }, "CREATED>CANCELLED": {}, "CREATED>EXPIRED": {},
      "HELD>AUTHORISED": {}, "HELD>DECLINED": {}, "AUTHORISED>SUBMITTED": {}, "SUBMITTED>SENT": {},
      "SUBMITTED>DECLINED": {}, "SENT>CREDITED": {}, "SENT>UNKNOWN": { mode: "vh" }, "SENT>REJECTED": { mode: "vh" },
      "UNKNOWN>CREDITED": { mode: "hv" }, "UNKNOWN>REJECTED": {}, "REJECTED>SUBMITTED": { mode: "vh" },
      "CREDITED>FINAL": {}, "CREDITED>REFUNDED": { mode: "vh" }, "FINAL>REFUNDED": {},
    };
    pinnedRoutes(section, svg, "g.state", "li[data-state-route]", "data-state-route", edges,
      Object.keys(edges).map((k) => k.split(">")));
  }

  /* ---------------- the payment journey ---------------- */

  function journey() {
    const section = $("#journey");
    const steps = $$(".steps > li", section);
    const n = steps.length;
    section.style.setProperty("--steps", n);
    const shows = $$("[data-show]", section).map((el) => ({ el, on: el.dataset.show.split(" ").map(Number) }));
    const times = steps.map((li) => parseFloat(li.dataset.t));
    const clock = $(".clock-n", section);
    if (!motion) return;
    const ticks = addTicks($(".section-head", section), n);
    const glide = damped();
    let last = -1;
    onFrame.push((vh, dt) => {
      const target = pinProgress(section, vh);
      const p = glide(target, dt);
      const pos = p * n;
      const i = Math.min(n - 1, Math.floor(pos));
      if (i !== last) {
        showStep(steps, i);
        shows.forEach(({ el, on }) => el.classList.toggle("on", on.includes(i)));
        last = i;
      }
      ticks(pos);
      const next = i < n - 1 ? times[i + 1] : times[i];
      clock.textContent = lerp(times[i], next, clamp(pos - i)).toFixed(1);
      return p !== target;
    });
  }

  /* ---------------- risk gauge ---------------- */

  function riskGauge() {
    const article = $("#risk");
    const needle = $(".needle", article);
    const score = $(".score", article);
    const name = $(".band-name", article);
    const bands = $$(".bands > div", article);
    const label = (s) => (s < 40 ? [0, "Low: approve"] : s < 70 ? [1, "Medium: a second look"] : s < 90 ? [2, "High: hold for an analyst"] : [3, "Critical: decline and freeze"]);
    const set = (s) => {
      needle.style.setProperty("--a", (-90 + s * 1.8).toFixed(2) + "deg");
      score.textContent = String(s);
      const [b, text] = label(s);
      name.textContent = text;
      bands.forEach((el, k) => el.classList.toggle("on", k === b));
    };
    if (!motion) { set(23); return; }
    set(0);
    const glide = damped(0.12);
    onFrame.push((vh, dt) => {
      const r = article.getBoundingClientRect();
      const target = clamp((vh * 0.85 - r.top) / (r.height * 0.75 + vh * 0.2));
      const p = glide(target, dt);
      set(Math.round(easeInOut(p) * 97));
      return p !== target;
    });
  }

  /* ---------------- the background: a field of dots that answers the pointer ---------------- */

  /* Dots drift in a slow wave and slide with the scroll. Near the pointer they grow, brighten
     and lean away, with faint threads to the closest ones; a click or tap sends a ripple out.
     Nothing is drawn while the tab is hidden, and nothing at all under reduced motion. */
  function backgroundField() {
    const canvas = $(".field");
    if (!canvas || !motion) return;
    const ctx = canvas.getContext("2d");
    if (!ctx) return;
    let w = 0, h = 0, dpr = 1, gap = 30;
    let colour = "#1497f2";
    const readColour = () => { colour = getComputedStyle(doc).getPropertyValue("--brand").trim() || colour; };
    readColour();
    window.addEventListener("facepal-theme", readColour);
    const resize = () => {
      dpr = Math.min(2, window.devicePixelRatio || 1);
      w = window.innerWidth;
      h = window.innerHeight;
      gap = w < 700 ? 34 : 30;
      canvas.width = Math.round(w * dpr);
      canvas.height = Math.round(h * dpr);
    };
    resize();
    window.addEventListener("resize", resize);

    const pointer = { x: -1e4, y: -1e4, tx: -1e4, ty: -1e4, on: 0, ton: 0 };
    const ripples = [];
    window.addEventListener("pointermove", (e) => {
      pointer.tx = e.clientX;
      pointer.ty = e.clientY;
      if (pointer.x < -1e3) { pointer.x = e.clientX; pointer.y = e.clientY; }
      pointer.ton = 1;
    }, { passive: true });
    document.addEventListener("pointerleave", () => { pointer.ton = 0; });
    window.addEventListener("blur", () => { pointer.ton = 0; });
    window.addEventListener("pointerdown", (e) => {
      ripples.push({ x: e.clientX, y: e.clientY, born: performance.now() });
      if (ripples.length > 5) ripples.shift();
    }, { passive: true });

    const RIPPLE_MS = 2200;
    let frame = 0;
    function draw(now) {
      requestAnimationFrame(draw);
      if (document.hidden) return;
      // When nothing is moving under the pointer, half the frames are enough.
      frame++;
      const busy = ripples.length || Math.abs(pointer.tx - pointer.x) + Math.abs(pointer.ty - pointer.y) > 0.5;
      if (!busy && frame % 2) return;
      pointer.x += (pointer.tx - pointer.x) * 0.18;
      pointer.y += (pointer.ty - pointer.y) * 0.18;
      pointer.on += (pointer.ton - pointer.on) * 0.08;
      while (ripples.length && now - ripples[0].born > RIPPLE_MS) ripples.shift();

      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
      ctx.clearRect(0, 0, w, h);
      ctx.fillStyle = colour;
      ctx.strokeStyle = colour;
      const t = now / 1000;
      const shift = (window.scrollY * 0.25) % gap;
      const threads = [];
      for (let y = -shift; y < h + gap; y += gap) {
        for (let x = gap / 2; x < w + gap; x += gap) {
          const wave = 0.5 + 0.5 * Math.sin(x * 0.011 + t * 0.8) * Math.cos((y + window.scrollY * 0.25) * 0.013 - t * 0.6);
          const dx = x - pointer.x, dy = y - pointer.y;
          const d = Math.hypot(dx, dy) || 1;
          const near = pointer.on * Math.max(0, 1 - d / 190) ** 2;
          let ring = 0;
          let rx = 0, ry = 0;
          for (const r of ripples) {
            const age = (now - r.born) / RIPPLE_MS;
            const ex = x - r.x, ey = y - r.y;
            const ed = Math.hypot(ex, ey) || 1;
            const k = Math.exp(-(((ed - age * 900) / 34) ** 2)) * (1 - age);
            ring += k;
            rx += (ex / ed) * k * 9;
            ry += (ey / ed) * k * 9;
          }
          const px = x + (dx / d) * near * 16 + rx;
          const py = y + (dy / d) * near * 16 + ry;
          const radius = 0.9 + 0.6 * wave + 2.2 * near + 2 * Math.min(1, ring);
          ctx.globalAlpha = Math.min(0.85, 0.07 + 0.08 * wave + 0.5 * near + 0.45 * ring);
          ctx.beginPath();
          ctx.arc(px, py, radius, 0, Math.PI * 2);
          ctx.fill();
          if (near > 0.25 && threads.length < 10) threads.push([px, py, near]);
        }
      }
      ctx.lineWidth = 1;
      for (const [x, y, n] of threads) {
        ctx.globalAlpha = 0.35 * n;
        ctx.beginPath();
        ctx.moveTo(pointer.x, pointer.y);
        ctx.lineTo(x, y);
        ctx.stroke();
      }
      ctx.globalAlpha = 1;
    }
    requestAnimationFrame(draw);
  }

  /* ---------------- cards: a light under the pointer and a slight tilt towards it ---------------- */

  function cardLight() {
    if (!motion || !window.matchMedia("(hover: hover) and (pointer: fine)").matches) return;
    for (const el of $$(".tiles > div, .plans > li, .stops > li, .calc, .apply-form, .doc-group li, .founder-card")) el.setAttribute("data-spot", "");
    for (const el of $$(".tiles > div, .plans > li")) el.dataset.tilt = "7";
    $(".founder-card").dataset.tilt = "2.5";
    for (const el of $$("[data-spot]")) {
      const max = parseFloat(el.dataset.tilt || "0");
      el.addEventListener("pointermove", (e) => {
        const r = el.getBoundingClientRect();
        const x = e.clientX - r.left, y = e.clientY - r.top;
        el.style.setProperty("--mx", x.toFixed(0) + "px");
        el.style.setProperty("--my", y.toFixed(0) + "px");
        el.style.setProperty("--spot", "1");
        if (max) {
          el.classList.add("tilting");
          el.style.setProperty("--rx", (-(y / r.height - 0.5) * max).toFixed(2) + "deg");
          el.style.setProperty("--ry", ((x / r.width - 0.5) * max).toFixed(2) + "deg");
        }
      });
      el.addEventListener("pointerleave", () => {
        el.style.setProperty("--spot", "0");
        el.classList.remove("tilting");
        el.style.setProperty("--rx", "0deg");
        el.style.setProperty("--ry", "0deg");
      });
    }
  }

  /* ---------------- fee calculator: whole agorot, half to even, no floating point ---------------- */

  const DECIMAL = /^\d{1,9}(\.\d{1,2})?$/;
  const toHundredths = (text) => {
    const [whole, part = ""] = text.split(".");
    return BigInt(whole) * 100n + BigInt((part + "00").slice(0, 2));
  };
  /* n / d rounded half to even, for n >= 0 and d > 0 (ADR-0036). */
  function halfEven(n, d) {
    const q = n / d;
    const r = n % d;
    if (r * 2n > d || (r * 2n === d && q % 2n === 1n)) return q + 1n;
    return q;
  }
  const money = (cents) => `${cents / 100n}.${String(cents % 100n).padStart(2, "0")} ILS`;

  function calculator() {
    const form = $(".calc");
    if (!form) return;
    const amount = form.elements.amount;
    const plan = form.elements.plan;
    const share = form.elements.share;
    const error = $("#calc-error", form);
    const out = Object.fromEntries($$("[data-out]", form).map((dd) => [dd.dataset.out, dd]));
    const put = (dd, text) => {
      if (dd.textContent === text) return;
      dd.textContent = text;
      if (motion) { dd.classList.remove("bump"); void dd.offsetWidth; dd.classList.add("bump"); }
    };
    function update() {
      const a = amount.value.trim().replace(/,/g, "");
      const s = share.value.trim();
      const badAmount = !DECIMAL.test(a);
      const badShare = !DECIMAL.test(s) || toHundredths(s) > 10000n;
      amount.setAttribute("aria-invalid", String(badAmount));
      share.setAttribute("aria-invalid", String(badShare));
      if (badAmount || badShare) {
        error.textContent = badAmount
          ? "Enter the amount in shekels with up to two decimals, for example 87.50."
          : "Enter the bank's share as a percentage from 0 to 100, for example 20.00.";
        return;
      }
      error.textContent = "";
      const fee = halfEven(toHundredths(a) * toHundredths(plan.value), 10000n);
      const bank = halfEven(fee * toHundredths(s), 10000n);
      put(out.fee, money(fee));
      put(out.share, money(bank));
      put(out.keep, money(fee - bank));
    }
    form.addEventListener("input", update);
    form.addEventListener("submit", (e) => { e.preventDefault(); update(); });
    /* Choosing a plan card fills in the calculator. */
    for (const card of $$(".plans [data-rate]")) {
      card.addEventListener("click", () => { plan.value = card.dataset.rate; update(); });
    }
    update();
  }

  /* ---------------- tabs: who is applying, code examples ---------------- */

  function tabs() {
    for (const list of $$("[role='tablist']")) {
      const buttons = $$("[role='tab']", list);
      const select = (button, focus) => {
        for (const b of buttons) {
          const on = b === button;
          b.setAttribute("aria-selected", String(on));
          b.tabIndex = on ? 0 : -1;
          document.getElementById(b.getAttribute("aria-controls")).hidden = !on;
        }
        if (focus) button.focus();
        requestFrame();
      };
      buttons.forEach((b, i) => {
        b.type = "button";
        b.addEventListener("click", () => select(b, false));
        b.addEventListener("keydown", (e) => {
          const step = { ArrowRight: 1, ArrowDown: 1, ArrowLeft: -1, ArrowUp: -1 }[e.key];
          if (e.key === "Home" || e.key === "End") {
            e.preventDefault();
            select(buttons[e.key === "Home" ? 0 : buttons.length - 1], true);
          } else if (step) {
            e.preventDefault();
            select(buttons[(i + step + buttons.length) % buttons.length], true);
          }
        });
      });
    }
  }

  /* ---------------- apply: every application is emailed to the founder (ADR-0067) ---------------- */

  function applyForm() {
    const form = $(".apply-form");
    if (!form) return;
    const error = $(".form-error", form);
    const done = $(".form-done", form);
    const button = $("button[type=submit]", form);
    const action = form.getAttribute("action");
    // FormSubmit answers JSON on /ajax/<address>; the plain address is the no-JavaScript fallback.
    const endpoint = action.replace("https://formsubmit.co/", "https://formsubmit.co/ajax/");
    // The action holds FormSubmit's alias for the founder's inbox; the fallback is the address.
    const inbox = form.dataset.fallback;
    const EMAIL = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;
    /* The apply tabs choose a sensible role in the form. */
    const roleFor = { "tab-bank": "Bank", "tab-merchant": "Online merchant", "tab-customer": "Customer" };
    for (const [id, role] of Object.entries(roleFor)) {
      const tab = document.getElementById(id);
      if (tab) tab.addEventListener("click", () => { form.elements.role.value = role; });
    }
    const thanks = (name) => {
      done.textContent = `Thank you${name ? ", " + name : ""}. Your application has been sent; expect a reply by email.`;
      done.focus();
    };
    // Back from the no-JavaScript route (FormSubmit's _next): say it arrived.
    if (new URLSearchParams(window.location.search).get("applied") === "1") thanks("");

    let sending = false;
    form.addEventListener("submit", async (e) => {
      e.preventDefault();
      if (sending) return;
      const f = form.elements;
      done.textContent = "";
      const customer = f.role.value === "Customer";
      const missing = [];
      if (!f.name.value.trim()) missing.push(f.name);
      if (!customer && !f.organisation.value.trim()) missing.push(f.organisation);
      if (!EMAIL.test(f.email.value.trim())) missing.push(f.email);
      for (const el of [f.name, f.organisation, f.email]) el.setAttribute("aria-invalid", String(missing.includes(el)));
      if (missing.length) {
        error.textContent = missing.includes(f.email) && missing.length === 1
          ? "Enter an email address we can answer, for example name@bank.ps."
          : customer ? "Enter your name and an email address we can answer."
            : "Enter your organisation, your name and an email address we can answer.";
        missing[0].focus();
        return;
      }
      if (f._honey.value) return; // a bot filled the hidden field
      error.textContent = "";

      const org = f.organisation.value.trim();
      const name = f.name.value.trim();
      const track = $(".tracks [aria-selected='true']");
      // One row per detail in the email FormSubmit sends. "email" also becomes its Reply-To.
      const details = {
        _subject: `FacePal application: ${f.role.value}${org ? ", " + org : ""}`,
        _template: "table",
        _captcha: "false",
        "Applying as": f.role.value,
        Organisation: org || "-",
        Name: name,
        email: f.email.value.trim(),
        "City or country": f.place.value.trim() || "-",
        "Payments a month": f.volume.value.trim() || "-",
        Message: f.message.value.trim() || "-",
        "Path they were reading": track ? track.textContent.trim() : "-",
        "Sent from": window.location.origin + window.location.pathname,
        "Sent at (UTC)": new Date().toISOString().replace("T", " ").slice(0, 19),
      };

      sending = true;
      button.disabled = true;
      const label = button.textContent;
      button.textContent = "Sending…";
      try {
        const res = await fetch(endpoint, {
          method: "POST",
          headers: { "Content-Type": "application/json", Accept: "application/json" },
          // FormSubmit's activation is for https://abuwalid1998.github.io/ (ADR-0067).
          referrerPolicy: "strict-origin",
          body: JSON.stringify(details),
        });
        const body = await res.json().catch(() => ({}));
        if (!res.ok || String(body.success) !== "true") throw new Error(body.message || `status ${res.status}`);
        form.reset();
        thanks(name);
      } catch (err) {
        // Not delivered: offer the reader's own email app with the same details.
        const text = Object.entries(details).filter(([k]) => !k.startsWith("_"))
          .map(([k, v]) => `${k === "email" ? "Email" : k}: ${v}`).join("\n");
        const mailto = `mailto:${inbox}?subject=${encodeURIComponent(details._subject)}&body=${encodeURIComponent(text)}`;
        error.textContent = "The application could not be sent just now. ";
        const link = document.createElement("a");
        link.href = mailto;
        link.textContent = "Send it from your email app instead.";
        error.appendChild(link);
      } finally {
        sending = false;
        button.disabled = false;
        button.textContent = label;
      }
    });
  }

  heroMesh();
  scrubWords();
  journey();
  solutionDesign();
  stateMachine();
  riskGauge();
  backgroundField();
  cardLight();
  calculator();
  tabs();
  applyForm();
  frame(performance.now());
  // Pinned sections change height when the reduced-motion setting changes; start again from a clean page.
  reduced.addEventListener("change", () => window.location.reload());
})();
