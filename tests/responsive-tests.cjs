'use strict';
const fs = require('fs');
const http = require('http');
const path = require('path');
const assert = require('assert');
const { spawn } = require('child_process');

const root = path.resolve(__dirname, '..');
const assetsDir = path.join(root, 'app', 'src', 'main', 'assets');
const fixture = JSON.parse(fs.readFileSync(path.join(root, 'build', 'preview-fixture.json'), 'utf8'));

function findBrowser() {
  const candidates = [
    process.env.BROWSER_EXECUTABLE,
    'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',
    'C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe',
    'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
    'C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe'
  ].filter(Boolean);
  return candidates.find(p => fs.existsSync(p));
}

function startStaticServer() {
  return new Promise(resolve => {
    const server = http.createServer((req, res) => {
      const reqPath = new URL(req.url, 'http://127.0.0.1').pathname;
      if (reqPath === '/fixture.js') {
        res.writeHead(200, { 'Content-Type': 'text/javascript; charset=utf-8' });
        res.end('window.MONEYLENS_PREVIEW = ' + JSON.stringify(fixture) + ';');
        return;
      }
      if (reqPath === '/index.html' || reqPath === '/') {
        const html = fs.readFileSync(path.join(assetsDir, 'index.html'), 'utf8')
          .replace('<script defer src="i18n.js"></script>', '<script src="fixture.js"></script><script defer src="i18n.js"></script>')
          .replace(/<meta http-equiv="Content-Security-Policy"[^>]*>/i, '');
        res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
        res.end(html);
        return;
      }
      const cleanRel = reqPath.replace(/^\/+/, '');
      const full = path.resolve(assetsDir, cleanRel);
      if (!full.startsWith(assetsDir + path.sep) || !fs.existsSync(full) || fs.statSync(full).isDirectory()) {
        res.writeHead(404);
        res.end('Not found');
        return;
      }
      const ct = full.endsWith('.js') ? 'text/javascript; charset=utf-8'
        : full.endsWith('.css') ? 'text/css; charset=utf-8'
        : 'text/plain; charset=utf-8';
      res.writeHead(200, { 'Content-Type': ct });
      fs.createReadStream(full).pipe(res);
    });
    server.listen(0, '127.0.0.1', () => resolve(server));
  });
}

function waitJson(url) {
  return new Promise((resolve, reject) => {
    http.get(url, res => {
      let body = '';
      res.on('data', chunk => { body += chunk; });
      res.on('end', () => {
        try { resolve(JSON.parse(body)); } catch (e) { reject(e); }
      });
    }).on('error', reject);
  });
}

async function connectCdp(port) {
  for (let i = 0; i < 40; i++) {
    try {
      const targets = await waitJson(`http://127.0.0.1:${port}/json/list`);
      const pageTarget = targets.find(t => t.type === 'page' && t.webSocketDebuggerUrl);
      if (pageTarget) {
        const ws = new WebSocket(pageTarget.webSocketDebuggerUrl);
        await new Promise((res, rej) => {
          ws.addEventListener('open', res, { once: true });
          ws.addEventListener('error', rej, { once: true });
        });
        let seq = 0;
        const inflight = new Map();
        const events = new Map();
        ws.addEventListener('message', ev => {
          const msg = JSON.parse(String(ev.data));
          if (msg.id && inflight.has(msg.id)) {
            const p = inflight.get(msg.id);
            inflight.delete(msg.id);
            if (msg.error) p.reject(new Error(msg.error.message || JSON.stringify(msg.error)));
            else p.resolve(msg.result);
          } else if (msg.method && events.has(msg.method)) {
            for (const fn of events.get(msg.method)) fn(msg.params);
          }
        });
        const send = (method, params = {}) => new Promise((resolve, reject) => {
          const id = ++seq;
          inflight.set(id, { resolve, reject });
          ws.send(JSON.stringify({ id, method, params }));
        });
        const on = (method, fn) => {
          if (!events.has(method)) events.set(method, []);
          events.get(method).push(fn);
        };
        return { ws, send, on };
      }
    } catch (_) {}
    await new Promise(r => setTimeout(r, 150));
  }
  throw new Error('Could not connect to headless browser CDP');
}

