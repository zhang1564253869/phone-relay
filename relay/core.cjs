'use strict';

const KiB = 1024;
const MiB = KiB * KiB;
const encoder = new TextEncoder();
const utf8 = new TextDecoder('utf-8', { fatal: true });
const headers = {
  'content-type': 'application/json; charset=utf-8',
  'cache-control': 'no-store',
};

const json = (status, value) =>
  new Response(JSON.stringify(value), { status, headers });
const empty = () => new Response(null, { status: 204 });
const problem = (status, message) => Object.assign(new Error(message), { status });
const object = value =>
  value !== null && typeof value === 'object' && !Array.isArray(value);

function parse(bytes) {
  try {
    const text = utf8.decode(bytes);
    let inString = false;
    let escaped = false;
    let depth = 0;
    let separators = 0;

    for (const char of text) {
      if (inString) {
        if (escaped) escaped = false;
        else if (char === '\\') escaped = true;
        else if (char === '"') inString = false;
      } else if (char === '"') {
        inString = true;
      } else if (char === '}' || char === ']') {
        depth--;
      } else if (char === '{' || char === '[') {
        if (++depth > 128) throw problem(413, 'JSON too deep');
      } else if ((char === ',' || char === ':') && ++separators > 160000) {
        throw problem(413, 'JSON too complex');
      }
    }

    const value = JSON.parse(text);
    if (object(value)) return value;
  } catch (error) {
    if (error.status) throw error;
  }
  throw problem(400, 'invalid JSON object');
}

async function digest(text) {
  return new Uint8Array(await crypto.subtle.digest('SHA-256', encoder.encode(text)));
}

function sleepUntil(waiters, delayMs, signal) {
  return new Promise(resolve => {
    if (signal.aborted) return resolve();

    function wake() {
      clearTimeout(timer);
      signal.removeEventListener('abort', wake);
      waiters.delete(wake);
      resolve();
    }

    const timer = setTimeout(wake, Math.max(0, delayMs));
    signal.addEventListener('abort', wake, { once: true });
    waiters.add(wake);
  });
}

class MemoryStore {
  constructor() {
    this.rows = new Map();
  }

  get(key) {
    return this.rows.get(key);
  }

  put(key, value) {
    this.rows.set(key, value);
  }

  del(key) {
    this.rows.delete(key);
  }

  tx(operation) {
    const previousRows = this.rows;
    this.rows = new Map(previousRows);
    try {
      return operation();
    } catch (error) {
      this.rows = previousRows;
      throw error;
    }
  }
}

function unexpiredRequestKeys(store, now) {
  return JSON.parse(store.get('keys') || '[]').filter(entry => entry.until > now);
}

function resultChunkKey(id, index) {
  return id + '/' + index;
}

class Relay {
  constructor(store, env, equal) {
    this.db = store;
    this.equal = equal;
    const agentToken = env.RELAY_AGENT_TOKEN || env.RELAY_TOKEN;
    const phoneToken = env.RELAY_PHONE_TOKEN || env.RELAY_TOKEN;
    this.keys = agentToken && phoneToken && Promise.all([digest(agentToken), digest(phoneToken)]);
    this.device = env.RELAY_DEVICE_ID && digest(env.RELAY_DEVICE_ID);
    this.payloads = new Map();
    this.polls = new Set();
    this.waits = new Map();
    this.waitCount = 0;
    this.uploads = 0;
    this.smallUploads = 0;
    this.bad = new Map();
    this.downloads = new Map();
    this.readers = 0;

    this.db.tx(() => {
      const rows = this.rows();
      for (const row of rows) {
        if (row.phase === 'queued') {
          row.phase = 'cancelled';
          row.until = Date.now();
        }
      }
      this.save(rows);
    });
  }

  rows() {
    return JSON.parse(this.db.get('rows') || '[]');
  }

  save(rows) {
    this.db.put('rows', JSON.stringify(rows));
  }

  wake(id) {
    for (const wakeWaiter of this.waits.get(id) || []) wakeWaiter();
  }

