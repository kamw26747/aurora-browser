/* Aurora creepjs-verify harvester.
 * Injected after the unmodified upstream CreepJS page scripts (docs/index.html).
 * It only reads what the page itself exposes: window.Fingerprint (fp JSON) and
 * window.Creep (stable creep JSON), plus screen.orientation and the rendered text.
 * Posts results back to the host server that served this page.
 */
(function () {

  // Aurora diagnostic probe (read-only): geometry of the CreepJS .rect-known
  // rotated 100x100 probe, zoom-for-DSF metrics, and a clean-room copy.
  function hashMiniP(x) {
    var json = '' + JSON.stringify(x);
    var h = 0x811c9dc5;
    for (var i = 0; i < json.length; i++) { h = (Math.imul(31, h) + json.charCodeAt(i)) | 0; }
    return ('0000000' + ((h >>> 0).toString(16))).substr(-8);
  }
  function rectObjP(r) {
    return { bottom: r.bottom, height: r.height, left: r.left, right: r.right,
             width: r.width, top: r.top, x: r.x, y: r.y };
  }
  function measureP(el) {
    var list = el.getClientRects();
    var r = list[0];
    if (!r) return { found: false };
    var o = rectObjP(r);
    var cs = getComputedStyle(el);
    var b = el.getBoundingClientRect();
    return {
      found: true, count: list.length,
      rect: o, json: JSON.stringify(o), hash: hashMiniP(o),
      bcr: rectObjP(b), bcrHash: hashMiniP(rectObjP(b)),
      expectedHash: '9d9215cc', matchesExpected: hashMiniP(o) === '9d9215cc',
      style: { width: cs.width, height: cs.height, left: cs.left, top: cs.top,
               position: cs.position, transform: cs.transform,
               transformOrigin: cs.transformOrigin, visibility: cs.visibility,
               zoom: cs.zoom, fontSize: cs.fontSize, direction: cs.direction },
      offsetWidth: el.offsetWidth, offsetHeight: el.offsetHeight,
      outerHTML: el.outerHTML.slice(0, 300)
    };
  }
  function makeKnownP(doc, wrap) {
    if (wrap) {
      var d = doc.createElement('div');
      d.setAttribute('id', 'probe-rects-div');
      d.innerHTML = '<style>' +
        '.probe-rect-known{top:0;left:0;position:absolute;visibility:hidden;width:100px;height:100px;transform:rotate(45deg);}' +
        '</style><div class="probe-rect-known"></div>';
      doc.body.appendChild(d);
      return d.querySelector('.probe-rect-known');
    }
    var e = doc.createElement('div');
    e.setAttribute('style', 'top:0;left:0;position:absolute;visibility:hidden;width:100px;height:100px;transform:rotate(45deg);');
    doc.body.appendChild(e);
    return e;
  }
  function runProbeP() {
    var out = { ts: Date.now(), href: location.href, title: document.title, ua: navigator.userAgent };
    try {
      out.env = {
        devicePixelRatio: window.devicePixelRatio,
        innerWidth: window.innerWidth, innerHeight: window.innerHeight,
        outerWidth: window.outerWidth, outerHeight: window.outerHeight,
        screenWidth: screen.width, screenHeight: screen.height,
        screenAvailWidth: screen.availWidth, screenAvailHeight: screen.availHeight,
        docElClientWidth: document.documentElement.clientWidth,
        docElClientHeight: document.documentElement.clientHeight,
        visualViewport: window.visualViewport ? {
          scale: visualViewport.scale, width: visualViewport.width, height: visualViewport.height,
          offsetLeft: visualViewport.offsetLeft, offsetTop: visualViewport.offsetTop,
          pageLeft: visualViewport.pageLeft, pageTop: visualViewport.pageTop
        } : null,
        mq: {
          res1: matchMedia('(resolution: 1dppx)').matches,
          res15: matchMedia('(resolution: 1.5dppx)').matches,
          res2: matchMedia('(resolution: 2dppx)').matches,
          res2625: matchMedia('(resolution: 2.625dppx)').matches,
          res275: matchMedia('(resolution: 2.75dppx)').matches,
          res3: matchMedia('(resolution: 3dppx)').matches,
          wkdpr1: matchMedia('(-webkit-device-pixel-ratio: 1)').matches,
          wkdpr2625: matchMedia('(-webkit-device-pixel-ratio: 2.625)').matches,
          wkdpr275: matchMedia('(-webkit-device-pixel-ratio: 2.75)').matches
        },
        htmlZoom: getComputedStyle(document.documentElement).zoom,
        bodyZoom: getComputedStyle(document.body).zoom,
        docElRect: rectObjP(document.documentElement.getBoundingClientRect()),
        bodyRect: rectObjP(document.body.getBoundingClientRect())
      };
    } catch (e) { out.envErr = '' + e; }
    try {
      out.fpClientRects = (window.Fingerprint && window.Fingerprint.clientRects) ? {
        lied: window.Fingerprint.clientRects.lied,
        hash: window.Fingerprint.clientRects.$hash,
        firstElem: window.Fingerprint.clientRects.elementClientRects && window.Fingerprint.clientRects.elementClientRects[0]
      } : null;
    } catch (e) { out.fpErr = '' + e; }
    try {
      out.pageWrapped = measureP(makeKnownP(document, true));
    } catch (e) { out.pageWrappedErr = '' + e; }
    try {
      out.pageBare = measureP(makeKnownP(document, false));
    } catch (e) { out.pageBareErr = '' + e; }
    try {
      var ifr = document.createElement('iframe');
      ifr.style.cssText = 'position:absolute;left:0;top:0;width:400px;height:400px;border:0;visibility:hidden;';
      document.body.appendChild(ifr);
      var idoc = ifr.contentDocument;
      idoc.open();
      idoc.write('<!doctype html><html><head></head><body></body></html>');
      idoc.close();
      out.iframeDpr = ifr.contentWindow.devicePixelRatio;
      out.iframeInnerWidth = ifr.contentWindow.innerWidth;
      out.iframeKnown = measureP(makeKnownP(idoc, true));
    } catch (e) { out.iframeErr = '' + e; }
    try {
      var q = document.createElement('div');
      q.style.cssText = 'position:absolute;left:0.123456px;top:0.234567px;width:100px;height:100px;';
      document.body.appendChild(q);
      var qr = q.getBoundingClientRect();
      var q2 = document.createElement('div');
      q2.style.cssText = 'position:absolute;left:0;top:0;width:141.4213562373095px;height:100px;';
      document.body.appendChild(q2);
      var qr2 = q2.getBoundingClientRect();
      out.quant = { left: qr.left, top: qr.top, width: qr.width, height: qr.height, w141: qr2.width };
    } catch (e) { out.quantErr = '' + e; }
    post('probe', out);
  }

  var NAME = window.__AURORA_NAME || 'unknown';
  var T0 = window.__AURORA_T0 || Date.now();
  var errs = [];
  function errNote(m) { if (errs.length < 12) errs.push(String(m).slice(0, 300)); }
  window.addEventListener('error', function (e) { errNote('error: ' + (e && e.message) + ' @' + (e && e.filename) + ':' + (e && e.lineno)); });
  window.addEventListener('unhandledrejection', function (e) { errNote('rejection: ' + (e && e.reason && (e.reason.message || e.reason))); });
  function post(stage, data) {
    try {
      fetch('/result?name=' + encodeURIComponent(NAME) + '&stage=' + stage, {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(data)
      }).catch(function (e) { errNote('post:' + e); });
    } catch (e) { errNote('post:' + e); }
  }
  function meta() {
    var so = (window.screen && screen.orientation) || {};
    return {
      name: NAME, href: location.href, title: document.title, ts: Date.now(),
      elapsedMs: Date.now() - T0,
      ua: navigator.userAgent,
      isSecureContext: !!window.isSecureContext,
      screen: { width: screen.width, height: screen.height, availWidth: screen.availWidth, availHeight: screen.availHeight,
                colorDepth: screen.colorDepth, pixelDepth: screen.pixelDepth,
                orientationType: so.type || null, orientationAngle: (typeof so.angle === 'number' ? so.angle : null) },
      view: { innerWidth: window.innerWidth, innerHeight: window.innerHeight, devicePixelRatio: window.devicePixelRatio },
      errors: errs.slice()
    };
  }
  var t0 = Date.now();
  var lastProgress = 0;
  var sentFinal = false;
  var sentFinal2 = false;
  var finalAt = 0;
  setInterval(function () {
    var now = Date.now();
    if (sentFinal2) return;
    var fp = window.Fingerprint || null;
    var cr = window.Creep || null;
    if (!sentFinal) {
      if (now - lastProgress > 8000 && now - t0 < 300000) {
        lastProgress = now;
        var m = meta();
        m.stage = 'progress';
        m.hasFingerprint = !!fp;
        m.hasCreep = !!cr;
        m.textLen = (document.body && document.body.innerText || '').length;
        m.bodySnippet = (document.body && document.body.innerText || '').slice(0, 1200);
        post('progress', m);
      }
      if (fp && cr) {
        sentFinal = true;
        finalAt = now;
        var payload = meta();
        payload.stage = 'final';
        payload.hasFingerprint = true;
        payload.hasCreep = true;
        try { payload.fp = window.Fingerprint; } catch (e) { errNote('fp:' + e); }
        try { payload.creep = window.Creep; } catch (e) { errNote('creep:' + e); }
        try { payload.text = (document.body && document.body.innerText || '').slice(0, 150000); } catch (e) { errNote('text:' + e); }
        try {
          var el = document.getElementById('fingerprint-data');
          payload.html = el ? el.innerHTML.slice(0, 500000) : '';
        } catch (e) { errNote('html:' + e); }
        post('final', payload);
        try { setTimeout(runProbeP, 150); } catch (e) { errNote('probe:' + e); }
      }
    } else if (!sentFinal2 && now - finalAt > 6000) {
      sentFinal2 = true;
      var p2 = meta();
      p2.stage = 'final2';
      p2.hasFingerprint = true; p2.hasCreep = true;
      try { p2.fp = window.Fingerprint; } catch (e) {}
      try { p2.creep = window.Creep; } catch (e) {}
      try { p2.text = (document.body && document.body.innerText || '').slice(0, 150000); } catch (e) {}
      post('final2', p2);
    }
  }, 500);
})();
