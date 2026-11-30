'use strict';

const http = require('node:http');

let fileTokens = {};
try {
  fileTokens = JSON.parse(require('node:fs').readFileSync(require('node:path').join(__dirname, 'tokens.json'), 'utf8'));
} catch { /* tokens.json 不存在时只认环境变量 */ }
const agentToken = process.env.RELAY_AGENT_TOKEN || process.env.RELAY_TOKEN || fileTokens.agent;
const phoneToken = process.env.RELAY_PHONE_TOKEN || process.env.RELAY_TOKEN || fileTokens.phone;
if (!agentToken || !phoneToken) {
  throw new Error('RELAY_AGENT_TOKEN and RELAY_PHONE_TOKEN (or RELAY_TOKEN) are required');
}
const port = Number(process.env.PORT || 3000);
if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('Invalid PORT');

const limit = 100;
const commands = new Map();
const results = new Map();
const queue = [];
const phoneWaiters = new Set();
const resultWaiters = new Map();
const prefix = Date.now().toString(36) + '-' + Math.random().toString(36).slice(2);
let sequence = 0;

function send(res, status, value) {
  if (res.destroyed || res.writableEnded) return false;
  res.setHeader('Cache-Control', 'no-store');
  res.statusCode = status;
  if (status === 204) {
    res.end();
  } else {
    res.setHeader('Content-Type', 'application/json; charset=utf-8');
    res.end(JSON.stringify(value));
  }
  return true;
}

function wait(waiters, res, ms, timeoutStatus, timeoutBody, onEmpty = () => {}) {
  function cleanup() {
    clearTimeout(timer);
    res.off('close', cleanup);
    waiters.delete(finish);
    if (!waiters.size) onEmpty();
  }
  function finish(status, body) {
    cleanup();
    return send(res, status, body);
  }
  const timer = setTimeout(() => finish(timeoutStatus, timeoutBody), ms);
  waiters.add(finish);
  res.once('close', cleanup);
}

function dispatch() {
  for (const finish of phoneWaiters) {
    if (!queue.length) break;
    const id = queue[0];
    const entry = commands.get(id);
    if (finish(200, { id, cmd: entry.cmd })) {
      queue.shift();
      entry.dispatched = true;
    }
  }
}

function problem(status, message) {
  return Object.assign(new Error(message), { status });
}

function isObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

async function readObject(req, maxBytes) {
  let bytes = 0;
  const chunks = [];
  for await (const chunk of req) {
    bytes += chunk.length;
    if (bytes <= maxBytes) chunks.push(chunk);
  }
  if (bytes > maxBytes) throw problem(413, 'body too large');
  let value;
  try {
    value = JSON.parse(Buffer.concat(chunks).toString('utf8'));
  } catch {
    throw problem(400, 'invalid JSON');
  }
  if (!isObject(value)) throw problem(400, 'JSON object required');
  return value;
}

let cmdWindowStart = Date.now();
let cmdWindowCount = 0;

async function handle(req, res) {
  const path = req.url.split('?', 1)[0];
  const presented = req.headers['x-auth-token'];
  const required = path.startsWith('/phone/') ? phoneToken
    : path.startsWith('/agent/') ? agentToken : null;
  const authorized = required ? presented === required
    : presented === agentToken || presented === phoneToken;
  if (!authorized) {
    req.resume();
    return send(res, 401, { error: 'unauthorized' });
  }

  if (req.method === 'GET' && path === '/health') {
    return send(res, 200, { ok: true });
  }
  if (req.method === 'POST' && path === '/agent/cmd') {
    const nowMs = Date.now();
    if (nowMs - cmdWindowStart > 60_000) { cmdWindowStart = nowMs; cmdWindowCount = 0; }
    if (++cmdWindowCount > 120) throw problem(429, 'rate limit');
    const { cmd } = await readObject(req, 64 * 1024);
    if (!isObject(cmd) || typeof cmd.action !== 'string' || !cmd.action ||
        (Object.hasOwn(cmd, 'params') && !isObject(cmd.params))) {
      throw problem(400, 'expected cmd.action and optional object cmd.params');
    }

    const id = prefix + '-' + (++sequence).toString(36);
    console.log(new Date().toISOString(), 'cmd', id, cmd.action);
    commands.set(id, { cmd, dispatched: false });
    queue.push(id);
    if (commands.size > limit) {
      const oldest = commands.keys().next().value;
      commands.delete(oldest);
      if (queue[0] === oldest) queue.shift();
    }
    send(res, 200, { id });
    dispatch();
    return;
  }
  if (req.method === 'GET' && path === '/phone/poll') {
    wait(phoneWaiters, res, 25_000, 204);
    dispatch();
    return;
  }
  if (req.method === 'POST' && path === '/phone/result') {
    const body = await readObject(req, 8 * 1024 * 1024);
    const { id, ok, data } = body;
    if (typeof id !== 'string' || !id || typeof ok !== 'boolean' ||
        !Object.hasOwn(body, 'data')) {
      throw problem(400, 'expected id, ok and data');
    }
    if (results.has(id)) return send(res, 200, { ok: true });
    if (!commands.get(id)?.dispatched) {
      throw problem(404, 'command has expired or was not dispatched');
    }

    console.log(new Date().toISOString(), 'result', id, ok);
    const result = { ok, data };
    results.set(id, result);
    if (results.size > limit) results.delete(results.keys().next().value);
    for (const finish of resultWaiters.get(id) || []) finish(200, result);
    return send(res, 200, { ok: true });
  }
  const match = /^\/agent\/result\/([a-z0-9-]+)$/.exec(path);
  if (req.method === 'GET' && match) {
    const id = match[1];
    if (results.has(id)) return send(res, 200, results.get(id));
    let waiters = resultWaiters.get(id);
    if (!waiters) {
      waiters = new Set();
      resultWaiters.set(id, waiters);
    }
    wait(waiters, res, 60_000, 200, { pending: true }, () => resultWaiters.delete(id));
    return;
  }
  req.resume();
  return send(res, 404, { error: 'not found' });
}

http.createServer((req, res) => {
  handle(req, res).catch((error) => {
    if (!res.destroyed) {
      send(res, error.status || 500, { error: error.status ? error.message : 'internal error' });
    }
  });
}).listen(port, '0.0.0.0', () => console.log('Phone relay listening on port ' + port));
