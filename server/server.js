'use strict';

const net = require('net');
const dgram = require('dgram');
const http = require('http');
const os = require('os');
const fs = require('fs');
const path = require('path');
const { execFile, spawn } = require('child_process');

const DAEMON_PORT = 27182;
const TCP_PORT = 27183;
const UDP_PORT = 27184;
const HTTP_PORT = 27185;
const DISCOVERY_PORT = 27186;
const PACKET_SIZE = 8;

const OP_TOUCH_DOWN = 0x01;
const OP_TOUCH_MOVE = 0x02;
const OP_TOUCH_UP = 0x03;
const OP_RESET_ALL = 0x04;
const OP_PING = 0x07;
const OP_PONG = 0x08;

const DAEMON_BIN = path.resolve(__dirname, '..', 'daemon', 'bin', 'ldtouchd');

function findAdb() {
  const candidates = [
    'adb',
    'C:\\LDPlayer\\LDPlayer9\\adb.exe',
    'C:\\Android\\Sdk\\platform-tools\\adb.exe',
  ];
  for (const c of candidates) {
    if (c === 'adb') return 'adb';
    if (fs.existsSync(c)) return c;
  }
  return 'adb';
}

const ADB_PATH = findAdb();

function adbExec(args, timeoutMs = 6000) {
  return new Promise((resolve, reject) => {
    execFile(ADB_PATH, args, { timeout: timeoutMs, windowsHide: true }, (err, stdout, stderr) => {
      if (err) {
        reject(new Error((stderr || err.message || '').trim()));
      } else {
        resolve(stdout.toString());
      }
    });
  });
}

function getLanIps() {
  const ifaces = os.networkInterfaces();
  const ips = [];
  for (const name of Object.keys(ifaces)) {
    for (const info of ifaces[name] || []) {
      if (info.family === 'IPv4' && !info.internal) {
        ips.push({ name, address: info.address });
      }
    }
  }
  // Prefer real Wi-Fi/LAN over VirtualBox/LDPlayer 192.168.56.x, Hamachi 25.x, APIPA 169.254.x, and virtual adapters
  ips.sort((a, b) => {
    const score = (x) => {
      const n = x.name.toLowerCase();
      if (x.address.startsWith('169.254.')) return 7;
      if (x.address.startsWith('25.') || n.includes('hamachi') || n.includes('tailscale') || n.includes('radmin')) return 6;
      if (x.address.startsWith('192.168.56.') || x.address.startsWith('192.168.99.')) return 5;
      if (n.includes('vethernet') || n.includes('virtual') || n.includes('vmware') || n.includes('vbox') || n.includes('bridge')) return 4;
      if (n.includes('wi-fi') || n.includes('wifi') || n.includes('wlan')) return 0;
      if (x.address.startsWith('192.168.')) return 1;
      if (x.address.startsWith('10.')) return 2;
      return 3;
    };
    return score(a) - score(b);
  });
  return ips;
}

const state = {
  ldSerial: null,
  ldInstances: [],
  ldResolution: { width: 1280, height: 720 },
  daemonConnected: false,
  daemonSocket: null,
  usbPhones: new Set(),
  tcpClients: new Set(),
  udpPeers: new Map(), // "ip:port" -> lastSeenMs
  lastTouchPacketMs: 0,
  packetsTotal: 0,
  packetsLastSec: 0,
  _packetsCounter: 0,
  lastError: null,
};

setInterval(() => {
  state.packetsLastSec = state._packetsCounter;
  state._packetsCounter = 0;
  const now = Date.now();
  let removedUdp = false;
  for (const [k, ts] of state.udpPeers.entries()) {
    if (now - ts > 5000) {
      state.udpPeers.delete(k);
      removedUdp = true;
    }
  }
  if (removedUdp && state.tcpClients.size === 0 && state.udpPeers.size === 0) {
    sendResetToDaemon();
  }
}, 1000);

function sendResetToDaemon() {
  if (state.daemonSocket && !state.daemonSocket.destroyed && state.daemonConnected) {
    const pkt = Buffer.alloc(PACKET_SIZE);
    pkt[0] = OP_RESET_ALL;
    state.daemonSocket.write(pkt);
  }
}

