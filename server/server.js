'use strict';

/**
 * CTH Remote Support relay.
 *
 * - One room per pairing code, exactly one host + one controller.
 * - A correct PIN replaces a stale same-role socket (no role_taken loops).
 * - Binary frames are dropped for slow consumers (backpressure).
 * - First peer to join a code sets the room password (stored only as a
 *   SHA-256 hash in memory); the second peer must present the same
 *   password. Rooms vanish when both peers disconnect.
 * - Binary frames (JPEG screen pictures) go host -> controller only.
 * - Text messages are whitelisted by type and direction (control/chat/
 *   file transfer/ping from controller; info/chat/file transfer/pong/
 *   app list from host). File transfer uses small base64 chunks inside
 *   JSON and requires explicit accept on the receiving side (app level).
 * - Nothing is stored or logged except connection counts.
 * Run behind TLS (Render provides wss://) so passwords/frames are encrypted
 * in transit.
 */

const http = require('http');
const crypto = require('crypto');
const { WebSocketServer, WebSocket } = require('ws');

const PORT = process.env.PORT || 8080;
const MAX_PAYLOAD = 2 * 1024 * 1024; // 2 MB per frame/message
const AUTH_TIMEOUT_MS = 10000;
const MAX_AUTH_FAILURES_PER_CODE_IP = 30;
const AUTH_FAILURE_WINDOW_MS = 5 * 60 * 1000;
// v3.1.0 backpressure: if the controller cannot consume frames as fast as
// the host produces them, drop screen frames instead of queueing seconds
// of stale video (that queue was the multi-second latency users saw).
const MAX_BUFFERED_BYTES =
  parseInt(process.env.MAX_BUFFERED_BYTES || '', 10) || 128 * 1024;
const STARTED_AT = Date.now();
let droppedFrames = 0;

const rooms = new Map(); // code -> { passwordHash, host, controller }
const authFailures = new Map(); // `${code}|${ip}` -> { count, firstAt } (wrong PIN only)

function hashPassword(password) {
  return crypto.createHash('sha256').update(String(password), 'utf8').digest('hex');
}

function safeEqual(a, b) {
  const ba = Buffer.from(a);
  const bb = Buffer.from(b);
  return ba.length === bb.length && crypto.timingSafeEqual(ba, bb);
}

function sendJson(ws, obj) {
  if (ws && ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify(obj));
}

function peerOf(room, role) {
  return role === 'host' ? room.controller : room.host;
}

function notifyPeer(room, role) {
  const peer = peerOf(room, role);
  const me = role === 'host' ? room.host : room.controller;
  sendJson(peer, { type: 'peer', present: Boolean(me) });
}

function failureKey(code, ip) {
  return `${code}|${ip}`;
}

function recordAuthFailure(code, ip) {
  const key = failureKey(code, ip);
  const now = Date.now();
  const entry = authFailures.get(key);
  if (!entry || now - entry.firstAt > AUTH_FAILURE_WINDOW_MS) {
    authFailures.set(key, { count: 1, firstAt: now });
    return 1;
  }
  entry.count += 1;
  return entry.count;
}

function tooManyAuthFailures(code, ip) {
  const key = failureKey(code, ip);
  const entry = authFailures.get(key);
  if (!entry) return false;
  if (Date.now() - entry.firstAt > AUTH_FAILURE_WINDOW_MS) {
    authFailures.delete(key);
    return false;
  }
  return entry.count >= MAX_AUTH_FAILURES_PER_CODE_IP;
}

function clearAuthFailures(code, ip) {
  authFailures.delete(failureKey(code, ip));
}

const server = http.createServer((req, res) => {
  if (req.url === '/health' || req.url === '/') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    let peers = 0;
    for (const room of rooms.values()) peers += (room.host ? 1 : 0) + (room.controller ? 1 : 0);
    res.end(JSON.stringify({
      ok: true, version: '3.2.0', rooms: rooms.size, peers, droppedFrames,
      uptimeSec: Math.floor((Date.now() - STARTED_AT) / 1000),
    }));
    return;
  }
  res.writeHead(404, { 'Content-Type': 'text/plain' });
  res.end('not found');
});

// perMessageDeflate OFF: JPEG frames are already compressed; deflate only
// adds CPU + latency and can batch frames behind each other.
const wss = new WebSocketServer({ server, maxPayload: MAX_PAYLOAD, perMessageDeflate: false });