(async () => {
  const browserPath = findBrowser();
  if (!browserPath) {
    console.error('No Chromium/Edge binary found for responsive browser verification.');
    process.exit(1);
  }
  const server = await startStaticServer();
  const baseUrl = `http://127.0.0.1:${server.address().port}/index.html`;
  const userDataDir = fs.mkdtempSync(path.join(root, 'build', 'cdp-profile-'));
  const port = 19222 + Math.floor(Math.random() * 5000);
  const child = spawn(browserPath, [
    '--headless=new',
    '--disable-gpu',
    '--no-first-run',
    '--no-default-browser-check',
    `--remote-debugging-port=${port}`,
    `--user-data-dir=${userDataDir}`,
    'about:blank'
  ], { stdio: 'ignore' });

  let cdp;
  try {
    cdp = await connectCdp(port);
    await cdp.send('Page.enable');
    await cdp.send('Runtime.enable');
    const evalJs = async expr => {
      const r = await cdp.send('Runtime.evaluate', { expression: expr, returnByValue: true });
      if (r.exceptionDetails) throw new Error('JS exception: ' + JSON.stringify(r.exceptionDetails));
      return r.result ? r.result.value : undefined;
    };
    const loaded = new Promise(res => cdp.on('Page.loadEventFired', res));
    await cdp.send('Page.navigate', { url: baseUrl });
    await loaded;
    await new Promise(r => setTimeout(r, 250));
    await evalJs(`(() => {
      const d = today();
      if (state && Array.isArray(state.transactions)) {
        state.transactions.push({
          id: 'resp-tx-1', kind: 'expense', amount: 123456, account: state.accounts[0]?.id || 'cash',
          category: 'Food & drinks', merchant: 'Very Long Malaysian Kopitiam Merchant Name Sdn Bhd',
          date: d, created: Date.now(), postings: [{account: state.accounts[0]?.id || 'cash', amount: -123456}, {account: 'expense:Food & drinks', amount: 123456}]
        });
      }
      render();
    })()`);

    const viewports = [
      { name: '320x568-compact', width: 320, height: 568, expectMobile: true },
      { name: '360x740-small', width: 360, height: 740, expectMobile: true },
      { name: '412x915-phone', width: 412, height: 915, expectMobile: true },
      { name: '844x390-landscape', width: 844, height: 390, expectMobile: true },
      { name: '360x400-splitscreen', width: 360, height: 400, expectMobile: true },
      { name: '768x1024-tablet', width: 768, height: 1024, expectMobile: true },
      { name: '1280x900-desktop', width: 1280, height: 900, expectMobile: false }
    ];

    let checks = 0;
    const screens = ['home', 'transactions', 'inbox', 'plan', 'accounts', 'settings'];
    const planTabs = ['budgets', 'bills', 'debts', 'splits', 'goals', 'tax', 'review'];

    for (const vp of viewports) {
      await cdp.send('Emulation.setDeviceMetricsOverride', {
        width: vp.width, height: vp.height, deviceScaleFactor: 1, mobile: vp.expectMobile
      });
      await new Promise(r => setTimeout(r, 60));

      for (const sc of screens) {
        const res = await evalJs(`(() => {
          page = ${JSON.stringify(sc)};
          render();
          const sb = document.querySelector('.sidebar');
          const bn = document.querySelector('.bottomnav');
          return {
            scrollW: document.documentElement.scrollWidth,
            innerW: window.innerWidth,
            sbDisplay: sb ? getComputedStyle(sb).display : 'missing',
            bnDisplay: bn ? getComputedStyle(bn).display : 'missing',
            hasNaN: document.body.innerText.includes('NaN')
          };
        })()`);
        assert(!res.hasNaN, `${vp.name}/${sc} contains NaN`);
        assert(res.scrollW <= res.innerW + 1, `${vp.name}/${sc} horizontal overflow: scrollWidth=${res.scrollW} > innerWidth=${res.innerW}`);
        if (vp.expectMobile) {
          assert.strictEqual(res.sbDisplay, 'none', `${vp.name}/${sc} should hide sidebar`);
          assert.notStrictEqual(res.bnDisplay, 'none', `${vp.name}/${sc} should show bottomnav`);
        } else {
          assert.notStrictEqual(res.sbDisplay, 'none', `${vp.name}/${sc} should show sidebar`);
          assert.strictEqual(res.bnDisplay, 'none', `${vp.name}/${sc} should hide bottomnav`);
        }
        checks++;
      }

      for (const tab of planTabs) {
        const res = await evalJs(`(() => {
          page = 'plan'; planTab = ${JSON.stringify(tab)}; render();
          return { scrollW: document.documentElement.scrollWidth, innerW: window.innerWidth };
        })()`);
        assert(res.scrollW <= res.innerW + 1, `${vp.name}/plan-${tab} overflow: ${res.scrollW} > ${res.innerW}`);
        checks++;
      }
      console.log(`PASS viewport ${vp.name} (${screens.length} screens + ${planTabs.length} plan tabs)`);
    }

    // Check ime-open hides bottomnav and fab-add
    await cdp.send('Emulation.setDeviceMetricsOverride', {
      width: 360, height: 420, deviceScaleFactor: 1, mobile: true
    });
    const imeRes = await evalJs(`(() => {
      page = 'home'; render(); window.onNativeIme(true);
      const bn = document.querySelector('.bottomnav');
      const fab = document.querySelector('.fab-add');
      const out = {
        bn: bn ? getComputedStyle(bn).display : '',
        fab: fab ? getComputedStyle(fab).display : ''
      };
      window.onNativeIme(false);
      return out;
    })()`);
    assert.strictEqual(imeRes.bn, 'none', 'bottomnav should hide on ime-open');
    assert.strictEqual(imeRes.fab, 'none', 'fab-add should hide on ime-open');
    checks++;
    console.log('PASS ime-open hides bottomnav and fab-add');

    // Check modals at compact 320x568 and 360x740 fit cleanly
    for (const mw of [320, 360]) {
      await cdp.send('Emulation.setDeviceMetricsOverride', {
        width: mw, height: mw === 320 ? 568 : 740, deviceScaleFactor: 1, mobile: true
      });
      for (const fnCall of ['txForm()', 'billForm()', 'debtForm()', 'detail(state.transactions[0]?.id)']) {
        const mRes = await evalJs(`(() => {
          ${fnCall};
          const m = document.querySelector('.modal');
          const out = {
            exists: !!m,
            scrollW: m ? m.scrollWidth : 0,
            clientW: m ? m.clientWidth : 0,
            docW: document.documentElement.scrollWidth,
            innerW: window.innerWidth
          };
          close();
          return out;
        })()`);
        if (mRes.exists) {
          assert(mRes.scrollW <= mRes.clientW + 1, `Modal ${fnCall} at ${mw}px overflows: ${mRes.scrollW} > ${mRes.clientW}`);
          assert(mRes.docW <= mRes.innerW + 1, `Doc overflow with modal ${fnCall} at ${mw}px: ${mRes.docW} > ${mRes.innerW}`);
          checks++;
        }
      }
    }
    console.log('PASS modals fit without horizontal overflow at 320px and 360px');

    // Check uiScale = 120 at 360x740 across all screens
    await cdp.send('Emulation.setDeviceMetricsOverride', {
      width: 360, height: 740, deviceScaleFactor: 1, mobile: true
    });
    for (const sc of screens) {
      const sRes = await evalJs(`(() => {
        state.settings.uiScale = 120; page = ${JSON.stringify(sc)}; render();
        return { scrollW: document.documentElement.scrollWidth, innerW: window.innerWidth };
      })()`);
      assert(sRes.scrollW <= sRes.innerW + 1, `uiScale=120 360x740/${sc} overflow: ${sRes.scrollW} > ${sRes.innerW}`);
      checks++;
    }
    console.log('PASS uiScale=120 at 360x740 zero horizontal overflow');
    console.log(`RESULT: ${checks} responsive browser layout assertions passed (${path.basename(browserPath)})`);
  } finally {
    try { cdp?.ws?.close(); } catch (_) {}
    try { child.kill(); } catch (_) {}
    server.close();
    try { fs.rmSync(userDataDir, { recursive: true, force: true }); } catch (_) {}
  }
})().catch(e => {
  console.error('RESPONSIVE TEST FAILED:', e);
  process.exit(1);
});