  sweep(rows, now) {
    for (let index = rows.length - 1; index >= 0; index--) {
      const row = rows[index];
      if (row.phase === 'queued' && now >= row.until) {
        rows.splice(index, 1);
        this.wake(row.id);
      }
    }
  }

  cleanPayloads() {
    const queuedIds = new Set(
      this.rows().filter(row => row.phase === 'queued').map(row => row.id),
    );
    for (const id of this.payloads.keys()) {
      if (!queuedIds.has(id)) this.payloads.delete(id);
    }
  }

  drop(row) {
    for (let index = 0; index < (row.parts || 0); index++) {
      this.db.del(resultChunkKey(row.id, index));
    }
  }

  gc() {
    const count = this.db.tx(() => {
      const rows = this.rows();
      const now = Date.now();
      this.sweep(rows, now);

      const retainedRows = rows.filter(row => {
        if (row.phase === 'queued' || row.until + 300000 > now || this.downloads.has(row.id)) {
          return true;
        }
        this.drop(row);
        return false;
      });
      this.save(retainedRows);

      const requestKeys = unexpiredRequestKeys(this.db, now);
      this.db.put('keys', JSON.stringify(requestKeys));
      return retainedRows.length + requestKeys.length;
    });
    this.cleanPayloads();
    return count;
  }

  async authenticated(token, role, peer) {
    if (!this.keys) throw problem(500, 'relay tokens missing');
    const now = Date.now();
    const prior = this.bad.get(peer);
    if (prior && prior.until > now && prior.n >= 30) {
      throw problem(429, 'too many authentication failures');
    }

    const [agent, phone] = await this.keys;
    const tokenDigest = await digest(token || '');
    const matchesAgent = this.equal(tokenDigest, agent);
    const matchesPhone = this.equal(tokenDigest, phone);
    if (token && (role === 'agent' ? matchesAgent : role === 'phone' ? matchesPhone : matchesAgent || matchesPhone)) {
      return;
    }

    const record = this.bad.get(peer);
    const failures = record && record.until > now ? record : { n: 0, until: now + 60000 };
    if (!this.bad.has(peer) && this.bad.size >= 1024) {
      this.bad.delete(this.bad.keys().next().value);
    }
    this.bad.set(peer, failures);
    failures.n++;
    throw problem(401, 'unauthorized');
  }

  async body(req, large) {
    const counter = large ? 'uploads' : 'smallUploads';
    if (this[counter] >= (large ? 1 : 8)) throw problem(429, 'too many uploads');
    this[counter]++;
    try {
      const bytes = await req.read(large ? 8 * MiB : 64 * KiB);
      if (req.signal.aborted) throw problem(400, 'request aborted');
      return parse(bytes);
    } finally {
      this[counter]--;
    }
  }

  submit(cmd, key, hash) {
    if (!object(cmd) || typeof cmd.action !== 'string' || !cmd.action ||
        (cmd.params !== undefined && !object(cmd.params))) {
      throw problem(400, 'invalid command');
    }

    const now = Date.now();
    const rows = this.rows();
    this.sweep(rows, now);

    const requestKeys = unexpiredRequestKeys(this.db, now);
    const existingKey = key && requestKeys.find(entry => entry.key === key);
    if (existingKey) {
      if (existingKey.hash !== hash) {
        throw problem(409, 'request ID already used for another command');
      }
      return { id: existingKey.id, fresh: false };
    }

    const recentTimes = JSON.parse(this.db.get('times') || '[]').filter(time => now - time < 60000);
    if (recentTimes.length >= 120) throw problem(429, 'rate limit exceeded');
    if (rows.length >= 100) {
      const evictionIndex = rows.findIndex(row => !this.downloads.has(row.id) &&
        (row.phase === 'done' || row.phase === 'cancelled' ||
          (row.phase === 'sent' && row.until <= now)));
      if (evictionIndex < 0) throw problem(429, 'all command slots are active');
      this.drop(rows[evictionIndex]);
      this.wake(rows[evictionIndex].id);
      rows.splice(evictionIndex, 1);
    }

    const id = crypto.randomUUID();
    rows.push({ id, phase: 'queued', until: now + 60000 });
    this.save(rows);
    this.db.put('times', JSON.stringify([...recentTimes, now]));
    if (key) {
      requestKeys.push({ key, hash, id, until: now + 300000 });
      this.db.put('keys', JSON.stringify(requestKeys));
    }
    return { id, fresh: true };
  }

