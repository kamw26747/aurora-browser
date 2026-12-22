#!/usr/bin/env node
// device-regress.mjs — 在 Android 设备(真机或 ReDroid)上自动跑指纹回归页
//
// 做的事(每个场景 × 每次重复):
//   1. 起本地静态 HTTP 服务 + `adb reverse`,把 aurora-report.html?auto=1 提供给设备;
//   2. `am force-stop` 后带 `--esa commandLineArgs` 冷启动 content_shell_apk(或 chrome);
//      (`--env-extras` 时改传 `aurora.envId`/`aurora.envSwitches`,验证 0030 的持久 Profile 路径);
//   3. 通过 DevTools 协议(CDP)等页面采集完成,取回 JSON 存盘;
//   4. 比较同一场景跨冷启动的 overall_hash 是否一致、不同场景是否不同。
//
// 无 npm 依赖(Node >= 22 自带 fetch/WebSocket)。用法见 --help 或 README.md。

import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ---------------------------------------------------------------------------
// 参数
// ---------------------------------------------------------------------------
function parseArgs(argv) {
  const o = {
    serial: '127.0.0.1:5555',
    apk: '',
    package: 'org.chromium.content_shell_apk',
    activity: 'org.chromium.content_shell_apk/.ContentShellActivity',
    page: path.join(HERE, 'aurora-report.html'),
    scenarios: path.join(HERE, 'scenarios.json'),
    out: path.join(HERE, 'device-out'),
    port: 8123,
    devtoolsPort: 9222,
    timeout: 240,
    settleMs: 0,
    repeat: 2,
    only: '',
    clearData: false,
    envExtras: false,
    compare: true,
    screenshot: true,
    help: false,
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    const next = () => {
      if (i + 1 >= argv.length) throw new Error(`参数 ${a} 缺少值`);
      return argv[++i];
    };
    switch (a) {
      case '--serial': o.serial = next(); break;
      case '--apk': o.apk = next(); break;
      case '--package': o.package = next(); break;
      case '--activity': o.activity = next(); break;
      case '--page': o.page = next(); break;
      case '--scenarios': o.scenarios = next(); break;
      case '--out': o.out = next(); break;
      case '--port': o.port = Number(next()); break;
      case '--devtools-port': o.devtoolsPort = Number(next()); break;
      case '--timeout': o.timeout = Number(next()); break;
      case '--settle-ms': o.settleMs = Number(next()); break;
      case '--repeat': o.repeat = Number(next()); break;
      case '--only': o.only = next(); break;
      case '--clear-data': o.clearData = true; break;
      case '--env-extras': o.envExtras = true; break;
      case '--no-compare': o.compare = false; break;
      case '--no-screenshot': o.screenshot = false; break;
      case '-h': case '--help': o.help = true; break;
      default: throw new Error(`未知参数: ${a}`);
    }
  }
  return o;
}

const HELP = `用法: node tools/regression/device-regress.mjs [选项]

  --serial <s>        adb 序列号(默认 127.0.0.1:5555)
  --apk <file>        先 adb install -r 这个 APK(可选)
  --package <pkg>     目标包名(默认 org.chromium.content_shell_apk)
  --activity <comp>   目标组件(默认 org.chromium.content_shell_apk/.ContentShellActivity)
  --page <file>       回归页路径(默认同目录 aurora-report.html)
  --scenarios <file>  场景文件(默认同目录 scenarios.json)
  --only <name>       只跑指定场景
  --clear-data        开始前 pm clear 目标包(做持久化/隔离对比时需要干净起点)
  --env-extras        按内核 0030 契约启动:环境开关传 aurora.envSwitches + aurora.envId
                      (内核写清单 + --user-data-dir=<envId>/profile),仅调试端口走 commandLineArgs
  --out <dir>         输出目录(默认同目录 device-out/,已被 .gitignore 忽略)
  --port <n>          本地 HTTP 端口(默认 8123)
  --devtools-port <n> 本地 CDP 转发端口(默认 9222)
  --timeout <sec>     单次冷启动到采集完成的超时(默认 240)
  --settle-ms <ms>    采集完成后在页面上停留多久再 force-stop(默认 0;排查 cookie 落盘/定时 flush 时用)
  --repeat <n>        每个场景冷启动采集次数(默认 2)
  --no-compare        只采集不判定
  --no-screenshot     不存每次运行的截图
`;

