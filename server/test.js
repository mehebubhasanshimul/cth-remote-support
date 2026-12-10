'use strict';
/* Relay integration test: spawns server.js on a test port and exercises
   auth, frame relay, whitelisted text types both ways, and rejections. */
const { spawn } = require('child_process');
const WebSocket = require('ws');

const PORT = 18099;
const URL = `ws://127.0.0.1:${PORT}`;
let passed = 0;
let failed = 0;

function check(name, cond) {
  if (cond) { passed += 1; console.log('ok -', name); }
  else { failed += 1; console.log('FAIL -', name); }
}

function connect(role, code, password) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(URL);
    const inbox = [];
    const waiters = [];
    ws.on('message', (data, isBinary) => {
      const item = isBinary ? { binary: data } : JSON.parse(data.toString());
      const idx = waiters.findIndex((w) => w.pred(item));
      if (idx >= 0) { const [w] = waiters.splice(idx, 1); w.resolve(item); }
      else inbox.push(item);
    });
    ws.on('error', reject);
    ws.waitFor = (pred, timeoutMs = 3000) => new Promise((res, rej) => {
      const idx = inbox.findIndex(pred);
      if (idx >= 0) { res(inbox.splice(idx, 1)[0]); return; }
      const timer = setTimeout(() => rej(new Error('timeout waiting for message')), timeoutMs);
      waiters.push({ pred, resolve: (v) => { clearTimeout(timer); res(v); } });
    });
    ws.on('open', () => {
      ws.send(JSON.stringify({ type: 'auth', role, code, password }));
      resolve(ws);
    });
  });
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