  take() {
    const rows = this.rows();
    const initialRowCount = rows.length;
    const now = Date.now();
    this.sweep(rows, now);

    const row = rows.find(candidate => candidate.phase === 'queued');
    if (!row) {
      if (rows.length !== initialRowCount) this.save(rows);
      return null;
    }

    const cmd = JSON.parse(this.payloads.get(row.id));
    const response = json(200, { id: row.id, cmd, validForMs: row.until - now });
    row.phase = 'sent';
    // 最长手势、Android 回调等待和结果上传各有自己的预算。
    row.until = now + 135000;
    this.save(rows);
    return response;
  }

  async poll(signal) {
    const deadline = Date.now() + 25000;
    while (!signal.aborted) {
      const response = this.db.tx(() => this.take());
      if (response) {
        this.cleanPayloads();
        return response;
      }

      const remainingMs = deadline - Date.now();
      if (remainingMs <= 0) break;
      if (this.polls.size >= 20) throw problem(429, 'too many phone polls');
      await sleepUntil(this.polls, remainingMs, signal);
    }
    return empty();
  }

  complete(receipt) {
    if (typeof receipt.id !== 'string' || typeof receipt.ok !== 'boolean' ||
        !Object.hasOwn(receipt, 'data')) {
      throw problem(400, 'expected id, ok and data');
    }

    const rows = this.rows();
    const row = rows.find(candidate => candidate.id === receipt.id);
    if (!row || row.phase === 'queued' || row.phase === 'cancelled') {
      throw problem(404, 'not dispatched');
    }
    if (row.phase === 'done') return json(200, { ok: true });
    if (Date.now() >= row.until) throw problem(404, 'receipt window expired');

    const bytes = encoder.encode(JSON.stringify({ ok: receipt.ok, data: receipt.data }));
    if (bytes.length > 8 * MiB) throw problem(413, 'result too large');

    const cachedRows = rows.filter(candidate => candidate.parts).sort((a, b) => a.order - b.order);
    row.order = (cachedRows.at(-1)?.order || 0) + 1;
    let totalBytes = bytes.length + cachedRows.reduce((total, cached) => total + cached.size, 0);
    while (cachedRows.length >= 30 || totalBytes > 24 * MiB) {
      const evictionIndex = cachedRows.findIndex(cached => !this.downloads.has(cached.id));
      if (evictionIndex < 0) throw problem(429, 'cached results in use');
      const [evicted] = cachedRows.splice(evictionIndex, 1);
      this.drop(evicted);
      totalBytes -= evicted.size;
      evicted.parts = evicted.size = 0;
    }

    const chunkSize = 64 * KiB;
    row.phase = 'done';
    row.until = Date.now();
    row.size = bytes.length;
    row.parts = Math.ceil(bytes.length / chunkSize);
    for (let index = 0; index < row.parts; index++) {
      this.db.put(
        resultChunkKey(row.id, index),
        bytes.slice(index * chunkSize, (index + 1) * chunkSize),
      );
    }
    this.save(rows);
    this.wake(row.id);
    return json(200, { ok: true });
  }

  result(row) {
    if (!row.parts) throw problem(404, 'result evicted');
    if (this.readers >= 32) throw problem(429, 'too many downloads');
    const db = this.db;
    const downloads = this.downloads;
    downloads.set(row.id, (downloads.get(row.id) || 0) + 1);
    this.readers++;

    let partIndex = 0;
    let timer;
    let released = false;
    const release = () => {
      if (released) return;
      released = true;
      clearTimeout(timer);
      this.readers--;
      const remaining = downloads.get(row.id) - 1;
      if (remaining) downloads.set(row.id, remaining);
      else downloads.delete(row.id);
    };

    const body = new ReadableStream({
      start(controller) {
        timer = setTimeout(() => {
          release();
          controller.error(new Error('download timeout'));
        }, 60000);
      },
      pull(controller) {
        try {
          const chunk = db.get(resultChunkKey(row.id, partIndex++));
          if (!chunk) throw new Error('incomplete cached result');
          controller.enqueue(new Uint8Array(chunk));
          if (partIndex === row.parts) {
            release();
            controller.close();
          }
        } catch (error) {
          release();
          controller.error(error);
        }
      },
      cancel: release,
    });
    return new Response(body, { headers: { ...headers, 'content-length': String(row.size) } });
  }

