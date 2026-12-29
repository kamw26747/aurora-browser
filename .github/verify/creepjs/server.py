#!/usr/bin/env python3
"""Host-side server for the upstream CreepJS page (fork kamw26747/creepjs docs/).

The emulator reaches it through `adb reverse tcp:18079 tcp:18079`
(http://localhost:18079 -> secure context, same as the fp-verify probe).

* static: docs/ of the pinned fork commit (CREEP_DOCS env, default /tmp/creepjs-docs)
* index.html is served with an extra <script src="/harvest.js"> injected so the
  page's own `window.Fingerprint` / `window.Creep` JSON is posted back verbatim.
* POST /result?name=<env>&stage=<stage> -> OUT/creep_<env>_<stage>.json
"""
import base64
import http.server
import json
import mimetypes
import os
import sys
import urllib.parse

HERE = os.path.dirname(os.path.abspath(__file__))
DOCS = os.environ.get("CREEP_DOCS", "/tmp/creepjs-docs")
OUT = sys.argv[1] if len(sys.argv) > 1 else "/tmp/creepjs-out"
PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 18079
HARVEST = open(os.path.join(HERE, "harvest.js"), "rb").read()
INJECT = (
    b"<script>window.__AURORA_NAME=%s;window.__AURORA_T0=%s;</script>"
    b"<script src=\"/harvest.js\"></script>\n</body>"
)


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def _send(self, code, ctype, data):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(data)

    def do_OPTIONS(self):
        self.send_response(204)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "*")
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        q = urllib.parse.parse_qs(u.query)
        if u.path == "/ping":
            return self._send(200, "text/plain", b"pong")
        if u.path == "/harvest.js":
            return self._send(200, "application/javascript; charset=utf-8", HARVEST)
        path = u.path
        if path in ("/", "/index.html"):
            name = (q.get("name") or ["unknown"])[0]
            with open(os.path.join(DOCS, "index.html"), "rb") as f:
                html = f.read()
            tag = INJECT % (json.dumps(name).encode(), str(int(__import__("time").time() * 1000)).encode())
            if b"</body>" in html:
                html = html.replace(b"</body>", tag, 1)
            else:
                html += tag
            return self._send(200, "text/html; charset=utf-8", html)
        rel = os.path.normpath(path.lstrip("/"))
        if rel.startswith("..") or os.path.isabs(rel):
            return self._send(404, "text/plain", b"not found")
        fp = os.path.join(DOCS, rel)
        if not os.path.isfile(fp):
            return self._send(404, "text/plain", b"not found")
        ctype = mimetypes.guess_type(fp)[0] or "application/octet-stream"
        if fp.endswith(".js"):
            ctype = "application/javascript; charset=utf-8"
        elif fp.endswith(".css"):
            ctype = "text/css; charset=utf-8"
        with open(fp, "rb") as f:
            data = f.read()
        return self._send(200, ctype, data)

    def do_POST(self):
        u = urllib.parse.urlparse(self.path)
        q = urllib.parse.parse_qs(u.query)
        n = int(self.headers.get("Content-Length", "0") or 0)
        raw = self.rfile.read(n) if n else b""
        name = (q.get("name") or ["unknown"])[0]
        stage = (q.get("stage") or ["data"])[0]
        safe = lambda s: "".join(c for c in s if c.isalnum() or c in "-_") or "unknown"
        os.makedirs(OUT, exist_ok=True)
        dst = os.path.join(OUT, "creep_%s_%s.json" % (safe(name), safe(stage)))
        with open(dst, "wb") as f:
            f.write(raw)
        return self._send(200, "text/plain", b"ok")


if __name__ == "__main__":
    http.server.ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