function forwardPacketToDaemon(pkt) {
  state.packetsTotal++;
  state._packetsCounter++;
  if (pkt[0] !== OP_PING && pkt[0] !== OP_PONG) {
    state.lastTouchPacketMs = Date.now();
  }
  if (state.daemonSocket && !state.daemonSocket.destroyed && state.daemonConnected) {
    state.daemonSocket.write(pkt);
  }
}

async function setupLdPlayer(serial) {
  if (setupInProgress) return;
  setupInProgress = true;
  try {
    if (!fs.existsSync(DAEMON_BIN)) {
      throw new Error(`Missing daemon binary: ${DAEMON_BIN}`);
    }
    state.ldSerial = serial;
    console.log(`[LDPlayer] Configuring ${serial}...`);

    // Query screen size
    try {
      const wmOut = await adbExec(['-s', serial, 'shell', 'wm size']);
      const m = wmOut.match(/(\d+)x(\d+)/);
      if (m) {
        state.ldResolution = { width: parseInt(m[1], 10), height: parseInt(m[2], 10) };
      }
    } catch (_) {}

    // Push updated ldtouchd binary whenever missing or local size changed
    const localSize = fs.statSync(DAEMON_BIN).size;
    let needsUpdate = true;
    try {
      const statOut = await adbExec(['-s', serial, 'shell', 'stat -c %s /data/local/tmp/ldtouchd 2>/dev/null || wc -c < /data/local/tmp/ldtouchd 2>/dev/null']);
      const remoteSize = parseInt((statOut || '').trim(), 10);
      if (remoteSize === localSize) {
        const psOut = await adbExec(['-s', serial, 'shell', 'pidof ldtouchd || ps -A | grep "[l]dtouchd"']);
        if (psOut.trim().length > 0) {
          needsUpdate = false;
        }
      }
    } catch (_) {}

    if (needsUpdate) {
      try { await adbExec(['-s', serial, 'shell', 'for p in $(pidof ldtouchd); do kill -9 $p; done']); } catch (_) {}
      await adbExec(['-s', serial, 'push', DAEMON_BIN, '/data/local/tmp/ldtouchd']);
      await adbExec([
        '-s', serial, 'shell',
        `chmod 755 /data/local/tmp/ldtouchd; setsid /data/local/tmp/ldtouchd ${DAEMON_PORT} >/data/local/tmp/ldtouchd.log 2>&1 </dev/null &`,
      ]);
      await new Promise((r) => setTimeout(r, 350));
    }

    await adbExec(['-s', serial, 'forward', `tcp:${DAEMON_PORT}`, `tcp:${DAEMON_PORT}`]);
    connectToDaemon();
  } finally {
    setupInProgress = false;
  }
}

let setupInProgress = false;
let daemonReconnectTimer = null;

function connectToDaemon() {
  if (daemonReconnectTimer) {
    clearTimeout(daemonReconnectTimer);
    daemonReconnectTimer = null;
  }
  if (state.daemonSocket) {
    try {
      state.daemonSocket.removeAllListeners();
      state.daemonSocket.destroy();
    } catch (_) {}
    state.daemonSocket = null;
  }
  state.daemonConnected = false;

  const sock = net.connect(DAEMON_PORT, '127.0.0.1');
  sock.setNoDelay(true);
  sock.setKeepAlive(true, 5000);
  state.daemonSocket = sock;

  let pongBuf = Buffer.alloc(0);

  sock.on('connect', () => {
    if (state.daemonSocket !== sock) return;
    state.daemonConnected = true;
    state.lastError = null;
    console.log(`[LDPlayer] Connected to ldtouchd (${state.ldSerial} ${state.ldResolution.width}x${state.ldResolution.height})`);
  });

  sock.on('data', (chunk) => {
    pongBuf = pongBuf.length ? Buffer.concat([pongBuf, chunk]) : chunk;
    while (pongBuf.length >= PACKET_SIZE) {
      const pkt = pongBuf.subarray(0, PACKET_SIZE);
      pongBuf = pongBuf.subarray(PACKET_SIZE);
      if (pkt[0] === OP_PONG) {
        // Relay PONG back to connected TCP clients
        for (const cli of state.tcpClients) {
          if (!cli.destroyed) cli.write(pkt);
        }
      }
    }
  });

  sock.on('error', (err) => {
    if (state.daemonSocket !== sock) return;
    state.lastError = err.message;
  });

  sock.on('close', () => {
    if (state.daemonSocket !== sock) return;
    const wasConnected = state.daemonConnected;
    state.daemonConnected = false;
    state.daemonSocket = null;
    if (wasConnected) {
      console.log('[LDPlayer] Daemon connection closed, will retry...');
    }
    if (!daemonReconnectTimer && state.ldSerial) {
      daemonReconnectTimer = setTimeout(() => {
        daemonReconnectTimer = null;
        if (state.ldSerial && !state.daemonConnected && !state.daemonSocket) {
          setupLdPlayer(state.ldSerial).catch(() => {});
        }
      }, 2500);
    }
  });
}