(async () => {
  const server = spawn(process.execPath, ['server.js'], {
    cwd: __dirname,
    env: { ...process.env, PORT: String(PORT), MAX_BUFFERED_BYTES: '65536' },
    stdio: 'ignore',
  });
  try {
    await sleep(600);
    const host = await connect('host', 'TESTCODE1', 'password123');
    const authOk = await host.waitFor((m) => m.type === 'auth_ok');
    check('host auth_ok', authOk.role === 'host');

    const ctrl = await connect('controller', 'TESTCODE1', 'password123');
    await ctrl.waitFor((m) => m.type === 'auth_ok');
    check('controller auth_ok', true);
    const peerMsg = await host.waitFor((m) => m.type === 'peer' && m.present === true);
    check('host sees controller present', peerMsg.present === true);

    // Binary frame host -> controller
    host.send(Buffer.from([0xff, 0xd8, 0xff, 0xd9]));
    const frame = await ctrl.waitFor((m) => m.binary);
    check('frame relayed host->controller', frame.binary.length === 4);

    // Binary from controller must be blocked
    let gotBinary = false;
    host.once('message', (d, isBinary) => { if (isBinary) gotBinary = true; });
    ctrl.send(Buffer.from([1, 2, 3]));
    await sleep(300);
    check('controller binary blocked', !gotBinary);

    // Control controller -> host
    ctrl.send(JSON.stringify({ type: 'control', action: 'tap', x: 0.5, y: 0.5 }));
    const ctl = await host.waitFor((m) => m.type === 'control');
    check('control relayed controller->host', ctl.action === 'tap');

    // Info host -> controller
    host.send(JSON.stringify({ type: 'info', model: 'TestPhone', battery: 80 }));
    const info = await ctrl.waitFor((m) => m.type === 'info');
    check('info relayed host->controller', info.model === 'TestPhone');

    // Chat both ways
    ctrl.send(JSON.stringify({ type: 'chat', text: 'hello host' }));
    check('chat controller->host', (await host.waitFor((m) => m.type === 'chat')).text === 'hello host');
    host.send(JSON.stringify({ type: 'chat', text: 'hello ctrl' }));
    check('chat host->controller', (await ctrl.waitFor((m) => m.type === 'chat')).text === 'hello ctrl');

    // Ping/pong
    ctrl.send(JSON.stringify({ type: 'ping', t: 123 }));
    check('ping controller->host', (await host.waitFor((m) => m.type === 'ping')).t === 123);
    host.send(JSON.stringify({ type: 'pong', t: 123 }));
    check('pong host->controller', (await ctrl.waitFor((m) => m.type === 'pong')).t === 123);

    // File offer/chunk both ways
    ctrl.send(JSON.stringify({ type: 'file_offer', id: 'f1', name: 'a.txt', size: 3 }));
    check('file_offer controller->host', (await host.waitFor((m) => m.type === 'file_offer')).id === 'f1');
    host.send(JSON.stringify({ type: 'file_accept', id: 'f1' }));
    check('file_accept host->controller', (await ctrl.waitFor((m) => m.type === 'file_accept')).id === 'f1');
    ctrl.send(JSON.stringify({ type: 'file_chunk', id: 'f1', seq: 0, data: 'YWJj' }));
    check('file_chunk controller->host', (await host.waitFor((m) => m.type === 'file_chunk')).seq === 0);

    // v3.2.0: clipboard host -> controller, feedback controller -> host
    host.send(JSON.stringify({ type: 'clipboard', text: 'copied text' }));
    check('clipboard relayed host->controller',
      (await ctrl.waitFor((m) => m.type === 'clipboard')).text === 'copied text');
    ctrl.send(JSON.stringify({ type: 'feedback', rtt: 321 }));
    check('feedback relayed controller->host',
      (await host.waitFor((m) => m.type === 'feedback')).rtt === 321);
    // Clipboard from controller must be blocked (wrong direction)
    let clipLeaked = false;
    host.once('message', (d, isBinary) => {
      if (!isBinary && JSON.parse(d.toString()).type === 'clipboard') clipLeaked = true;
    });
    ctrl.send(JSON.stringify({ type: 'clipboard', text: 'nope' }));
    await sleep(250);
    check('controller clipboard type blocked', !clipLeaked);

    // Notification host -> controller
    host.send(JSON.stringify({ type: 'notification', app: 'WhatsApp', title: 'Hi', text: 'msg', time: 1 }));
    check('notification relayed host->controller',
      (await ctrl.waitFor((m) => m.type === 'notification')).app === 'WhatsApp');

    // Non-whitelisted type blocked (host sending control, controller sending info)
    let leaked = false;
    ctrl.on('message', (d, isBinary) => {
      if (!isBinary && JSON.parse(d.toString()).type === 'control') leaked = true;
    });
    host.send(JSON.stringify({ type: 'control', action: 'tap' }));
    ctrl.send(JSON.stringify({ type: 'info', model: 'x' }));
    await sleep(300);
    check('non-whitelisted types blocked', !leaked);

    // Wrong password rejected
    const bad = await connect('controller', 'TESTCODE1', 'wrongpassword');
    const err = await bad.waitFor((m) => m.type === 'error');
    check('wrong PIN rejected with code', err.code === 'wrong_pin');
    bad.close();

    // v3.1.0: correct PIN replaces the stale same-role socket.
    const hostClosed = new Promise((r) => host.once('close', r));
    const dup = await connect('host', 'TESTCODE1', 'password123');
    check('stale host replaced by correct PIN',
      (await dup.waitFor((m) => m.type === 'auth_ok')).role === 'host');
    await Promise.race([hostClosed, sleep(2000)]);
    check('old host socket closed after replacement', host.readyState !== 1);
    // Wrong PIN must NOT replace the live host.
    const badReplace = await connect('host', 'TESTCODE1', 'wrongpassword');
    check('wrong PIN cannot replace host',
      (await badReplace.waitFor((m) => m.type === 'error')).code === 'wrong_pin');
    badReplace.close();
    dup.close();

    // Easy mode: 6-digit code + 4-digit PIN
    const easyHost = await connect('host', '965960', '1234');
    check('4-digit PIN host auth_ok', (await easyHost.waitFor((m) => m.type === 'auth_ok')).role === 'host');
    easyHost.close();
    await sleep(300);

    // Room PIN resets when the room empties: a different PIN now works.
    const resetHost = await connect('host', '965960', '9876');
    check('room PIN resets after room empties',
      (await resetHost.waitFor((m) => m.type === 'auth_ok')).role === 'host');

    // Many wrong PINs must not lock out the correct PIN (same IP/code),
    // and stale-role replacement must still work.
    for (let i = 0; i < 35; i += 1) {
      const wrong = await connect('controller', '965960', '0000');
      await wrong.waitFor((m) => m.type === 'error');
      wrong.close();
    }
    const dup2 = await connect('host', '965960', '9876');
    check('correct PIN replaces stale host after wrong PINs',
      (await dup2.waitFor((m) => m.type === 'auth_ok')).role === 'host');
    const easyCtrl = await connect('controller', '965960', '9876');
    check('correct PIN works after many wrong attempts',
      (await easyCtrl.waitFor((m) => m.type === 'auth_ok')).role === 'controller');
    easyCtrl.close();
    dup2.close();
    resetHost.close();
    await sleep(300);

    // Malformed auth is not counted as a failed attempt.
    for (let i = 0; i < 35; i += 1) {
      const invalid = await connect('controller', '123', '12');
      const invalidErr = await invalid.waitFor((m) => m.type === 'error');
      if (invalidErr.code !== 'invalid') throw new Error('expected invalid code');
      invalid.close();
    }
    const afterInvalid = await connect('host', '111222', '1234');
    check('invalid attempts do not rate-limit',
      (await afterInvalid.waitFor((m) => m.type === 'auth_ok')).role === 'host');
    afterInvalid.close();


    // Slow consumer: flood frames at a paused controller; server must
    // drop frames (backpressure) instead of queueing them all.
    const slowHost = await connect('host', 'SLOWCODE1', '1234');
    await slowHost.waitFor((m) => m.type === 'auth_ok');
    const slowCtrl = await connect('controller', 'SLOWCODE1', '1234');
    await slowCtrl.waitFor((m) => m.type === 'auth_ok');
    slowCtrl._socket.pause();
    const bigFrame = Buffer.alloc(256 * 1024, 0x61);
    for (let i = 0; i < 40; i += 1) slowHost.send(bigFrame);
    let dropped = 0;
    for (let i = 0; i < 20 && dropped === 0; i += 1) {
      await sleep(250);
      const health = await new Promise((resolve) => {
        require('http').get(`http://127.0.0.1:${PORT}/health`, (res) => {
          let body = '';
          res.on('data', (c) => { body += c; });
          res.on('end', () => resolve(JSON.parse(body)));
        }).on('error', () => resolve({}));
      });
      dropped = health.droppedFrames || 0;
    }
    check('slow consumer frames dropped (backpressure)', dropped > 0);

    // v3.2.0 health: version/uptime/peers reported for wake checks.
    const health2 = await new Promise((resolve) => {
      require('http').get(`http://127.0.0.1:${PORT}/health`, (res) => {
        let body = '';
        res.on('data', (c) => { body += c; });
        res.on('end', () => resolve(JSON.parse(body)));
      }).on('error', () => resolve({}));
    });
    check('health reports version 3.2.0', health2.version === '3.2.0');
    check('health reports uptimeSec', typeof health2.uptimeSec === 'number');
    check('health reports peers', typeof health2.peers === 'number');
    slowCtrl._socket.resume();
    slowHost.close();
    slowCtrl.close();

    host.close();
    ctrl.close();
  } catch (e) {
    failed += 1;
    console.log('FAIL - exception:', e.message);
  } finally {
    server.kill();
  }
  console.log(`\n${passed} passed, ${failed} failed`);
  process.exit(failed ? 1 : 0);
})();
