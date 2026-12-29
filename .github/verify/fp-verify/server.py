#!/usr/bin/env python3
"""Host-side result server for the fp-verify probe (emulator reaches it via adb reverse tcp:18079)."""
import http.server
import json
import os
import sys
import urllib.parse

OUT = sys.argv[1] if len(sys.argv) > 1 else "/tmp/fp-verify-out"
PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 18079
HERE = os.path.dirname(os.path.abspath(__file__))
STATIC = {
    "/probe.html": ("probe.html", "text/html; charset=utf-8"),
    "/probe.js": ("probe.js", "application/javascript; charset=utf-8"),
}


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def _common(self, ctype, length):
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(length))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()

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
            body = b"pong"
            self.send_response(200)
            self._common("text/plain", len(body))
            self.wfile.write(body)
            return
        if u.path == "/headers":
            body = json.dumps(dict(self.headers.items())).encode()
            self.send_response(200)
            self._common("application/json", len(body))
            self.wfile.write(body)
            return
        name = (q.get("name") or [""])[0]
        if name:
            safe = "".join(c for c in name if c.isalnum() or c in "-_")
            os.makedirs(OUT, exist_ok=True)
            with open(os.path.join(OUT, "reqheaders_%s.json" % safe), "w") as f:
                json.dump(dict(self.headers.items()), f, indent=1)
        ent = STATIC.get(u.path)
        if not ent:
            self.send_response(404)
            self._common("text/plain", 9)
            self.wfile.write(b"not found")
            return
        with open(os.path.join(HERE, ent[0]), "rb") as f:
            data = f.read()
        self.send_response(200)
        self._common(ent[1], len(data))
        self.wfile.write(data)

    def do_POST(self):
        u = urllib.parse.urlparse(self.path)
        q = urllib.parse.parse_qs(u.query)
        n = int(self.headers.get("Content-Length", "0") or 0)
        raw = self.rfile.read(n)
        name = (q.get("name") or ["unknown"])[0]
        safe = "".join(c for c in name if c.isalnum() or c in "-_") or "unknown"
        os.makedirs(OUT, exist_ok=True)
        with open(os.path.join(OUT, "%s.json" % safe), "wb") as f:
            f.write(raw)
        body = b"ok"
        self.send_response(200)
        self._common("text/plain", len(body))
        self.wfile.write(body)


http.server.ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