let scanningDevices = false;

async function scanDevices() {
  if (scanningDevices) return;
  scanningDevices = true;
  try {
    const out = await adbExec(['devices']);
    const lines = out.split(/\r?\n/).slice(1);
    const emulators = [];
    const phones = [];

    for (const line of lines) {
      const parts = line.trim().split(/\s+/);
      if (parts.length >= 2 && parts[1] === 'device') {
        const serial = parts[0];
        if (serial.startsWith('emulator-') || serial.startsWith('127.0.0.1:')) {
          emulators.push(serial);
        } else {
          phones.push(serial);
        }
      }
    }

    state.ldInstances = emulators;

    // Auto-connect first LDPlayer if none active
    if (emulators.length > 0 && (!state.ldSerial || !emulators.includes(state.ldSerial) || (!state.daemonConnected && !state.daemonSocket && !setupInProgress))) {
      const target = emulators.includes(state.ldSerial) ? state.ldSerial : emulators[0];
      if (!state.daemonConnected && !state.daemonSocket && !setupInProgress) {
        setupLdPlayer(target).catch((e) => {
          state.lastError = e.message;
        });
      }
    } else if (emulators.length === 0) {
      state.ldSerial = null;
    }

    // Auto-setup & self-heal ADB reverse for USB phones (every scan checks reverse --list!)
    const currentSet = new Set(phones);
    for (const phone of phones) {
      try {
        let needReverse = !state.usbPhones.has(phone);
        if (!needReverse) {
          const revList = await adbExec(['-s', phone, 'reverse', '--list']);
          if (!revList.includes(`tcp:${TCP_PORT}`) || !revList.includes(`tcp:${HTTP_PORT}`)) {
            needReverse = true;
          }
        }
        if (needReverse) {
          await adbExec(['-s', phone, 'reverse', `tcp:${TCP_PORT}`, `tcp:${TCP_PORT}`]);
          await adbExec(['-s', phone, 'reverse', `tcp:${HTTP_PORT}`, `tcp:${HTTP_PORT}`]);
          const firstJoin = !state.usbPhones.has(phone);
          state.usbPhones.add(phone);
          console.log(`[USB Phone] ${firstJoin ? 'Ready' : 'Re-applied reverse'}: ${phone} (tcp:${TCP_PORT}, tcp:${HTTP_PORT})`);
        }
      } catch (e) {
        console.error(`[USB Phone] Reverse failed for ${phone}:`, e.message);
      }
    }
    for (const oldPhone of Array.from(state.usbPhones)) {
      if (!currentSet.has(oldPhone)) {
        state.usbPhones.delete(oldPhone);
        console.log(`[USB Phone] Disconnected: ${oldPhone}`);
      }
    }
  } catch (e) {
    state.lastError = e.message;
  } finally {
    scanningDevices = false;
  }
}

