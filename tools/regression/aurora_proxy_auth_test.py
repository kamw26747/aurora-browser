#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Aurora 0038 代理账密(407 自动应答)自测用 HTTP 代理(单文件、零依赖、Python 3.8+)。

用途:在电脑上跑一个"必须输入账号密码"的 HTTP 代理,手机和电脑连同一个 Wi-Fi,
在 Aurora Console 的环境里把代理指向这台电脑,验证内核 0038:
  - 浏览器第一次请求(无凭据)收到 407 Proxy Authentication Required;
  - 内核自动带上 Proxy-Authorization: Basic ... 重发,不再弹登录框;
  - 本脚本日志会打印每条请求的鉴权结果(无凭据 / 密码错误 / 通过),一眼可判。

支持:
  - 普通 HTTP 代理请求(GET http://host/path 绝对 URI);
  - HTTPS 隧道的 CONNECT host:443(浏览器先在 CONNECT 上完成 407 鉴权,再建 TLS)。

用法示例:
  python3 aurora-proxy-auth-test.py --port 8888 --user demo --pass secret123
  (Windows: py -3 aurora-proxy-auth-test.py --port 8888 --user demo --pass secret123)

只用于测试:凭据是明文命令行参数、代理本身不做访问控制,别对公网长期开放。
"""

import argparse
import base64
import socket
import socketserver
import sys
import threading
import time
from urllib.parse import urlsplit

REALM = "Aurora Proxy Auth Test"
CONNECT_TIMEOUT = 10
IO_TIMEOUT = 30

USER = "demo"
PASSWORD = "secret123"

_lock = threading.Lock()
_stats = {"none": 0, "bad": 0, "ok": 0}


def log(msg):
    ts = time.strftime("%H:%M:%S")
    with _lock:
        print("[%s] %s" % (ts, msg), flush=True)


def bump(kind):
    with _lock:
        _stats[kind] += 1
        return dict(_stats)


def local_ips():
    """尽量列出本机局域网 IP,方便在手机上填写代理 host。"""
    ips = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.settimeout(0.2)
        s.connect(("8.8.8.8", 80))  # 不发包,只让内核选出口地址
        ips.add(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            addr = info[4][0]
            if not addr.startswith("127."):
                ips.add(addr)
    except OSError:
        pass
    return sorted(ips)


def check_auth(header_value):
    """返回 'none' / 'bad' / 'ok'。只接受 Basic。"""
    if not header_value:
        return "none"
    parts = header_value.strip().split(None, 1)
    if len(parts) != 2 or parts[0].lower() != "basic":
        return "bad"
    try:
        raw = base64.b64decode(parts[1].strip()).decode("utf-8", "replace")
    except Exception:
        return "bad"
    if raw == "%s:%s" % (USER, PASSWORD):
        return "ok"
    return "bad"


def read_request_head(sock):
    """读到 \\r\\n\\r\\n 为止,返回 (起始行, [(name, value), ...], 剩余字节)。"""
    buf = b""
    while b"\r\n\r\n" not in buf:
        chunk = sock.recv(65536)
        if not chunk:
            break
        buf += chunk
        if len(buf) > 65536:
            break
    if b"\r\n\r\n" not in buf:
        return None, [], buf
    head, rest = buf.split(b"\r\n\r\n", 1)
    lines = head.decode("latin-1").split("\r\n")
    start = lines[0] if lines else ""
    headers = []
    for line in lines[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            headers.append((k.strip(), v.strip()))
    return start, headers, rest


def relay(src, dst):
    try:
        while True:
            data = src.recv(65536)
            if not data:
                break
            dst.sendall(data)
    except OSError:
        pass
    finally:
        try:
            dst.shutdown(socket.SHUT_WR)
        except OSError:
            pass


def split_host_port(target, default_port):
    if target.startswith("["):  # [::1]:443
        host, _, rest = target[1:].partition("]")
        port = rest.lstrip(":")
        return host, int(port) if port else default_port
    if target.count(":") == 1:
        host, port = target.rsplit(":", 1)
        return host, int(port)
    if target.count(":") > 1:  # 裸 IPv6
        return target, default_port
    return target, default_port


class Handler(socketserver.BaseRequestHandler):
    def handle(self):
        sock = self.request
        sock.settimeout(IO_TIMEOUT)
        peer = "%s:%d" % self.client_address[:2]
        try:
            start, headers, rest = read_request_head(sock)
        except OSError:
            return
        if not start:
            return
        parts = start.split()
        if len(parts) < 3:
            self._send(sock, 400, "Bad Request", b"bad request\n")
            return
        method, target, version = parts[0], parts[1], parts[2]
        hdrs = {k.lower(): v for k, v in headers}
        auth_header = hdrs.get("proxy-authorization", "")
        state = check_auth(auth_header)
        stats = bump(state)

        if state != "ok":
            reason = "无凭据" if state == "none" else "密码错误"
            log('%s %s %s %s -> 407 已发出挑战 (累计 无凭据=%d 错误=%d 通过=%d)'
                % (peer, reason, method, target, stats["none"], stats["bad"], stats["ok"]))
            self._send(
                sock, 407, "Proxy Authentication Required", b"proxy auth required\n",
                extra=["Proxy-Authenticate: Basic realm=\"%s\"" % REALM],
            )
            return

        log('%s 鉴权通过 %s %s -> 转发 (累计 无凭据=%d 错误=%d 通过=%d)'
            % (peer, method, target, stats["none"], stats["bad"], stats["ok"]))
        if method.upper() == "CONNECT":
            self._do_connect(sock, target, rest)
        else:
            self._do_http(sock, method, target, version, headers, rest)

    def _send(self, sock, code, reason, body, extra=None):
        head = ["HTTP/1.1 %d %s" % (code, reason)]
        head += (extra or [])
        head += [
            "Content-Type: text/plain; charset=utf-8",
            "Content-Length: %d" % len(body),
            "Proxy-Connection: close",
            "Connection: close",
        ]
        try:
            sock.sendall(("\r\n".join(head) + "\r\n\r\n").encode("latin-1") + body)
        except OSError:
            pass

    def _open_upstream(self, host, port):
        try:
            up = socket.create_connection((host, port), timeout=CONNECT_TIMEOUT)
            up.settimeout(IO_TIMEOUT)
            return up
        except OSError as e:
            log("  上游连接失败 %s:%d -> %s" % (host, port, e))
            return None

    def _do_connect(self, sock, target, rest):
        host, port = split_host_port(target, 443)
        up = self._open_upstream(host, port)
        if up is None:
            self._send(sock, 502, "Bad Gateway", b"cannot reach upstream\n")
            return
        try:
            sock.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
            if rest:
                up.sendall(rest)
            t = threading.Thread(target=relay, args=(sock, up), daemon=True)
            t.start()
            relay(up, sock)
            t.join(timeout=5)
        except OSError:
            pass
        finally:
            try:
                up.close()
            except OSError:
                pass

    def _do_http(self, sock, method, target, version, headers, rest):
        # 绝对 URI(或少数情况下的 CONNECT 之外相对 URI 兜底)
        if target.startswith("http://") or target.startswith("https://"):
            u = urlsplit(target)
            scheme = u.scheme
            host = u.hostname or ""
            port = u.port or (443 if scheme == "https" else 80)
            path = u.path or "/"
            if u.query:
                path += "?" + u.query
        else:
            self._send(sock, 400, "Bad Request", b"absolute URI required\n")
            return
        up = self._open_upstream(host, port)
        if up is None:
            self._send(sock, 502, "Bad Gateway", b"cannot reach upstream\n")
            return
        try:
            out = ["%s %s %s" % (method, path, version)]
            drop = {"proxy-authorization", "proxy-connection", "connection",
                    "keep-alive", "transfer-encoding", "content-length"}
            for k, v in headers:
                lk = k.lower()
                if lk in drop:
                    continue
                out.append("%s: %s" % (k, v))
            # 统一按上游可识别的方式重发:保留原始 body 由 rest 之后继续转发,
            # 因此这里补齐 Content-Length(若有)并强制关闭连接(一条请求一条连接)。
            clen = None
            for k, v in headers:
                if k.lower() == "content-length":
                    clen = v
                    break
            if clen is not None:
                out.append("Content-Length: %s" % clen)
            out.append("Connection: close")
            up.sendall(("\r\n".join(out) + "\r\n\r\n").encode("latin-1") + rest)
            t = threading.Thread(target=relay, args=(sock, up), daemon=True)
            t.start()
            relay(up, sock)
            t.join(timeout=5)
        except OSError:
            pass
        finally:
            try:
                up.close()
            except OSError:
                pass


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


def main():
    global USER, PASSWORD
    ap = argparse.ArgumentParser(description="Aurora 0038 代理账密自测代理(HTTP Basic 407)")
    ap.add_argument("--host", default="0.0.0.0", help="监听地址,默认 0.0.0.0(同 Wi-Fi 手机可访问)")
    ap.add_argument("--port", type=int, default=8888, help="监听端口,默认 8888")
    ap.add_argument("--user", default=USER, help="代理用户名,默认 demo")
    ap.add_argument("--pass", dest="password", default=PASSWORD, help="代理密码,默认 secret123")
    args = ap.parse_args()
    USER, PASSWORD = args.user, args.password

    try:
        sys.stdout.reconfigure(line_buffering=True)
    except Exception:
        pass

    srv = Server((args.host, args.port), Handler)
    print("=" * 64)
    print("Aurora 代理账密自测代理已启动")
    print("  监听: %s:%d   账号: %s   密码: %s" % (args.host, args.port, USER, PASSWORD))
    for ip in local_ips():
        print("  手机里代理 host 填: %s   端口: %d" % (ip, args.port))
    print("  代理类型选 HTTP(Console 里 SOCKS5 不支持账密);HTTPS 目标会自动走 CONNECT")
    print("  说明:第一条无凭据请求会收到 407,内核 0038 应自动带凭据重发,日志出现「鉴权通过」即成功")
    print("  按 Ctrl+C 退出")
    print("=" * 64)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        print()
        print("退出。累计: 无凭据=%d 错误=%d 通过=%d" % (_stats["none"], _stats["bad"], _stats["ok"]))
    finally:
        srv.server_close()


if __name__ == "__main__":
    main()