// ---------------------------------------------------------------------------
// adb 封装
// ---------------------------------------------------------------------------
function findAdb() {
  const cands = [];
  if (process.env.AURORA_ADB) cands.push(process.env.AURORA_ADB);
  if (process.env.ANDROID_HOME) cands.push(path.join(process.env.ANDROID_HOME, 'platform-tools', 'adb'));
  if (process.env.ANDROID_SDK_ROOT) cands.push(path.join(process.env.ANDROID_SDK_ROOT, 'platform-tools', 'adb'));
  cands.push('/root/android-sdk/platform-tools/adb', '/root/platform-tools/adb', 'adb');
  for (const c of cands) {
    if (!c) continue;
    if (c === 'adb') {
      const r = spawnSync('adb', ['version'], { encoding: 'utf8' });
      if (r.status === 0) return 'adb';
      continue;
    }
    if (fs.existsSync(c)) return c;
  }
  throw new Error('找不到 adb:设置 AURORA_ADB 或 ANDROID_HOME,或把 adb 加进 PATH');
}

class Adb {
  constructor(serial, bin) {
    this.serial = serial;
    this.bin = bin;
  }
  run(args, timeoutMs = 60000) {
    const r = spawnSync(this.bin, ['-s', this.serial, ...args], {
      encoding: 'utf8',
      timeout: timeoutMs,
      maxBuffer: 64 * 1024 * 1024,
    });
    return { status: r.status, stdout: r.stdout || '', stderr: r.stderr || '', error: r.error };
  }
  // 整条 shell 命令字符串(自行做单引号转义,避免 adb 参数拼接差异)
  shell(cmd, timeoutMs) {
    const r = this.run(['shell', cmd], timeoutMs);
    if (r.status !== 0) {
      throw new Error(`adb shell 失败(${r.status}): ${cmd}\n${r.stderr || r.stdout}`.slice(0, 800));
    }
    return r.stdout.replace(/\r/g, '');
  }
  install(apk) {
    const r = this.run(['install', '-r', apk], 300000);
    if (r.status !== 0 || !/Success/i.test(r.stdout + r.stderr)) {
      throw new Error(`安装失败: ${(r.stdout + r.stderr).slice(0, 800)}`);
    }
  }
}

