'use strict';

/**
 * CTH Remote Support relay.
 *
 * - One room per pairing code, exactly one host + one controller.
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
const MAX_AUTH_FAILURES_PER_IP = 20;
const AUTH_FAILURE_WINDOW_MS = 10 * 60 * 1000;

const rooms = new Map(); // code -> { passwordHash, host, controller }
const authFailures = new Map(); // ip -> { count, firstAt }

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

function recordAuthFailure(ip) {
  const now = Date.now();
  const entry = authFailures.get(ip);
  if (!entry || now - entry.firstAt > AUTH_FAILURE_WINDOW_MS) {
    authFailures.set(ip, { count: 1, firstAt: now });
  } else {
    entry.count += 1;
  }
}

function tooManyAuthFailures(ip) {
  const entry = authFailures.get(ip);
  if (!entry) return false;
  if (Date.now() - entry.firstAt > AUTH_FAILURE_WINDOW_MS) {
    authFailures.delete(ip);
    return false;
  }
  return entry.count >= MAX_AUTH_FAILURES_PER_IP;
}

const server = http.createServer((req, res) => {
  if (req.url === '/health' || req.url === '/') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ ok: true, rooms: rooms.size }));
    return;
  }
  res.writeHead(404, { 'Content-Type': 'text/plain' });
  res.end('not found');
});

const wss = new WebSocketServer({ server, maxPayload: MAX_PAYLOAD });

wss.on('connection', (ws, req) => {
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
      if (tooManyAuthFailures(ip)) {
        sendJson(ws, { type: 'error', message: 'Too many failed attempts. Try later.' });
        ws.close(4003, 'rate limited');
        return;
      }
      const role = msg.role;
      const code = String(msg.code || '').trim();
      const password = String(msg.password || '');
      if ((role !== 'host' && role !== 'controller') || code.length < 6 || password.length < 8) {
        recordAuthFailure(ip);
        sendJson(ws, { type: 'error', message: 'Invalid pairing code or password.' });
        ws.close(4002, 'invalid auth');
        return;
      }

      let room = rooms.get(code);
      if (!room) {
        room = { passwordHash: hashPassword(password), host: null, controller: null };
        rooms.set(code, room);
      } else if (!safeEqual(room.passwordHash, hashPassword(password))) {
        recordAuthFailure(ip);
        sendJson(ws, { type: 'error', message: 'Wrong password for this pairing code.' });
        ws.close(4002, 'wrong password');
        return;
      }

      if (room[role] && room[role].readyState === WebSocket.OPEN) {
        sendJson(ws, { type: 'error', message: `A ${role} is already connected with this code.` });
        ws.close(4004, 'role taken');
        return;
      }

      clearTimeout(authTimer);
      ws.authed = true;
      ws.role = role;
      ws.code = code;
      room[role] = ws;
      sendJson(ws, { type: 'auth_ok', role });
      sendJson(ws, { type: 'peer', present: Boolean(peerOf(room, role)) });
      notifyPeer(room, role);
      return;
    }

    const room = rooms.get(ws.code);
    if (!room) return;
    const peer = peerOf(room, ws.role);
    if (!peer || peer.readyState !== WebSocket.OPEN) return;

    if (isBinary) {
      // Screen frames: host -> controller only.
      if (ws.role === 'host') peer.send(data, { binary: true });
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
        ? ['control', 'chat', 'file_offer', 'file_accept', 'file_reject', 'file_chunk', 'ping']
        : ['info', 'chat', 'file_offer', 'file_accept', 'file_reject', 'file_chunk', 'pong', 'app_list', 'ack', 'notification'];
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

// Drop dead connections so rooms free up for auto-reconnect.
const heartbeat = setInterval(() => {
  for (const ws of wss.clients) {
    if (!ws.isAlive) {
      ws.terminate();
      continue;
    }
    ws.isAlive = false;
    ws.ping();
  }
}, 30000);
heartbeat.unref();

server.listen(PORT, () => {
  console.log(`CTH Remote Support relay listening on port ${PORT}`);
});