wss.on('connection', (ws, req) => {
  // Small control/ping messages must not wait behind Nagle batching.
  try { req.socket.setNoDelay(true); } catch { /* ignore */ }
  const ip = (req.headers['x-forwarded-for'] || req.socket.remoteAddress || 'unknown')
    .toString()
    .split(',')[0]
    .trim();
  ws.isAlive = true;
  ws.authed = false;
  ws.role = null;
  ws.code = null;

  const authTimer = setTimeout(() => {
    if (!ws.authed) ws.close(4001, 'auth timeout');
  }, AUTH_TIMEOUT_MS);

  ws.on('pong', () => {
    ws.isAlive = true;
  });

  ws.on('message', (data, isBinary) => {
    if (!ws.authed) {
      if (isBinary) return;
      let msg;
      try {
        msg = JSON.parse(data.toString());
      } catch {
        return;
      }
      if (msg.type !== 'auth') return;
      const role = msg.role;
      const code = String(msg.code || '').trim();
      const password = String(msg.password || '');
      // Easy mode uses a 6-digit code + 4-digit PIN. Longer old
      // codes/passwords still work. Malformed input is NOT counted as a
      // failed attempt.
      if ((role !== 'host' && role !== 'controller') || code.length < 6 || password.length < 4) {
        sendJson(ws, {
          type: 'error',
          code: 'invalid',
          message: 'কোড বা PIN ঠিকমতো দেওয়া হয়নি।',
        });
        ws.close(4002, 'invalid auth');
        return;
      }

      let room = rooms.get(code);
      if (!room) {
        // First peer sets the room PIN. The room (and its PIN) is deleted
        // as soon as both peers disconnect, so the next session starts fresh.
        room = { passwordHash: hashPassword(password), host: null, controller: null };
        rooms.set(code, room);
      } else if (!safeEqual(room.passwordHash, hashPassword(password))) {
        // Only wrong-PIN failures count, per code+IP. A correct PIN is
        // never locked out: it is checked before the limit and clears it.
        if (tooManyAuthFailures(code, ip)) {
          sendJson(ws, {
            type: 'error',
            code: 'rate_limited',
            message: 'অনেকবার ভুল PIN দেওয়া হয়েছে। একটু অপেক্ষা করে সঠিক PIN দিন।',
          });
          ws.close(4003, 'rate limited');
          return;
        }
        recordAuthFailure(code, ip);
        sendJson(ws, {
          type: 'error',
          code: 'wrong_pin',
          message: 'কোড বা PIN ভুল, আবার দেখে দিন।',
        });
        ws.close(4002, 'wrong pin');
        return;
      }
      clearAuthFailures(code, ip);

      // v3.1.0: a correct PIN replaces a stale same-role socket instead
      // of rejecting with role_taken. Phones that reconnect after a
      // network drop often leave a half-open socket behind; rejecting the
      // fresh connection caused endless role_taken loops. The PIN check
      // above already ran, so only the legitimate phone can replace.
      const stale = room[role] && room[role] !== ws ? room[role] : null;
      clearTimeout(authTimer);
      ws.authed = true;
      ws.role = role;
      ws.code = code;
      room[role] = ws;
      sendJson(ws, { type: 'auth_ok', role });
      sendJson(ws, { type: 'peer', present: Boolean(peerOf(room, role)) });
      notifyPeer(room, role);
      if (stale && stale.readyState !== WebSocket.CLOSED) {
        // Room slot already points at the new socket, so the stale
        // socket's close handler will not clear it or notify the peer.
        try { stale.close(4005, 'replaced by new connection'); } catch { /* ignore */ }
      }
      return;
    }

    const room = rooms.get(ws.code);
    if (!room) return;
    const peer = peerOf(room, ws.role);
    if (!peer || peer.readyState !== WebSocket.OPEN) return;

    if (isBinary) {
      // Screen frames: host -> controller only, latest-frame-wins.
      // Dropping here keeps ping/control from queueing behind stale video.
      if (ws.role !== 'host') return;
      if (peer.bufferedAmount > MAX_BUFFERED_BYTES) {
        droppedFrames += 1;
        return;
      }
      peer.send(data, { binary: true });
      return;
    }

    // Text messages: whitelist by type and direction. Oversized text
    // (file chunks are capped well below this) is dropped.
    if (data.length > 256 * 1024) return;
    let msg;
    try {
      msg = JSON.parse(data.toString());
    } catch {
      return;
    }
    const allowed =
      ws.role === 'controller'
        ? ['control', 'chat', 'file_offer', 'file_accept', 'file_reject', 'file_chunk', 'ping', 'feedback']
        : ['info', 'chat', 'file_offer', 'file_accept', 'file_reject', 'file_chunk', 'pong', 'app_list', 'ack', 'notification', 'clipboard'];
    if (allowed.includes(msg.type)) peer.send(JSON.stringify(msg));
  });

  ws.on('close', () => {
    clearTimeout(authTimer);
    if (!ws.authed || !ws.code) return;
    const room = rooms.get(ws.code);
    if (!room) return;
    if (room[ws.role] === ws) {
      room[ws.role] = null;
      notifyPeer(room, ws.role);
    }
    if (!room.host && !room.controller) rooms.delete(ws.code);
  });

  ws.on('error', () => {
    // Close handler cleans up.
  });
});

// Drop dead connections quickly (10s ping, terminate on missed pong) so
// rooms free up and phones reconnect instead of hanging half-open.
const heartbeat = setInterval(() => {
  for (const ws of wss.clients) {
    if (!ws.isAlive) {
      ws.terminate();
      continue;
    }
    ws.isAlive = false;
    ws.ping();
  }
}, 10000);
heartbeat.unref();

server.listen(PORT, () => {
  console.log(`CTH Remote Support relay listening on port ${PORT}`);
});