const shq = (s) => `'${String(s).replace(/'/g, `'\\''`)}'`;

// ---------------------------------------------------------------------------
// 本地静态服务 + adb reverse
// ---------------------------------------------------------------------------
async function startStaticServer(pageFile, port, headerLog) {
  const html = fs.readFileSync(pageFile);
  for (let p = port; p < port + 20; p++) {
    const srv = http.createServer((req, res) => {
      const u = (req.url || '/').split('?')[0];
      // 记录页面导航请求的协议层请求头:0027 的 Accept-Language 与 0004b 的 UA-CH
      // 在页面 JS 里读不到,只能由服务端观测(每次 runOnce 开始前清空)。
      if (headerLog && (u === '/aurora-report.html' || u === '/')) {
        headerLog.push({
          path: u,
          userAgent: String(req.headers['user-agent'] || ''),
          acceptLanguage: String(req.headers['accept-language'] || ''),
          secChUa: String(req.headers['sec-ch-ua'] || ''),
          secChUaMobile: String(req.headers['sec-ch-ua-mobile'] || ''),
          secChUaPlatform: String(req.headers['sec-ch-ua-platform'] || ''),
        });
      }
      if (u === '/aurora-report.html' || u === '/') {
        res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' });
        res.end(html);
      } else if (u === '/favicon.ico') {
        res.writeHead(204);
        res.end();
      } else {
        res.writeHead(404);
        res.end('not found');
      }
    });
    const ok = await new Promise((resolve) => {
      srv.once('error', () => resolve(false));
      srv.listen(p, '127.0.0.1', () => resolve(true));
    });
    if (ok) return { srv, port: p };
  }
  throw new Error('本地端口 8123~8142 都被占用');
}

// ---------------------------------------------------------------------------
// CDP
// ---------------------------------------------------------------------------
class Cdp {
  constructor(wsUrl) {
    this.ws = new WebSocket(wsUrl);
    this.id = 1;
    this.pending = new Map();
    this.ws.onmessage = (ev) => {
      let m;
      try { m = JSON.parse(ev.data); } catch { return; }
      if (m.id && this.pending.has(m.id)) {
        this.pending.get(m.id)(m);
        this.pending.delete(m.id);
      }
    };
  }
  open(timeoutMs = 10000) {
    return new Promise((res, rej) => {
      const t = setTimeout(() => rej(new Error('CDP WebSocket 连接超时')), timeoutMs);
      this.ws.onopen = () => { clearTimeout(t); res(); };
      this.ws.onerror = (e) => { clearTimeout(t); rej(new Error('CDP WebSocket 连接失败')); };
    });
  }
  send(method, params = {}, timeoutMs = 30000) {
    return new Promise((res, rej) => {
      const id = this.id++;
      const t = setTimeout(() => {
        this.pending.delete(id);
        rej(new Error(`CDP ${method} 超时`));
      }, timeoutMs);
      this.pending.set(id, (m) => { clearTimeout(t); res(m); });
      this.ws.send(JSON.stringify({ id, method, params }));
    });
  }
  close() {
    try { this.ws.close(); } catch {}
  }
}

async function waitForPage(devtoolsBase, needle, deadline) {
  let lastErr = '';
  while (Date.now() < deadline) {
    try {
      const r = await fetch(`${devtoolsBase}/json/list`, { signal: AbortSignal.timeout(3000) });
      const list = await r.json();
      // 优先选 URL 命中回归页的 page;退而求其次取第一个 page。
      const page = list.find((t) => t.type === 'page' && (t.url || '').includes(needle)) ||
        list.find((t) => t.type === 'page');
      if (page && page.webSocketDebuggerUrl) return page;
    } catch (e) {
      lastErr = String(e && e.message || e);
    }
    await sleep(1000);
  }
  throw new Error(`等不到 DevTools page 目标: ${lastErr}`);
}

async function collectFromPage(cdp, timeoutMs) {
  await cdp.send('Runtime.enable');
  const deadline = Date.now() + timeoutMs;
  let lastStatus = '';
  while (Date.now() < deadline) {
    const r = await cdp.send('Runtime.evaluate', {
      expression: `(() => {
        try {
          if (typeof lastJson !== 'undefined' && lastJson) return lastJson;
          const el = document.getElementById('out');
          return el ? el.textContent : '';
        } catch (e) { return 'ERR:' + e; }
      })()`,
      returnByValue: true,
    });
    const text = String(r?.result?.result?.value ?? '');
    if (text.startsWith('{')) {
      try {
        return JSON.parse(text);
      } catch (e) {
        throw new Error(`页面输出不是合法 JSON: ${e.message}; 开头: ${text.slice(0, 200)}`);
      }
    }
    if (text && !text.startsWith('ERR:')) {
      // #out 只会在采集失败时写入非 JSON 的错误文本
      throw new Error(`页面采集失败: ${text.slice(0, 400)}`);
    }
    const st = await cdp.send('Runtime.evaluate', {
      expression: `(document.getElementById('status') || {}).textContent || ''`,
      returnByValue: true,
    });
    lastStatus = String(st?.result?.result?.value ?? '');
    await sleep(1000);
  }
  throw new Error(`采集超时(${timeoutMs}ms), 状态: ${lastStatus || '(无)'}`);
}

// ---------------------------------------------------------------------------
// 单次运行
// ---------------------------------------------------------------------------
async function runOnce(ctx, scenario, repeatIdx) {
  const { opt, adb, url, queue } = ctx;
  if (ctx.headerLog) ctx.headerLog.length = 0;
  const t0 = Date.now();
  const logs = [];
  const tag = `${scenario.name}#${repeatIdx}`;
  console.log(`\n[${tag}] 冷启动 …`);

  // 1) 确保干净进程
  adb.run(['shell', `am force-stop ${shq(opt.package)}`]);
  await sleep(800);

  // 2) 启动(带 commandLineArgs)。content_shell_apk 的入口是 Intent extra
  //    "commandLineArgs"(String[]),见 ContentShellActivity.getCommandLineParamsFromIntent;
  //    DevTools 端口不是场景指纹的一部分,统一自动注入,避免每个场景重复写。
  const args = [...(scenario.switches || [])];
  const injected = [];
  if (!args.some((a) => a.startsWith('--remote-debugging-port'))) {
    const flag = `--remote-debugging-port=${opt.devtoolsPort}`;
    args.push(flag);
    injected.push(flag);
  }
  let startCmd = `am start -n ${shq(opt.activity)} -a android.intent.action.VIEW -d ${shq(url)}`;
  const rejectComma = (list) => {
    for (const a of list) {
      if (String(a).includes(',')) throw new Error(`开关不能含逗号(--esa 分隔符): ${a}`);
    }
  };
  // --env-extras:走 0030 契约——指纹开关放 aurora.envSwitches(内核写清单 +
  // --user-data-dir=<envDir>/profile),其余开关(devtools 端口、测试夹具如
  // --use-fake-device-for-media-stream)放 commandLineArgs。默认仍走 M1 的
  // commandLineArgs 全量直传。
  // 注意:内核 0028 的 kAllowedEnvSwitches 只收指纹开关,夹具开关进清单会被
  // 白名单丢弃(浏览器进程的 media 代码看不到 fake 开关),所以必须走命令行。
  const isEnvSwitch = (a) => {
    const s = String(a);
    return (
      s.startsWith('--fingerprint') ||
      s.startsWith('--fingerprinting-') ||
      s === '--disable-spoofing' ||
      s.startsWith('--timezone=')
    );
  };
  let envId = '';
  if (opt.envExtras) {
    envId = scenario.envId || `env_${String(scenario.name).replace(/[^A-Za-z0-9]/g, '_')}`;
    const debugSwitches = injected.slice();
    const envSwitches = (scenario.switches || []).filter((a) => {
      if (isEnvSwitch(a)) return true;
      debugSwitches.push(a);
      return false;
    });
    rejectComma(envSwitches);
    rejectComma(debugSwitches);
    if (envSwitches.length) {
      startCmd += ` --esa aurora.envSwitches ${shq(envSwitches.join(','))}`;
    }
    if (debugSwitches.length) {
      startCmd += ` --esa commandLineArgs ${shq(debugSwitches.join(','))}`;
    }
    startCmd += ` --es aurora.envId ${shq(envId)}`;
  } else if (args.length) {
    rejectComma(args);
    startCmd += ` --esa commandLineArgs ${shq(args.join(','))}`;
  }
  const started = adb.run(['shell', startCmd], 120000);
  if (started.status !== 0) {
    throw new Error(`am start 失败: ${(started.stderr || started.stdout).slice(0, 600)}`);
  }
  logs.push((started.stdout || '').trim());

  // 3) 转发 devtools 端口。content_shell 监听 tcp:devtoolsPort;
  //    若拿不到目标再退回 abstract unix socket(webview_devtools_remote_*/content_shell_devtools_remote)。
  adb.run(['forward', '--remove', `tcp:${opt.devtoolsPort}`]);
  let forwardSpec = `tcp:${opt.devtoolsPort}`;
  adb.run(['forward', `tcp:${opt.devtoolsPort}`, forwardSpec]);
  const devtoolsBase = `http://127.0.0.1:${opt.devtoolsPort}`;
  const deadline = Date.now() + opt.timeout * 1000;

  // 轮询:先看 tcp 转发,失败若干秒后再探测 unix socket
  let page = null;
  let sockTried = false;
  let missPid = 0;
  while (Date.now() < deadline && !page) {
    try {
      page = await waitForPage(devtoolsBase, 'aurora-report.html', Date.now() + 2000);
    } catch {}
    if (page) break;
    // 启动 10s 后开始盯进程:连续 4 次查不到 pid 说明启动即崩(如 ABI/转译不匹配),
    // 立刻抓 logcat 关键行报错,不要白等到超时。
    if (Date.now() - t0 > 10000) {
      const p = adb.run(['shell', `pidof ${opt.package}`]).stdout.trim();
      if (!p) missPid += 1; else missPid = 0;
      if (missPid >= 4) {
        let crash = '';
        try {
          const log = adb.run(['shell', 'logcat -d -t 400']).stdout.split('\n');
          crash = log
            .filter((l) => /FATAL EXCEPTION|AndroidRuntime|UnsatisfiedLinkError|SIGSEGV|SIGABRT|dlopen failed|Process: .* died/i.test(l))
            .slice(-10).join('\n');
        } catch {}
        adb.run(['shell', `am force-stop ${shq(opt.package)}`]);
        throw new Error(`启动后进程不存在(疑似崩溃或 native 库加载失败):\n${crash || '(logcat 未匹配到明显崩溃行)'}`);
      }
    }
    if (!sockTried && Date.now() > t0 + 8000) {
      sockTried = true;
      try {
        const unix = adb.run(['shell', 'cat /proc/net/unix']).stdout;
        const m = unix.split('\n').find((l) => /devtools/i.test(l));
        if (m) {
          const name = m.trim().split(/\s+/).pop() || '';
          const bare = name.replace(/^@/, '');
          if (bare) {
            adb.run(['forward', `tcp:${opt.devtoolsPort}`, `localabstract:${bare}`]);
            logs.push(`改用 localabstract:${bare} 转发 DevTools`);
            page = await waitForPage(devtoolsBase, 'aurora-report.html', Date.now() + 5000).catch(() => null);
          }
        }
      } catch {}
    }
    if (!page) await sleep(500);
  }
  if (!page) throw new Error(`等待页面超时(${opt.timeout}s): DevTools 未出现目标`);

  // 4) 采集
  const cdp = new Cdp(page.webSocketDebuggerUrl);
  await cdp.open();
  let result;
  try {
    result = await collectFromPage(cdp, Math.max(10000, deadline - Date.now()));
  } finally {
    cdp.close();
  }
  const durationMs = Date.now() - t0;

  // 5) 可选诊断信息:进程 cmdline 是否真带上了开关
  let cmdline = '';
  try {
    const pid = adb.shell(`pidof ${opt.package}`).trim().split(/\s+/)[0];
    if (pid) {
      const raw = adb.run(['shell', `tr '\\0' ' ' < /proc/${pid}/cmdline`]).stdout.trim();
      cmdline = raw;
    }
  } catch {}
  if (opt.envExtras) {
    if (cmdline && !cmdline.includes('user-data-dir')) {
      logs.push('警告: 进程 cmdline 未见 --user-data-dir,0030 环境 Profile 可能未生效');
    }
  } else if (args.length && cmdline && !cmdline.includes('--fingerprint') && !cmdline.includes(args[0].split('=')[0])) {
    logs.push('警告: 进程 cmdline 未见预期开关,commandLineArgs 可能未生效');
  }

  // 6) 页面展示态截图(排查用,不参与判定)
  let shotPath = '';
  if (opt.screenshot) {
    shotPath = path.join(opt.out, `${scenario.name}.${repeatIdx}.png`);
    try {
      const r = spawnSync(adb.bin, ['-s', opt.serial, 'exec-out', 'screencap', '-p'], {
        maxBuffer: 32 * 1024 * 1024,
      });
      if (r.status === 0 && r.stdout && r.stdout.length > 1000) fs.writeFileSync(shotPath, r.stdout);
      else shotPath = '';
    } catch { shotPath = ''; }
  }

  // 7) 存盘
  const rawPath = path.join(opt.out, `${scenario.name}.${repeatIdx}.json`);
  fs.writeFileSync(rawPath, JSON.stringify({
    scenario: scenario.name,
    repeat: repeatIdx,
    switches: args,
    injected_switches: injected,
    env_mode: opt.envExtras ? 'extras' : 'commandline',
    env_id: envId || null,
    duration_ms: durationMs,
    cmdline_seen: cmdline,
    net: ctx.headerLog && ctx.headerLog.length ? ctx.headerLog[ctx.headerLog.length - 1] : null,
    result,
  }, null, 2));

  const errs = Object.entries(result).filter(([, v]) => v && v.error).map(([k, v]) => `${k}: ${v.error}`);
  console.log(`[${tag}] ${Math.round(durationMs / 1000)}s overall=${result.overall_hash}` +
    (errs.length ? ` · 段异常: ${errs.join('; ')}` : ''));
  // 可选:停留一段时间再强杀(Chromium 的 SQLite cookie 有批量落盘/定时 flush,
  // force-stop 太快可能来不及写盘;做持久化排查时用 --settle-ms 验证)
  if (opt.settleMs > 0) await sleep(opt.settleMs);
  // 结束进程,释放(尤其是软件渲染/转译环境下的)内存
  adb.run(['shell', `am force-stop ${shq(opt.package)}`]);

  return {
    scenario: scenario.name,
    repeat: repeatIdx,
    env_mode: opt.envExtras ? 'extras' : 'commandline',
    env_id: envId || null,
    overall_hash: result.overall_hash,
    hashes: result.hashes || {},
    errors: Object.fromEntries(Object.entries(result).filter(([, v]) => v && v.error).map(([k, v]) => [k, String(v.error)])),
    env: result.env ? {
      userAgent: result.env.userAgent,
      platform: result.env.platform,
      language: result.env.language,
      languages: result.env.languages,
      locale: result.env.locale,
      timezone: result.env.timezone,
      screen: result.env.screen,
      viewport: result.env.viewport,
      consistency: result.env.consistency,
      devicePixelRatio: result.env.devicePixelRatio,
      uaHigh: result.env.uaData && result.env.uaData.high ? {
        platformVersion: result.env.uaData.high.platformVersion,
        model: result.env.uaData.high.model,
        formFactors: result.env.uaData.high.formFactors,
        brands: result.env.uaData.high.brands,
      } : null,
    } : null,
    webrtc: result.webrtc ? {
      rawLocalIps: result.webrtc.rawLocalIps,
      mdns: result.webrtc.mdnsCandidates,
      count: result.webrtc.candidateCount,
    } : null,
    net: ctx.headerLog && ctx.headerLog.length ? ctx.headerLog[ctx.headerLog.length - 1] : null,
    persistence: result.persistence ? {
      nonce: result.persistence.nonce,
      before: result.persistence.before,
      readbackOk: result.persistence.readbackOk,
      errors: result.persistence.errors,
      secureContext: result.persistence.secureContext,
    } : null,
    threads: result.threads ? {
      consistency: result.threads.consistency,
      allConsistent: result.threads.allConsistent,
      fieldMatches: result.threads.fieldMatches,
      errors: result.threads.errors,
    } : null,
    file: path.basename(rawPath),
    screenshot: shotPath ? path.basename(shotPath) : '',
    duration_ms: durationMs,
    logs,
  };
}

