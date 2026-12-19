/* Tiny canvas snowfall. Runs only when <body data-theme="xmas">. */
(function () {
  "use strict";
  if (!document.body || document.body.dataset.theme !== "xmas") return;

  var canvas = document.createElement("canvas");
  canvas.setAttribute("aria-hidden", "true");
  canvas.style.cssText =
    "position:fixed;top:0;left:0;width:100vw;height:100vh;pointer-events:none;z-index:9999;";
  document.body.appendChild(canvas);
  var ctx = canvas.getContext("2d");
  if (!ctx) return;

  var COUNT = 60, w = 0, h = 0, flakes = [], raf = 0;
  var reduce = window.matchMedia("(prefers-reduced-motion: reduce)");

  function rnd(a, b) { return a + Math.random() * (b - a); }

  function make(initial) {
    var r = rnd(1.5, 4);
    return {
      x: rnd(0, w),
      y: initial ? rnd(0, h) : -r * 2,
      r: r,
      a: rnd(0.35, 0.85),
      vy: 0.3 + r * 0.22,          // larger flakes fall a bit faster
      sway: rnd(8, 24),            // horizontal amplitude (px)
      freq: rnd(0.4, 1.0),         // sway speed
      phase: rnd(0, Math.PI * 2)
    };
  }

  function resize() {
    var dpr = window.devicePixelRatio || 1;
    w = window.innerWidth;
    h = window.innerHeight;
    canvas.width = Math.round(w * dpr);
    canvas.height = Math.round(h * dpr);
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    if (!flakes.length) {
      for (var i = 0; i < COUNT; i++) flakes.push(make(true));
    } else {
      flakes.forEach(function (f) { if (f.x > w) f.x = rnd(0, w); if (f.y > h) f.y = rnd(0, h); });
    }
    if (reduce.matches) draw(0);
  }

  function draw(t) {
    ctx.clearRect(0, 0, w, h);
    for (var i = 0; i < flakes.length; i++) {
      var f = flakes[i];
      var x = f.x + Math.sin(t / 1000 * f.freq + f.phase) * f.sway;
      ctx.beginPath();
      ctx.fillStyle = "rgba(255,255,255," + f.a + ")";
      ctx.shadowColor = "rgba(255,255,255,0.6)";
      ctx.shadowBlur = f.r * 2;
      ctx.arc(x, f.y, f.r, 0, Math.PI * 2);
      ctx.fill();
    }
  }

  var last = 0;
  function frame(t) {
    var dt = last ? Math.min((t - last) / 16.67, 3) : 1; // normalise to 60fps
    last = t;
    for (var i = 0; i < flakes.length; i++) {
      var f = flakes[i];
      f.y += f.vy * dt;
      if (f.y - f.r > h) flakes[i] = make(false);
    }
    draw(t);
    raf = requestAnimationFrame(frame);
  }

  function start() {
    cancelAnimationFrame(raf);
    last = 0;
    if (reduce.matches) draw(0);        // subtle static snow, never blank
    else raf = requestAnimationFrame(frame);
  }

  resize();
  window.addEventListener("resize", resize);
  document.addEventListener("visibilitychange", function () {
    if (document.hidden) cancelAnimationFrame(raf); else start();
  });
  if (reduce.addEventListener) reduce.addEventListener("change", start);
  start();
})();