// 1. TCP Ultra-Low-Latency Binary Touch Server (USB adb reverse + Wi-Fi TCP)
const tcpServer = net.createServer((socket) => {
  socket.setNoDelay(true);
  socket.setKeepAlive(true, 5000);
  state.tcpClients.add(socket);
  const remote = `${socket.remoteAddress}:${socket.remotePort}`;
  console.log(`[TCP] Controller connected: ${remote}`);

  let buf = Buffer.alloc(0);

  socket.on('data', (chunk) => {
    // Fast path: aligned multiple of 8 bytes and no residual buffer
    if (buf.length === 0 && chunk.length % PACKET_SIZE === 0) {
      for (let off = 0; off < chunk.length; off += PACKET_SIZE) {
        const pkt = chunk.subarray(off, off + PACKET_SIZE);
        forwardPacketToDaemon(pkt);
      }
      return;
    }

    buf = buf.length ? Buffer.concat([buf, chunk]) : chunk;
    let off = 0;
    while (buf.length - off >= PACKET_SIZE) {
      const pkt = buf.subarray(off, off + PACKET_SIZE);
      forwardPacketToDaemon(pkt);
      off += PACKET_SIZE;
    }
    buf = off > 0 ? buf.subarray(off) : buf;
  });

  socket.on('close', () => {
    state.tcpClients.delete(socket);
    console.log(`[TCP] Controller disconnected: ${remote}`);
    // Allow 1200ms grace window for Hybrid USB->Wi-Fi failover or quick cable re-seat before resetting held touches
    if (state.tcpClients.size === 0 && state.udpPeers.size === 0) {
      setTimeout(() => {
        if (state.tcpClients.size === 0 && state.udpPeers.size === 0) {
          sendResetToDaemon();
        }
      }, 1200);
    }
  });

  socket.on('error', () => {});
});

tcpServer.listen(TCP_PORT, '0.0.0.0', () => {
  console.log(`[TCP] Touch relay listening on 0.0.0.0:${TCP_PORT}`);
});

// 2. UDP Ultra-Low-Latency Touch Server (Wi-Fi Direct, zero head-of-line blocking)
const udpServer = dgram.createSocket('udp4');
udpServer.on('message', (msg, rinfo) => {
  const peerKey = `${rinfo.address}:${rinfo.port}`;
  if (!state.udpPeers.has(peerKey)) {
    console.log(`[UDP] Controller active: ${peerKey}`);
  }
  state.udpPeers.set(peerKey, Date.now());
  for (let off = 0; off + PACKET_SIZE <= msg.length; off += PACKET_SIZE) {
    const pkt = msg.subarray(off, off + PACKET_SIZE);
    if (pkt[0] === OP_PING) {
      const pong = Buffer.from(pkt);
      pong[0] = OP_PONG;
      pong[1] = state.daemonConnected ? 1 : 0;
      udpServer.send(pong, rinfo.port, rinfo.address);
    } else {
      forwardPacketToDaemon(pkt);
    }
  }
});
udpServer.bind(UDP_PORT, '0.0.0.0', () => {
  console.log(`[UDP] Touch relay listening on 0.0.0.0:${UDP_PORT}`);
});

// 3. UDP Auto-Discovery Responder (Phone scans Wi-Fi automatically!)
const discoveryServer = dgram.createSocket({ type: 'udp4', reuseAddr: true });
discoveryServer.on('message', (msg, rinfo) => {
  if (msg.toString().trim() === 'LDTOUCH_DISCOVER') {
    const ips = getLanIps();
    const payload = JSON.stringify({
      app: 'LDTouch',
      host: os.hostname(),
      ip: ips[0] ? ips[0].address : '127.0.0.1',
      ips: ips.map((x) => x.address),
      tcpPort: TCP_PORT,
      udpPort: UDP_PORT,
      httpPort: HTTP_PORT,
      ldSerial: state.ldSerial,
      daemonConnected: state.daemonConnected,
      width: state.ldResolution.width,
      height: state.ldResolution.height,
    });
    const out = Buffer.from(payload);
    discoveryServer.send(out, rinfo.port, rinfo.address);
  }
});
discoveryServer.bind(DISCOVERY_PORT, '0.0.0.0', () => {
  console.log(`[Discovery] UDP beacon listening on 0.0.0.0:${DISCOVERY_PORT}`);
});

