(function () {
  'use strict';
  var Q = new URLSearchParams(location.search);
  var NAME = Q.get('name') || 'unknown';
  var DO_GUM = Q.get('gum') === '1';
  var SENSOR_MS = 3000;
  var FONT_CANDIDATES = [
    'Arial', 'Calibri', 'Cambria', 'Comic Sans MS', 'Consolas', 'Courier New', 'Georgia',
    'Segoe UI', 'Tahoma', 'Times New Roman', 'Trebuchet MS', 'Verdana',
    'Arial Black', 'Helvetica', 'Roboto', 'Noto Sans', 'Dancing Script', 'Carrois Gothic SC',
    'Courier', 'Times', 'Palatino', 'Monaco', 'Segoe UI Emoji', 'Segoe UI Light',
    'sans-serif', 'serif', 'monospace'
  ];

  function sleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }

  function hashPixels(data) {
    var h = 2166136261 >>> 0;
    for (var i = 0; i < data.length; i += 4) {
      h ^= data[i]; h = Math.imul(h, 16777619) >>> 0;
      h ^= data[i + 1]; h = Math.imul(h, 16777619) >>> 0;
      h ^= data[i + 2]; h = Math.imul(h, 16777619) >>> 0;
    }
    return ('00000000' + (h >>> 0).toString(16)).slice(-8);
  }

  function errStr(e) { return (e && e.name ? e.name : 'Error') + ': ' + (e && e.message ? e.message : String(e)); }

  async function safe(fn) {
    try { return { ok: true, value: await fn() }; }
    catch (e) { return { ok: false, error: errStr(e) }; }
  }

  function withTimeout(p, ms, tag) {
    return Promise.race([p, new Promise(function (_, rej) {
      setTimeout(function () { rej(new Error('timeout:' + tag)); }, ms);
    })]);
  }

  async function collectBasics() {
    var o = {};
    o.href = location.href;
    o.secureContext = window.isSecureContext;
    o.origin = location.origin;
    o.ua = navigator.userAgent;
    o.platform = navigator.platform;
    o.vendor = navigator.vendor;
    o.languages = Array.from(navigator.languages || []);
    o.language = navigator.language;
    o.hardwareConcurrency = navigator.hardwareConcurrency;
    o.deviceMemory = (typeof navigator.deviceMemory === 'undefined') ? null : navigator.deviceMemory;
    o.maxTouchPoints = navigator.maxTouchPoints;
    o.timezone = Intl.DateTimeFormat().resolvedOptions().timeZone;
    o.hourCycle = (Intl.DateTimeFormat().resolvedOptions().hourCycle || null);
    o.tzOffsetMin = new Date().getTimezoneOffset();
    o.queryLocalFonts = (typeof window.queryLocalFonts);
    var h = await fetch('/headers?name=' + encodeURIComponent(NAME), { cache: 'no-store' });
    o.requestHeaders = await h.json();
    return o;
  }

  async function collectUACH() {
    var o = {};
    if (!navigator.userAgentData) { o.present = false; return o; }
    o.present = true;
    o.brands = navigator.userAgentData.brands;
    o.mobile = navigator.userAgentData.mobile;
    o.platform = navigator.userAgentData.platform;
    try {
      o.hev = await navigator.userAgentData.getHighEntropyValues(
        ['model', 'platform', 'platformVersion', 'architecture', 'bitness', 'uaFullVersion', 'fullVersionList', 'wow64']);
    } catch (e) { o.hevError = errStr(e); }
    return o;
  }

  function screenInfo() {
    var so = screen.orientation || null;
    return {
      width: screen.width, height: screen.height,
      availWidth: screen.availWidth, availHeight: screen.availHeight,
      colorDepth: screen.colorDepth, pixelDepth: screen.pixelDepth,
      innerWidth: window.innerWidth, innerHeight: window.innerHeight,
      outerWidth: window.outerWidth, outerHeight: window.outerHeight,
      devicePixelRatio: window.devicePixelRatio,
      docClientWidth: document.documentElement.clientWidth,
      docClientHeight: document.documentElement.clientHeight,
      visualViewport: window.visualViewport ? {
        width: window.visualViewport.width, height: window.visualViewport.height,
        scale: window.visualViewport.scale
      } : null,
      orientationType: so ? so.type : null,
      orientationAngle: so ? so.angle : null,
      deltas: {
        height_minus_availHeight: screen.height - screen.availHeight,
        outerHeight_minus_innerHeight: window.outerHeight - window.innerHeight,
        availHeight_minus_innerHeight: screen.availHeight - window.innerHeight,
        outerHeight_minus_availHeight: window.outerHeight - screen.availHeight,
        outerWidth_minus_innerWidth: window.outerWidth - window.innerWidth
      }
    };
  }

  async function permStates() {
    var res = {};
    var names = ['camera', 'microphone', 'geolocation', 'accelerometer', 'gyroscope'];
    for (var i = 0; i < names.length; i++) {
      try { res[names[i]] = (await navigator.permissions.query({ name: names[i] })).state; }
      catch (e) { res[names[i]] = 'err:' + (e && e.name ? e.name : String(e)); }
    }
    return res;
  }

  function summarizeDevices(list) {
    var o = { total: list.length, counts: { audioinput: 0, audiooutput: 0, videoinput: 0, other: 0 }, devices: [] };
    for (var i = 0; i < list.length; i++) {
      var d = list[i];
      if (o.counts[d.kind] !== undefined) o.counts[d.kind]++; else o.counts.other++;
      o.devices.push({
        kind: d.kind, label: d.label,
        deviceIdLen: (d.deviceId || '').length,
        deviceIdSample: (d.deviceId || '').slice(0, 8),
        groupIdLen: (d.groupId || '').length
      });
    }
    return o;
  }

  async function enumerate() {
    if (!navigator.mediaDevices || !navigator.mediaDevices.enumerateDevices) {
      return { available: false, secure: window.isSecureContext };
    }
    var list = await navigator.mediaDevices.enumerateDevices();
    var o = summarizeDevices(list);
    o.available = true;
    return o;
  }

  async function gumAudio() {
    var s = await navigator.mediaDevices.getUserMedia({ audio: true });
    var tracks = s.getAudioTracks();
    var info = { audioTracks: tracks.length, videoTracks: s.getVideoTracks().length };
    if (tracks[0]) {
      var t = tracks[0];
      info.label = t.label; info.kind = t.kind; info.enabled = t.enabled; info.muted = t.muted; info.readyState = t.readyState;
      try { info.settings = t.getSettings(); } catch (e) { info.settingsError = errStr(e); }
      try { info.capabilities = t.getCapabilities ? t.getCapabilities() : null; } catch (e) { info.capError = errStr(e); }
      try { info.constraints = t.getConstraints ? t.getConstraints() : null; } catch (e) { info.constraintsError = errStr(e); }
    }
    var during = await enumerate();
    s.getTracks().forEach(function (x) { try { x.stop(); } catch (e) {} });
    return { track: info, devicesWhileActive: during };
  }

  async function gumVideo() {
    var s = await navigator.mediaDevices.getUserMedia({ video: true });
    var tracks = s.getVideoTracks();
    var info = { audioTracks: s.getAudioTracks().length, videoTracks: tracks.length };
    if (tracks[0]) {
      var t = tracks[0];
      info.label = t.label; info.kind = t.kind; info.readyState = t.readyState;
      try { info.settings = t.getSettings(); } catch (e) { info.settingsError = errStr(e); }
    }
    s.getTracks().forEach(function (x) { try { x.stop(); } catch (e) {} });
    return info;
  }

  function webglInfo() {
    var o = {};
    ['webgl', 'webgl2'].forEach(function (type) {
      var r = {};
      var c = document.createElement('canvas');
      c.width = 64; c.height = 64;
      var g = null;
      try { g = c.getContext(type); } catch (e) { r.contextError = errStr(e); }
      if (!g) { r.available = false; o[type] = r; return; }
      r.available = true;
      try {
        r.VENDOR = g.getParameter(g.VENDOR);
        r.RENDERER = g.getParameter(g.RENDERER);
        r.VERSION = g.getParameter(g.VERSION);
        r.SHADING_LANGUAGE_VERSION = g.getParameter(g.SHADING_LANGUAGE_VERSION);
      } catch (e) { r.paramsError = errStr(e); }
      try {
        var ext = g.getExtension('WEBGL_debug_renderer_info');
        if (ext) {
          r.UNMASKED_VENDOR_WEBGL = g.getParameter(ext.UNMASKED_VENDOR_WEBGL);
          r.UNMASKED_RENDERER_WEBGL = g.getParameter(ext.UNMASKED_RENDERER_WEBGL);
        } else { r.debugExt = null; }
      } catch (e) { r.extError = errStr(e); }
      o[type] = r;
    });
    return o;
  }

  function fontProbe() {
    // fp-verify-2: a family "exists" only if `"Fam", generic` changes the measured width
    // relative to the generic baseline (CreepJS-style missing-font baseline). Raw
    // single-family widths can't tell Roboto from the default sans; document.fonts.check
    // returns true for any unknown family, so it is recorded for reference only.
    var out = { check: {}, width: {}, fallback: {}, render: {}, nz: {}, baseline: {}, renderBaseline: {} };
    var c = document.createElement('canvas');
    c.width = 480; c.height = 72;
    var ctx = c.getContext('2d');
    var text = 'The quick brown fox jumps over the lazy dog 0123456789 mmmWWQ';
    ctx.font = '40px sans-serif'; out.baseline.sans = ctx.measureText(text).width;
    ctx.font = '40px serif'; out.baseline.serif = ctx.measureText(text).width;
    ctx.font = '40px monospace'; out.baseline.monospace = ctx.measureText(text).width;
    function renderOf(fontSpec) {
      ctx.clearRect(0, 0, 480, 72);
      ctx.fillStyle = '#2a6fb0';
      ctx.textBaseline = 'alphabetic';
      try { ctx.font = fontSpec; ctx.fillText('Aurora 0123 mmmWWQ @#%', 4, 54); } catch (e) { return { hash: 'err:' + errStr(e), nz: -1 }; }
      var d = null;
      try { d = ctx.getImageData(0, 0, 480, 72).data; } catch (e) { return { hash: null, nz: -1 }; }
      var nz = 0;
      for (var k = 3; k < d.length; k += 4) { if (d[k] !== 0) nz++; }
      return { hash: hashPixels(d), nz: nz };
    }
    out.renderBaseline.sans = renderOf('40px sans-serif');
    out.renderBaseline.serif = renderOf('40px serif');
    out.renderBaseline.monospace = renderOf('40px monospace');
    for (var i = 0; i < FONT_CANDIDATES.length; i++) {
      var fam = FONT_CANDIDATES[i];
      try { out.check[fam] = document.fonts.check('16px "' + fam + '"'); }
      catch (e) { out.check[fam] = 'err:' + errStr(e); }
      var fb = {};
      var spec = '40px "' + fam + '"';
      try {
        ctx.font = spec; out.width[fam] = ctx.measureText(text).width;
        ctx.font = '40px "' + fam + '", monospace'; fb.mono = ctx.measureText(text).width;
        ctx.font = '40px "' + fam + '", sans-serif'; fb.sans = ctx.measureText(text).width;
        ctx.font = '40px "' + fam + '", serif'; fb.serif = ctx.measureText(text).width;
        fb.monoDiff = Math.abs(fb.mono - out.baseline.monospace);
        fb.sansDiff = Math.abs(fb.sans - out.baseline.sans);
        fb.serifDiff = Math.abs(fb.serif - out.baseline.serif);
        fb.detected = (fb.monoDiff > 0.05) || (fb.sansDiff > 0.05) || (fb.serifDiff > 0.05);
      } catch (e) { fb.error = errStr(e); }
      out.fallback[fam] = fb;
      var rr = renderOf(spec);
      out.render[fam] = rr.hash; out.nz[fam] = rr.nz;
    }
    return out;
  }

  async function localFontCheck() {
    // fp-verify-3: `new FontFace(name, 'local("Fam")')` resolves through the same
    // platform font lookup as CSS font-family, but rejects when the family is absent,
    // so unlike measureText fallback it can tell "family resolved" from "fell back".
    var out = {};
    for (var i = 0; i < FONT_CANDIDATES.length; i++) {
      var fam = FONT_CANDIDATES[i];
      try {
        var ff = new FontFace('fp-local-' + i, 'local("' + fam.replace(/"/g, '') + '")');
        await ff.load();
        out[fam] = { status: ff.status, family: ff.family };
      } catch (e) { out[fam] = { status: 'error', error: errStr(e) }; }
    }
    return out;
  }

  function textMetricProbe() {
    var c = document.createElement('canvas');
    var ctx = c.getContext('2d');
    var cases = [
      ['16px sans-serif', 'The quick brown fox jumps over the lazy dog 0123456789'],
      ['16px sans-serif', 'mmmmmmmmmmlli'],
      ['32px Arial', 'Aurora Fingerprint 0079 measureText'],
      ['48px monospace', 'WWWiii@@@###000111']
    ];
    var widths = [];
    for (var i = 0; i < cases.length; i++) {
      ctx.font = cases[i][0];
      var m = ctx.measureText(cases[i][1]);
      widths.push({
        font: cases[i][0], text: cases[i][1], width: m.width,
        ascent: m.actualBoundingBoxAscent, descent: m.actualBoundingBoxDescent,
        bboxLeft: m.actualBoundingBoxLeft, bboxRight: m.actualBoundingBoxRight
      });
    }
    var sum = 0;
    for (var j = 0; j < widths.length; j++) sum += widths[j].width;
    var c2 = document.createElement('canvas');
    c2.width = 120; c2.height = 60;
    var g = c2.getContext('2d');
    g.fillStyle = '#3366cc'; g.fillRect(3, 3, 80, 40);
    g.fillStyle = '#ff9900'; g.beginPath(); g.arc(60, 30, 20, 0, Math.PI * 2); g.fill();
    var imgHash = null;
    try { imgHash = hashPixels(g.getImageData(0, 0, 120, 60).data); } catch (e) {}
    return { widths: widths, sum: sum, canvasImageHash: imgHash, imageDataURLlen: (function () { try { return c2.toDataURL().length; } catch (e) { return -1; } })() };
  }

  async function probeSensors(ms) {
    var r = {
      events: {
        deviceorientation: { count: 0, nonNull: 0, first: null },
        devicemotion: { count: 0, nonNull: 0, first: null },
        deviceorientationabsolute: { count: 0, nonNull: 0, first: null }
      },
      generic: {}, supported: {},
      requestPermission: {
        DeviceOrientationEvent: (typeof DeviceOrientationEvent !== 'undefined' && typeof DeviceOrientationEvent.requestPermission === 'function'),
        DeviceMotionEvent: (typeof DeviceMotionEvent !== 'undefined' && typeof DeviceMotionEvent.requestPermission === 'function')
      }
    };
    var names = ['Accelerometer', 'Gyroscope', 'Magnetometer', 'GravitySensor', 'LinearAccelerationSensor', 'AbsoluteOrientationSensor', 'AmbientLightSensor'];
    var live = [];
    for (var i = 0; i < names.length; i++) {
      var n = names[i];
      r.supported[n] = (n in window);
      if (!(n in window)) continue;
      try {
        var s = new window[n]({ frequency: 5 });
        var acc = { readings: 0, error: null, sample: null };
        s.onreading = function () {
          acc.readings++;
          if (!acc.sample) {
            try {
              acc.sample = { x: s.x, y: s.y, z: s.z, timestamp: s.timestamp };
            } catch (e) {}
          }
        };
        s.onerror = function (e) { acc.error = (e && e.error && e.error.name) ? e.error.name : String(e); };
        s.start();
        live.push({ n: n, s: s, acc: acc });
      } catch (e) { r.generic[n] = { start_error: errStr(e) }; }
    }
    var ono = function (e) {
      var d = r.events.deviceorientation; d.count++;
      if (e.alpha !== null || e.beta !== null || e.gamma !== null) d.nonNull++;
      if (d.first === null) d.first = { alpha: e.alpha, beta: e.beta, gamma: e.gamma, absolute: e.absolute, isTrusted: e.isTrusted };
    };
    var onm = function (e) {
      var d = r.events.devicemotion; d.count++;
      var a = e.acceleration, g = e.accelerationIncludingGravity, rr = e.rotationRate;
      var has = !!(a && (a.x !== null || a.y !== null || a.z !== null)) ||
                !!(g && (g.x !== null || g.y !== null || g.z !== null)) ||
                !!(rr && (rr.alpha !== null || rr.beta !== null || rr.gamma !== null));
      if (has) d.nonNull++;
      if (d.first === null) d.first = {
        acceleration: a ? { x: a.x, y: a.y, z: a.z } : null,
        gravity: g ? { x: g.x, y: g.y, z: g.z } : null,
        rotationRate: rr ? { alpha: rr.alpha, beta: rr.beta, gamma: rr.gamma } : null,
        interval: e.interval, isTrusted: e.isTrusted
      };
    };
    var ona = function (e) {
      var d = r.events.deviceorientationabsolute; d.count++;
      if (e.alpha !== null || e.beta !== null || e.gamma !== null) d.nonNull++;
      if (d.first === null) d.first = { alpha: e.alpha, beta: e.beta, gamma: e.gamma, absolute: e.absolute, isTrusted: e.isTrusted };
    };
    window.addEventListener('deviceorientation', ono);
    window.addEventListener('devicemotion', onm);
    window.addEventListener('deviceorientationabsolute', ona);
    await sleep(ms);
    window.removeEventListener('deviceorientation', ono);
    window.removeEventListener('devicemotion', onm);
    window.removeEventListener('deviceorientationabsolute', ona);
    for (var j = 0; j < live.length; j++) {
      try { live[j].s.stop(); } catch (e) {}
      r.generic[live[j].n] = live[j].acc;
    }
    return r;
  }

  function unwrap(res, fallbackKey) {
    if (res && res.ok) return res.value;
    var o = {};
    o.error = res ? res.error : 'unknown';
    if (fallbackKey) o.stage = fallbackKey;
    return o;
  }

  async function main() {
    var r = { scenario: NAME, startedAt: new Date().toISOString(), probeVersion: 'fp-verify-3' };
    r.basics = unwrap(await safe(collectBasics));
    r.uach = unwrap(await safe(collectUACH));
    r.screen = unwrap(await safe(screenInfo));
    r.permissions = unwrap(await safe(permStates));
    r.media = {};
    r.media.enumerate = unwrap(await safe(enumerate));
    if (DO_GUM) {
      r.media.gumAudio = await safe(function () { return withTimeout(gumAudio(), 20000, 'gumAudio'); });
      r.media.enumerateAfter = unwrap(await safe(enumerate));
      r.permissionsAfterAudio = await safe(permStates);
      r.media.gumVideo = await safe(function () { return withTimeout(gumVideo(), 18000, 'gumVideo'); });
      r.media.enumerateFinal = unwrap(await safe(enumerate));
      r.permissionsAfterVideo = await safe(permStates);
    }
    r.webgl = unwrap(await safe(webglInfo));
    r.fonts = unwrap(await safe(fontProbe));
    r.fonts.local = unwrap(await safe(localFontCheck));
    r.textMetrics = unwrap(await safe(textMetricProbe));
    r.sensors = unwrap(await safe(function () { return probeSensors(SENSOR_MS); }));
    r.endedAt = new Date().toISOString();
    try {
      await fetch('/result?name=' + encodeURIComponent(NAME), {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(r)
      });
      document.getElementById('log').textContent = 'DONE ' + NAME;
    } catch (e) {
      document.getElementById('log').textContent = 'POST FAILED ' + errStr(e);
    }
  }

  window.addEventListener('load', function () {
    main().catch(function (e) {
      document.getElementById('log').textContent = 'PROBE FAILED ' + errStr(e);
      try {
        fetch('/result?name=' + encodeURIComponent(NAME) + '-error', {
          method: 'POST', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ scenario: NAME, fatal: errStr(e), stack: (e && e.stack) || null })
        });
      } catch (e2) {}
    });
  });
})();
