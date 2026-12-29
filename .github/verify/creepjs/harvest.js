/* Aurora creepjs-verify harvester.
 * Injected after the unmodified upstream CreepJS page scripts (docs/index.html).
 * It only reads what the page itself exposes: window.Fingerprint (fp JSON) and
 * window.Creep (stable creep JSON), plus screen.orientation and the rendered text.
 * Posts results back to the host server that served this page.
 */
(function () {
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
