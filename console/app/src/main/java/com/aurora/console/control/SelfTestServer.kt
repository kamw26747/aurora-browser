package com.aurora.console.control

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * 本机自检服务(127.0.0.1 临时端口)。内核启动后打开 `http://127.0.0.1:<port>/selftest?env=<envId>`,
 * 页面在**内核自己的进程**里采集 UA / UA-CH / 语言 / 时区 / 屏幕 / GPU 等实时读数,
 * 再 POST 回 `/report`。Console 收到回报就证明:内核确实按这份环境清单跑起来了。
 *
 * 只监听回环地址,无外部网络暴露;ServerSocket 用 0 号端口由内核分配,进程退出即失效。
 */
class SelfTestServer(
    private val onReport: (envId: String, report: JSONObject) -> Unit,
) {

    companion object {
        private const val MAX_BODY = 256 * 1024

        /** 自检页(自包含单文件,不引外部资源;样式用系统字体与安全色)。 */
        private val PAGE_TEMPLATE = """
<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Aurora 指纹自检</title>
<style>
  :root { color-scheme: light dark; }
  body { margin:0; padding:14px 16px 40px; font:14px/1.55 -apple-system, "Noto Sans CJK SC", sans-serif;
         background:#f6f7f9; color:#16181d; }
  h1 { font-size:18px; margin:4px 0 2px; }
  #state { font-size:13px; color:#5a6070; margin-bottom:10px; }
  .card { background:#fff; border:1px solid #e2e5ea; border-radius:10px; padding:10px 12px; margin-bottom:10px; }
  .k { font-size:12px; color:#6b7280; margin-bottom:2px; }
  .v { font-family: ui-monospace, Menlo, Consolas, monospace; font-size:13px; word-break:break-all; white-space:pre-wrap; }
  button { margin-top:4px; padding:8px 14px; font-size:14px; border-radius:8px;
           border:1px solid #c8ccd4; background:#fff; color:#16181d; }
  @media (prefers-color-scheme: dark) {
    body { background:#111318; color:#e6e8ee; }
    #state { color:#9aa1b2; }
    .card { background:#1b1e25; border-color:#2b2f3a; }
    .k { color:#8f96a8; }
    button { background:#222632; color:#e6e8ee; border-color:#3a4050; }
  }
</style>
</head>
<body>
<h1>Aurora 指纹自检</h1>
<div id="state">正在采集…</div>
<div id="rows"></div>
<button id="again" type="button">重新采集</button>
<script>
(function () {
  var ENV = __ENV__;
  var stateEl = document.getElementById('state');
  var rowsEl = document.getElementById('rows');

  function esc(s) {
    return String(s == null ? '' : s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
  }
  function add(label, value) {
    var d = document.createElement('div');
    d.className = 'card';
    d.innerHTML = '<div class="k">' + esc(label) + '</div><div class="v">' + esc(value) + '</div>';
    rowsEl.appendChild(d);
  }
  function joinBrands(list) {
    return (list || []).map(function (b) { return b.brand + ' ' + b.version; }).join(' / ');
  }

  async function collect() {
    var d = {
      envId: ENV,
      ua: navigator.userAgent,
      platform: navigator.platform,
      lang: navigator.language,
      langs: Array.prototype.slice.call(navigator.languages || []),
      intl: Intl.DateTimeFormat().resolvedOptions().locale,
      tz: Intl.DateTimeFormat().resolvedOptions().timeZone,
      offset: new Date().getTimezoneOffset(),
      screen: screen.width + 'x' + screen.height,
      dpr: devicePixelRatio,
      cores: navigator.hardwareConcurrency,
      mem: navigator.deviceMemory == null ? '未知' : navigator.deviceMemory,
      touch: navigator.maxTouchPoints
    };
    try {
      var c = document.createElement('canvas');
      var g = c.getContext('webgl') || c.getContext('experimental-webgl');
      if (g) {
        var ext = g.getExtension('WEBGL_debug_renderer_info');
        d.gpuVendor = ext ? g.getParameter(ext.UNMASKED_VENDOR_WEBGL) : g.getParameter(g.VENDOR);
        d.gpuRenderer = ext ? g.getParameter(ext.UNMASKED_RENDERER_WEBGL) : g.getParameter(g.RENDERER);
      } else {
        d.gpuVendor = 'WebGL 不可用';
        d.gpuRenderer = '';
      }
    } catch (e) { d.gpuVendor = 'err ' + e; }
    try {
      if (navigator.userAgentData) {
        d.uaMobile = navigator.userAgentData.mobile;
        var brands = joinBrands(navigator.userAgentData.brands);
        var h = await navigator.userAgentData.getHighEntropyValues([
          'model', 'platformVersion', 'fullVersionList', 'formFactors', 'architecture', 'bitness'
        ]);
        d.uaBrands = joinBrands(h.fullVersionList) || brands;
        d.uaModel = h.model || '';
        d.uaPlatformVersion = h.platformVersion || '';
        d.uaFormFactors = (h.formFactors || []).join(',');
        d.uaArch = (h.architecture || '') + ' ' + (h.bitness || '');
      } else {
        d.uaBrands = 'navigator.userAgentData 不可用';
      }
    } catch (e) { d.uaBrands = 'err ' + e; }
    return d;
  }

  function render(d) {
    rowsEl.innerHTML = '';
    add('User-Agent', d.ua);
    add('Platform', d.platform);
    add('语言 language / languages', d.lang + ' / ' + (d.langs || []).join(', '));
    add('Intl 默认 locale', d.intl);
    add('时区 / 偏移', d.tz + ' / ' + d.offset + ' 分钟');
    add('屏幕 / DPR', d.screen + ' @ ' + d.dpr);
    add('CPU 核心 / 内存 / 触点', d.cores + ' 核 / ' + d.mem + ' GB / ' + d.touch);
    add('GPU 厂商 / 渲染器', (d.gpuVendor || '') + ' | ' + (d.gpuRenderer || ''));
    add('UA-CH 品牌', d.uaBrands);
    add('UA-CH 机型 / 系统版本', (d.uaModel || '—') + ' / ' + (d.uaPlatformVersion || '—'));
    add('UA-CH 形态 / mobile / 架构', (d.uaFormFactors || '—') + ' · mobile=' + d.uaMobile + ' · ' + (d.uaArch || ''));
  }

  async function run() {
    stateEl.textContent = '正在采集…';
    var d = await collect();
    render(d);
    try {
      var res = await fetch('/report?env=' + encodeURIComponent(ENV), {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify(d)
      });
      stateEl.textContent = res.ok ? '已回报 Aurora Console，可以切回 Console 查看自检结果' : '回报失败: HTTP ' + res.status;
    } catch (e) {
      stateEl.textContent = '回报失败: ' + e;
    }
  }

  document.getElementById('again').addEventListener('click', run);
  run();
})();
</script>
</body>
</html>
"""

        /** 生成内嵌环境 ID 的自检页 HTML。 */
        fun buildPage(envId: String): String =
            PAGE_TEMPLATE.replace("__ENV__", JSONObject.quote(envId))
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var port: Int = 0
        private set

    @Volatile
    private var running: Boolean = false

    /** 启动(幂等)并返回监听端口。 */
    @Synchronized
    fun ensureStarted(): Int {
        if (running && port > 0) return port
        val ss = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        port = ss.localPort
        running = true
        Thread({ acceptLoop(ss) }, "aurora-selftest").apply { isDaemon = true }.start()
        return port
    }

    /** 某个环境的自检页地址(自动启动服务)。 */
    fun urlFor(envId: String): String {
        val p = ensureStarted()
        return "http://127.0.0.1:$p/selftest?env=" + URLEncoder.encode(envId, "UTF-8")
    }

    @Synchronized
    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        port = 0
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            val socket = try {
                ss.accept()
            } catch (_: Exception) {
                break
            }
            Thread({ handle(socket) }, "aurora-selftest-conn").apply { isDaemon = true }.start()
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 5000
            val input = socket.getInputStream()
            val head = readHead(input) ?: return
            val lines = head.split("\r\n")
            val requestLine = lines.firstOrNull().orEmpty().split(" ")
            val method = requestLine.getOrNull(0).orEmpty()
            val target = requestLine.getOrNull(1).orEmpty()
            val headers = HashMap<String, String>()
            for (line in lines.drop(1)) {
                val i = line.indexOf(':')
                if (i > 0) {
                    headers[line.substring(0, i).trim().lowercase()] =
                        line.substring(i + 1).trim()
                }
            }
            val out = socket.getOutputStream()
            when {
                method == "POST" && target.startsWith("/report") -> {
                    val len = headers["content-length"]?.toIntOrNull()
                        ?.coerceIn(0, MAX_BODY) ?: 0
                    val body = readExactly(input, len)
                    val env = queryParam(target, "env").orEmpty()
                    runCatching { JSONObject(body) }.onSuccess { obj ->
                        val envId = obj.optString("envId").ifBlank { env }
                        if (envId.isNotBlank()) runCatching { onReport(envId, obj) }
                    }
                    respond(
                        out, "204 No Content", "text/plain; charset=utf-8", ByteArray(0),
                        extraHeaders = "Access-Control-Allow-Origin: *\r\n",
                    )
                }

                method == "GET" && target.startsWith("/selftest") -> {
                    val envId = queryParam(target, "env").orEmpty()
                    val html = buildPage(envId).toByteArray(Charsets.UTF_8)
                    respond(out, "200 OK", "text/html; charset=utf-8", html)
                }

                else -> respond(out, "404 Not Found", "text/plain; charset=utf-8", ByteArray(0))
            }
        } catch (_: Exception) {
            // 浏览器可能随时断开(favicon / 取消加载),按连接级错误吞掉。
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readHead(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var match = 0
        val end = byteArrayOf(13, 10, 13, 10)
        while (buf.size() < 16 * 1024) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            if (b.toByte() == end[match]) {
                match++
                if (match == 4) return buf.toString("UTF-8")
            } else {
                match = if (b.toByte() == 13.toByte()) 1 else 0
            }
        }
        return null
    }

    private fun readExactly(input: InputStream, length: Int): String {
        val buf = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = input.read(buf, off, length - off)
            if (n <= 0) break
            off += n
        }
        return String(buf, 0, off, Charsets.UTF_8)
    }

    private fun respond(
        out: java.io.OutputStream,
        status: String,
        contentType: String,
        body: ByteArray,
        extraHeaders: String = "",
    ) {
        val head = "HTTP/1.1 $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n" +
            extraHeaders +
            "\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun queryParam(target: String, name: String): String? {
        val q = target.substringAfter('?', "")
        if (q.isEmpty()) return null
        for (pair in q.split('&')) {
            val i = pair.indexOf('=')
            val key = if (i >= 0) pair.substring(0, i) else pair
            if (key == name) {
                val value = if (i >= 0) pair.substring(i + 1) else ""
                return runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
            }
        }
        return null
    }
}