  async lookup(id, signal) {
    const deadline = Date.now() + 60000;
    while (!signal.aborted) {
      const row = this.rows().find(candidate => candidate.id === id);
      const now = Date.now();
      if (!row || (row.phase === 'queued' && now >= row.until)) {
        throw problem(404, 'unknown or expired command');
      }
      if (row.phase === 'cancelled') {
        return json(200, { ok: false, data: { reason: '中继已重启，命令未派发' } });
      }
      if (row.phase === 'done') return this.result(row);
      if (row.phase === 'sent' && now >= row.until) {
        return json(200, {
          ok: false,
          data: { reason: '未收到回执，执行状态未知，请先在手机上核实' },
        });
      }
      if (now >= deadline) return json(200, { pending: true });
      if (this.waitCount >= 100) throw problem(429, 'too many result waiters');

      const waiters = this.waits.get(id) || new Set();
      this.waits.set(id, waiters);
      this.waitCount++;
      try {
        await sleepUntil(waiters, Math.min(deadline, row.until) - now, signal);
      } finally {
        this.waitCount--;
        if (!waiters.size && this.waits.get(id) === waiters) this.waits.delete(id);
      }
    }
    return empty();
  }

  async handle(req) {
    try {
      const { method, path, token, signal } = req;
      const route = method + ' ' + path;
      const resultPrefix = '/agent/result/';
      const isResultRequest = method === 'GET' && path.startsWith(resultPrefix);
      if (!isResultRequest && ![
        'GET /health',
        'POST /agent/cmd',
        'GET /phone/poll',
        'POST /phone/result',
      ].includes(route)) {
        throw problem(404, 'not found');
      }

      await this.authenticated(token, path === '/health' ? 'any' : path.split('/')[1], req.peer);
      if (this.device && path.startsWith('/phone/') &&
          !this.equal(await digest(req.device || ''), await this.device)) {
        throw problem(401, 'unauthorized');
      }
      if (signal.aborted) return empty();
      if (route === 'GET /health') return json(200, { ok: true });
      if (route === 'GET /phone/poll') return await this.poll(signal);

      if (isResultRequest) {
        let id;
        try {
          id = decodeURIComponent(path.slice(resultPrefix.length));
        } catch {
          throw problem(400, 'invalid command id');
        }
        if (!id) throw problem(400, 'invalid command id');
        return await this.lookup(id, signal);
      }

      if (route === 'POST /phone/result') {
        const receipt = await this.body(req, true);
        if (signal.aborted) throw problem(400, 'request aborted');
        return this.db.tx(() => this.complete(receipt));
      }

      const key = req.key || '';
      if (key && !/^[a-zA-Z0-9_-]{1,80}$/.test(key)) throw problem(400, 'invalid request ID');
      const body = await this.body(req, false);
      const cmd = body.cmd !== undefined ? body.cmd : body;
      const hash = key ? Array.from(await digest(JSON.stringify(cmd) || '')).join('.') : '';
      if (signal.aborted) throw problem(400, 'request aborted');
      const { id, fresh } = this.db.tx(() => this.submit(cmd, key, hash));
      if (fresh) {
        this.payloads.set(id, JSON.stringify({ action: cmd.action, params: cmd.params || {} }));
        this.cleanPayloads();
        const wakePoll = Array.from(this.polls).pop();
        wakePoll?.();
      }
      return json(200, { id });
    } catch (error) {
      return json(error.status || 500, { error: error.status ? error.message : 'internal error' });
    }
  }
}

module.exports = { Relay, MemoryStore, problem };