// ---------------------------------------------------------------------------
// 比较
// ---------------------------------------------------------------------------
function uniq(arr) { return [...new Set(arr)]; }

function matchBefore(before, nonce) {
  // 三个存储里任意一个读回上一轮 nonce 即认为"持久化生效"
  if (!before || !nonce) return false;
  return before.cookie === nonce || before.localStorage === nonce || before.idb === nonce;
}

function compare(scenarioRuns, names, prevClean) {
  const out = { per_scenario: {}, pairs: [], isolation: { leaks: [], ok: true }, ok: true };
  for (const [name, runs] of Object.entries(scenarioRuns)) {
    const overalls = runs.map((r) => r.overall_hash);
    const stable = uniq(overalls).length === 1;
    const sections = Object.keys(runs[0]?.hashes || {});
    const unstableSections = sections.filter((k) => uniq(runs.map((r) => r.hashes[k])).length > 1);
    // 持久化:同一场景的 run[i] 应能读回 run[i-1] 的 nonce(cookie/localStorage/idb)
    const persist = [];
    for (let i = 1; i < runs.length; i++) {
      const prevNonce = runs[i - 1].persistence && runs[i - 1].persistence.nonce;
      const before = runs[i].persistence && runs[i].persistence.before;
      persist.push({
        from: `${name}#${i}`, to: `${name}#${i + 1}`,
        cookie: !!before && before.cookie === prevNonce,
        localStorage: !!before && before.localStorage === prevNonce,
        idb: !!before && before.idb === prevNonce,
        any: matchBefore(before, prevNonce),
      });
    }
    const sameEnvPersist = persist.length === 0 ? null : persist.every((p) => p.any);
    // 线程一致性:每次运行都应 main==iframe && main==worker
    const threadsOk = runs.every((r) => r.threads && r.threads.allConsistent);
    out.per_scenario[name] = {
      stable, overall_hash: overalls[0], all_overall: overalls, unstable_sections: unstableSections,
      persistence: persist, same_env_persist: sameEnvPersist, threads_consistent: threadsOk,
      readback_ok: runs.every((r) => r.persistence && r.persistence.readbackOk &&
        r.persistence.readbackOk.cookie && r.persistence.readbackOk.localStorage && r.persistence.readbackOk.idb),
    };
    if (!stable) out.ok = false;
  }
  // 跨环境隔离:场景切换后的首次运行,不应读回上一个场景的 nonce(现状 M1 共用目录会泄漏)
  for (let i = 1; i < names.length; i++) {
    const prevRuns = scenarioRuns[names[i - 1]] || [];
    const prevNonces = prevRuns.map((r) => r.persistence && r.persistence.nonce).filter(Boolean);
    const cur = scenarioRuns[names[i]] && scenarioRuns[names[i]][0];
    const before = cur && cur.persistence && cur.persistence.before;
    if (!before) continue;
    const leaks = Object.keys(before).filter((k) => prevNonces.includes(before[k]));
    if (leaks.length) {
      out.isolation.leaks.push({ from: names[i - 1], to: names[i], storages: leaks });
      out.isolation.ok = false;
    }
  }
  for (let i = 0; i < names.length; i++) {
    for (let j = i + 1; j < names.length; j++) {
      const a = scenarioRuns[names[i]][0];
      const b = scenarioRuns[names[j]][0];
      if (!a || !b) continue;
      const diff = Object.keys(a.hashes || {}).filter((k) => a.hashes[k] !== b.hashes[k]);
      const same = a.overall_hash === b.overall_hash;
      out.pairs.push({
        a: names[i], b: names[j],
        overall_diff: !same,
        diff_sections: diff,
        same_sections: Object.keys(a.hashes || {}).filter((k) => a.hashes[k] === b.hashes[k]),
      });
      if (same) out.ok = false; // 不同环境 overall_hash 相同 = 指纹没变,判定失败
    }
  }
  return out;
}