// 4. HTTP API + Live PC Dashboard + On-Demand LDPlayer Screenshot for Button Alignment
function captureScreenshot() {
  return new Promise((resolve, reject) => {
    if (!state.ldSerial) return reject(new Error('No LDPlayer connected'));
    const proc = spawn(ADB_PATH, ['-s', state.ldSerial, 'exec-out', 'screencap', '-p'], {
      windowsHide: true,
    });
    const chunks = [];
    let settled = false;
    const timer = setTimeout(() => {
      if (!settled) {
        settled = true;
        try { proc.kill(); } catch (_) {}
        reject(new Error('screencap timeout'));
      }
    }, 6000);
    proc.stdout.on('data', (c) => chunks.push(c));
    let errText = '';
    proc.stderr.on('data', (c) => (errText += c.toString()));
    proc.on('error', (err) => {
      if (!settled) {
        settled = true;
        clearTimeout(timer);
        reject(err);
      }
    });
    proc.on('close', (code) => {
      if (!settled) {
        settled = true;
        clearTimeout(timer);
        if (code === 0 && chunks.length > 0) {
          resolve(Buffer.concat(chunks));
        } else {
          reject(new Error(errText || `screencap exited with code ${code}`));
        }
      }
    });
  });
}

const DASHBOARD_HTML = `<!DOCTYPE html>
<html lang="th">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1"/>
<title>LDTouch Bridge — LDPlayer Controller</title>
<style>
  :root { --bg:#0b0f17; --card:#131a27; --accent:#00e5a0; --blue:#38bdf8; --text:#e2e8f0; --muted:#94a3b8; }
  * { box-sizing:border-box; font-family:'Segoe UI',system-ui,sans-serif; }
  body { margin:0; padding:24px; background:var(--bg); color:var(--text); }
  .wrap { max-width:780px; margin:0 auto; }
  h1 { margin:0 0 6px; font-size:24px; display:flex; align-items:center; gap:10px; }
  .sub { color:var(--muted); margin-bottom:20px; font-size:14px; }
  .grid { display:grid; grid-template-columns:repeat(auto-fit,minmax(220px,1fr)); gap:14px; margin-bottom:16px; }
  .card { background:var(--card); border:1px solid #1e293b; border-radius:14px; padding:16px; }
  .label { font-size:12px; color:var(--muted); text-transform:uppercase; letter-spacing:.05em; }
  .val { font-size:20px; font-weight:700; margin-top:6px; }
  .ok { color:var(--accent); } .warn { color:#fbbf24; }
  code { background:#0f172a; padding:4px 8px; border-radius:6px; color:var(--blue); font-size:14px; }
  select, button { background:#1e293b; color:var(--text); border:1px solid #334155; border-radius:8px; padding:8px 12px; cursor:pointer; }
  button:hover { border-color:var(--accent); }
  .row { display:flex; gap:10px; align-items:center; flex-wrap:wrap; margin-top:10px; }
</style>
</head>
<body>
<div class="wrap">
  <h1>🎮 LDTouch PC Bridge</h1>
  <div class="sub">Zero-Delay Multi-Touch Controller Bridge สำหรับ LDPlayer</div>
  <div class="grid">
    <div class="card">
      <div class="label">LDPlayer Daemon</div>
      <div class="val" id="ldState">Checking...</div>
      <div class="sub" id="ldInfo" style="margin:6px 0 0"></div>
    </div>
    <div class="card">
      <div class="label">USB Phone (Zero-Lag)</div>
      <div class="val" id="usbState">-</div>
      <div class="sub" style="margin:6px 0 0">เสียบสาย USB = เล่นได้ทันที (~1ms)</div>
    </div>
    <div class="card">
      <div class="label">Touch Events / Sec</div>
      <div class="val ok" id="pps">0</div>
      <div class="sub" id="clients" style="margin:6px 0 0">Clients: 0</div>
    </div>
  </div>
  <div class="card" style="margin-bottom:14px">
    <div class="label">Wi-Fi LAN Connection</div>
    <div class="row" id="ips"></div>
  </div>
  <div class="card">
    <div class="label">LDPlayer Instance</div>
    <div class="row">
      <select id="instSel"></select>
      <button onclick="selectInst()">Switch Instance</button>
      <button onclick="resetTouches()">Release All Touches</button>
    </div>
  </div>
</div>
<script>
async function refresh() {
  try {
    const r = await fetch('/api/status');
    const s = await r.json();
    document.getElementById('ldState').innerHTML = s.daemonConnected
      ? '<span class="ok">● Connected</span>' : '<span class="warn">○ Waiting LDPlayer</span>';
    document.getElementById('ldInfo').textContent = s.ldSerial
      ? s.ldSerial + ' (' + s.resolution.width + 'x' + s.resolution.height + ')' : 'เปิด LDPlayer แล้วจะเชื่อมให้อัตโนมัติ';
    document.getElementById('usbState').innerHTML = s.usbPhones.length
      ? '<span class="ok">⚡ ' + s.usbPhones.join(', ') + '</span>' : '<span class="warn">Not plugged</span>';
    document.getElementById('pps').textContent = s.packetsPerSec + ' /s';
    document.getElementById('clients').textContent = 'TCP: ' + s.tcpClients + ' | UDP: ' + s.udpPeers;
    document.getElementById('ips').innerHTML = s.ips.map(i => '<code>' + i.address + '</code> (' + i.name + ')').join(' ') || '-';
    const sel = document.getElementById('instSel');
    if (sel.options.length !== s.ldInstances.length) {
      sel.innerHTML = s.ldInstances.map(x => '<option value="'+x+'" '+(x===s.ldSerial?'selected':'')+'>'+x+'</option>').join('');
    }
  } catch (e) {}
}
async function selectInst() {
  const val = document.getElementById('instSel').value;
  if (val) await fetch('/api/select?serial=' + encodeURIComponent(val), { method: 'POST' });
  refresh();
}
async function resetTouches() {
  await fetch('/api/reset', { method: 'POST' });
}
refresh();
setInterval(refresh, 1000);
</script>
</body>
</html>`;