// ---------------------------------------------------------------------------
// main
// ---------------------------------------------------------------------------
async function main() {
  const opt = parseArgs(process.argv.slice(2));
  if (opt.help) { console.log(HELP); return 0; }

  if (!fs.existsSync(opt.page)) throw new Error(`找不到回归页: ${opt.page}`);
  if (!fs.existsSync(opt.scenarios)) throw new Error(`找不到场景文件: ${opt.scenarios}`);
  const sc = JSON.parse(fs.readFileSync(opt.scenarios, 'utf8'));
  if (sc.package && opt.package === 'org.chromium.content_shell_apk') opt.package = sc.package;
  if (sc.activity && opt.activity === 'org.chromium.content_shell_apk/.ContentShellActivity') opt.activity = sc.activity;

  let scenarios = sc.scenarios || [];
  if (opt.only) scenarios = scenarios.filter((s) => s.name === opt.only);
  if (!scenarios.length) throw new Error('没有可跑的场景(检查 --only / scenarios.json)');

  fs.mkdirSync(opt.out, { recursive: true });
  fs.rmSync(path.join(opt.out, 'summary.json'), { force: true });

  const adbBin = findAdb();
  const adb = new Adb(opt.serial, adbBin);
  const dev = adb.run(['get-state']);
  if (dev.status !== 0 || !/device/.test(dev.stdout)) {
    throw new Error(`设备 ${opt.serial} 不可用: ${(dev.stdout + dev.stderr).trim()} (先 adb connect ${opt.serial})`);
  }
  console.log(`设备: ${opt.serial} · 包: ${opt.package} · 页面: ${path.basename(opt.page)} · 场景: ${scenarios.map((s) => s.name).join(', ')}`);

  if (opt.apk) {
    console.log(`安装 ${opt.apk} …`);
    adb.install(opt.apk);
  }
  if (opt.clearData) {
    const cleared = adb.run(['shell', `pm clear ${shq(opt.package)}`]);
    console.log(`pm clear ${opt.package}: ${(cleared.stdout + cleared.stderr).trim()}`);
  }

  const headerLog = [];
  const { srv, port } = await startStaticServer(opt.page, opt.port, headerLog);
  const rev = adb.run(['reverse', `tcp:${port}`, `tcp:${port}`]);
  if (rev.status !== 0) {
    srv.close();
    throw new Error(`adb reverse 失败: ${(rev.stdout + rev.stderr).trim()}`);
  }
  const url = `http://localhost:${port}/aurora-report.html?auto=1`;
  const ctx = { opt, adb, url, headerLog };

  const scenarioRuns = {};
  const resultByName = {};
  try {
    for (const scenario of scenarios) {
      const runs = [];
      for (let r = 1; r <= opt.repeat; r++) {
        const rec = await runOnce(ctx, scenario, r);
        runs.push(rec);
        resultByName[scenario.name] = rec;
      }
      scenarioRuns[scenario.name] = runs;
    }
  } finally {
    adb.run(['reverse', '--remove', `tcp:${port}`]);
    adb.run(['forward', '--remove', `tcp:${opt.devtoolsPort}`]);
    srv.close();
  }

  const names = scenarios.map((s) => s.name);
  const cmp = opt.compare ? compare(scenarioRuns, names, !!opt.clearData) : null;

  const summary = {
    generated_at: new Date().toISOString(),
    serial: opt.serial,
    package: opt.package,
    activity: opt.activity,
    page: opt.page,
    repeat: opt.repeat,
    scenarios: scenarios.map((s) => ({
      name: s.name,
      switches: s.switches || [],
      runs: scenarioRuns[s.name],
    })),
    comparison: cmp,
  };
  fs.writeFileSync(path.join(opt.out, 'summary.json'), JSON.stringify(summary, null, 2));

  // 终端摘要
  console.log('\n================ 结果 ================');
  for (const name of names) {
    const runs = scenarioRuns[name];
    const s = cmp ? cmp.per_scenario[name] : null;
    console.log(`${name}: overall=${runs[0].overall_hash}` +
      (runs.length > 1 ? ` · 重复 ${runs.map((r) => r.overall_hash).join(' / ')}` : '') +
      (s ? (s.stable ? ' · 稳定 ✓' : ` · 不稳定 ✗ (${s.unstable_sections.join(', ') || '?'})`) : ''));
    const e = runs[0].env;
    if (e) {
      console.log(`   UA=${e.userAgent}`);
      console.log(`   tz=${e.timezone} screen=${JSON.stringify(e.screen)} viewport=${JSON.stringify(e.viewport)} dpr=${e.devicePixelRatio}`);
      if (e.uaHigh) console.log(`   uaHigh=${JSON.stringify(e.uaHigh)}`);
      const net = runs[0].net;
      if (net) console.log(`   Accept-Language=${net.acceptLanguage} | UA-CH=${net.secChUa} mobile=${net.secChUaMobile} platform=${net.secChUaPlatform}`);
    }
    if (runs[0].webrtc) console.log(`   webrtc rawLocalIps=${JSON.stringify(runs[0].webrtc.rawLocalIps)} mdns=${runs[0].webrtc.mdns} count=${runs[0].webrtc.count}`);
    if (s && s.same_env_persist !== null) console.log(`   持久化(同环境冷重启读回): ${s.same_env_persist ? 'PASS' : 'FAIL'} · 写回ok=${s.readback_ok}`);
    if (runs[0].threads) {
      const tf = runs[0].threads.fieldMatches || {};
      const bad = Object.keys(tf).filter((k) => !tf[k].mainIframe || !tf[k].mainWorker);
      console.log(`   Worker/iframe 一致: ${runs[0].threads.allConsistent ? 'PASS' : '不一致: ' + bad.join(',')}` +
        (runs[0].threads.errors.length ? ` · err=${runs[0].threads.errors.join(';')}` : ''));
    }
    if (Object.keys(runs[0].errors).length) console.log(`   段异常: ${JSON.stringify(runs[0].errors)}`);
  }
  if (cmp) {
    for (const p of cmp.pairs) {
      console.log(`对比 ${p.a} ↔ ${p.b}: overall ${p.overall_diff ? '不同 ✓' : '相同 ✗'} · 差异段: ${p.diff_sections.join(', ') || '(无)'} · 相同段: ${p.same_sections.join(', ') || '(无)'}`);
    }
    if (cmp.isolation.leaks.length) {
      console.log(`跨环境存储隔离: 泄漏 ✗ (${cmp.isolation.leaks.map((l) => `${l.from}→${l.to}:${l.storages.join('/')}`).join(', ')})`);
    } else {
      console.log('跨环境存储隔离: 无泄漏 ✓');
    }
    console.log(`\n判定: ${cmp.ok ? '通过 ✓' : '未通过 ✗'}`);
  }
  console.log(`完整结果: ${path.join(opt.out, 'summary.json')}`);
  return cmp && !cmp.ok ? 1 : 0;
}

main().then((code) => process.exit(code || 0)).catch((e) => {
  console.error(`错误: ${e && e.stack || e}`);
  process.exit(2);
});