const httpServer = http.createServer(async (req, res) => {
  res.setHeader('Access-Control-Allow-Origin', '*');
  const urlObj = new URL(req.url, `http://localhost:${HTTP_PORT}`);

  if (urlObj.pathname === '/' || urlObj.pathname === '/index.html') {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
    res.end(DASHBOARD_HTML);
    return;
  }

  if (urlObj.pathname === '/api/status') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({
      host: os.hostname(),
      ldSerial: state.ldSerial,
      ldInstances: state.ldInstances,
      daemonConnected: state.daemonConnected,
      resolution: state.ldResolution,
      usbPhones: Array.from(state.usbPhones),
      tcpClients: state.tcpClients.size,
      udpPeers: state.udpPeers.size,
      packetsPerSec: state.packetsLastSec,
      packetsTotal: state.packetsTotal,
      tcpPort: TCP_PORT,
      udpPort: UDP_PORT,
      httpPort: HTTP_PORT,
      ips: getLanIps(),
      lastError: state.lastError,
    }));
    return;
  }

  if (urlObj.pathname === '/api/screenshot') {
    try {
      const png = await captureScreenshot();
      res.writeHead(200, {
        'Content-Type': 'image/png',
        'Content-Length': png.length,
        'Cache-Control': 'no-store',
      });
      res.end(png);
    } catch (e) {
      res.writeHead(503, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: e.message }));
    }
    return;
  }

  if (urlObj.pathname === '/api/select' && req.method === 'POST') {
    const serial = urlObj.searchParams.get('serial');
    if (serial) {
      setupLdPlayer(serial).catch(() => {});
    }
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ ok: true }));
    return;
  }

  if (urlObj.pathname === '/api/reset' && req.method === 'POST') {
    sendResetToDaemon();
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ ok: true }));
    return;
  }

  res.writeHead(404);
  res.end('Not Found');
});

httpServer.listen(HTTP_PORT, '0.0.0.0', () => {
  const ips = getLanIps();
  console.log('=======================================================');
  console.log('  LDTouch Bridge Server — Ready for LDPlayer!');
  console.log(`  PC Dashboard : http://127.0.0.1:${HTTP_PORT}`);
  console.log(`  Wi-Fi IPs    : ${ips.map((x) => x.address).join(', ') || 'None'}`);
  console.log(`  Ports        : TCP=${TCP_PORT} | UDP=${UDP_PORT} | HTTP=${HTTP_PORT}`);
  console.log('=======================================================');
});

// Start auto-scanning for LDPlayer & USB phones (500ms for rapid USB cable recovery)
scanDevices();
setInterval(scanDevices, 500);

process.on('SIGINT', () => {
  sendResetToDaemon();
  process.exit(0);
});
