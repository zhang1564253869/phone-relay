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
const object = x => x !== null && typeof x === 'object' && !Array.isArray(x);

function parse(bytes) {
  try {
    const text = utf8.decode(bytes);
    let quoted = false;
    let escaped = false;
    let depth = 0;
    let fields = 0;

    for (const c of text) {
      if (quoted) {
        if (escaped) escaped = false;
        else if (c === '\\') escaped = true;
        else if (c === '"') quoted = false;
      } else if (c === '"') {
        quoted = true;
      } else if (c === '}' || c === ']') {
        depth--;
      } else if (c === '{' || c === '[') {
        if (++depth > 128) throw problem(413, 'JSON too deep');
      } else if ((c === ',' || c === ':') && ++fields > 160000) {
        throw problem(413, 'JSON too complex');
      }
    }

    const value = JSON.parse(text);
    if (object(value)) return value;
  } catch (e) {
    if (e.status) throw e;
  }
  throw problem(400, 'invalid JSON object');
}

async function digest(text) {
  return new Uint8Array(await crypto.subtle.digest('SHA-256', encoder.encode(text)));
}

function sleepUntil(set, ms, signal) {
  return new Promise(resolve => {
    if (signal.aborted) return resolve();
    function wake() {
      clearTimeout(timer);
      signal.removeEventListener('abort', wake);
      set.delete(wake);
      resolve();
    }
    const timer = setTimeout(wake, Math.max(0, ms));
    signal.addEventListener('abort', wake, { once: true });
    set.add(wake);
  });
}

class MemoryStore {
  constructor() { this.rows = new Map(); }
  get(k) { return this.rows.get(k); }
  put(k, v) { this.rows.set(k, v); }
  del(k) { this.rows.delete(k); }

  tx(fn) {
    const before = this.rows;
    this.rows = new Map(before);
    try {
      return fn();
    } catch (e) {
      this.rows = before;
      throw e;
    }
  }
}

class Relay {
  constructor(store, env, equal) {
    this.db = store;
    this.equal = equal;
    const agent = env.RELAY_AGENT_TOKEN || env.RELAY_TOKEN;
    const phone = env.RELAY_PHONE_TOKEN || env.RELAY_TOKEN;
    this.keys = agent && phone && Promise.all([digest(agent), digest(phone)]);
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
      for (const r of rows) {
        if (r.phase === 'queued') {
          r.phase = 'cancelled';
          r.until = Date.now();
        }
      }
      this.save(rows);
    });
  }

  rows() { return JSON.parse(this.db.get('rows') || '[]'); }
  save(rows) { this.db.put('rows', JSON.stringify(rows)); }

  wake(id) {
    for (const wake of this.waits.get(id) || []) wake();
  }

  sweep(rows, now) {
    for (let i = rows.length - 1; i >= 0; i--) {
      const r = rows[i];
      if (r.phase === 'queued' && now >= r.until) {
        rows.splice(i, 1);
        this.wake(r.id);
      }
    }
  }

  cleanPayloads() {
    const live = new Set(this.rows().filter(r => r.phase === 'queued').map(r => r.id));
    for (const id of this.payloads.keys()) {
      if (!live.has(id)) this.payloads.delete(id);
    }
  }

  drop(r) {
    for (let i = 0; i < (r.parts || 0); i++) this.db.del(r.id + '/' + i);
  }

  gc() {
    const count = this.db.tx(() => {
      const rows = this.rows();
      const now = Date.now();
      this.sweep(rows, now);
      const keep = rows.filter(r => {
        if (r.phase === 'queued' || r.until + 300000 > now || this.downloads.has(r.id))
          return true;
        this.drop(r);
        return false;
      });
      this.save(keep);
      const keys = JSON.parse(this.db.get('keys') || '[]').filter(k => k.until > now);
      this.db.put('keys', JSON.stringify(keys));
      return keep.length + keys.length;
    });
    this.cleanPayloads();
    return count;
  }

  async authenticated(token, role, peer) {
    if (!this.keys) throw problem(500, 'relay tokens missing');
    const now = Date.now();
    const prior = this.bad.get(peer);
    if (prior && prior.until > now && prior.n >= 30)
      throw problem(429, 'too many authentication failures');

    const [agent, phone] = await this.keys;
    const h = await digest(token || '');
    const ma = this.equal(h, agent);
    const mp = this.equal(h, phone);
    if (token && (role === 'agent' ? ma : role === 'phone' ? mp : ma || mp)) return;

    const record = this.bad.get(peer);
    const count = record && record.until > now ? record : { n: 0, until: now + 60000 };
    if (!this.bad.has(peer) && this.bad.size >= 1024)
      this.bad.delete(this.bad.keys().next().value);
    this.bad.set(peer, count);
    count.n++;
    throw problem(401, 'unauthorized');
  }

  async body(req, large) {
    const field = large ? 'uploads' : 'smallUploads';
    if (this[field] >= (large ? 1 : 8)) throw problem(429, 'too many uploads');
    this[field]++;
    try {
      const bytes = await req.read(large ? 8 * MiB : 64 * KiB);
      if (req.signal.aborted) throw problem(400, 'request aborted');
      return parse(bytes);
    } finally {
      this[field]--;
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

    const keys = JSON.parse(this.db.get('keys') || '[]').filter(k => k.until > now);
    const prior = key && keys.find(k => k.key === key);
    if (prior) {
      if (prior.hash !== hash) throw problem(409, 'request ID already used for another command');
      return { id: prior.id, fresh: false };
    }

    const times = JSON.parse(this.db.get('times') || '[]').filter(t => now - t < 60000);
    if (times.length >= 120) throw problem(429, 'rate limit exceeded');
    if (rows.length >= 100) {
      const index = rows.findIndex(r => !this.downloads.has(r.id) &&
        (r.phase === 'done' || r.phase === 'cancelled' ||
          (r.phase === 'sent' && r.until <= now)));
      if (index < 0) throw problem(429, 'all command slots are active');
      this.drop(rows[index]);
      this.wake(rows[index].id);
      rows.splice(index, 1);
    }

    const id = crypto.randomUUID();
    rows.push({ id, phase: 'queued', until: now + 60000 });
    this.save(rows);
    this.db.put('times', JSON.stringify([...times, now]));
    if (key) {
      keys.push({ key, hash, id, until: now + 300000 });
      this.db.put('keys', JSON.stringify(keys));
    }
    return { id, fresh: true };
  }

  take() {
    const rows = this.rows();
    const n = rows.length;
    const now = Date.now();
    this.sweep(rows, now);
    const r = rows.find(x => x.phase === 'queued');
    if (!r) {
      if (rows.length !== n) this.save(rows);
      return null;
    }

    const cmd = JSON.parse(this.payloads.get(r.id));
    const reply = json(200, { id: r.id, cmd, validForMs: r.until - now });
    r.phase = 'sent';
    // 最长手势、Android 回调等待和结果上传各有自己的预算。
    r.until = now + 135000;
    this.save(rows);
    return reply;
  }

  async poll(signal) {
    const end = Date.now() + 25000;
    while (!signal.aborted) {
      const response = this.db.tx(() => this.take());
      if (response) {
        this.cleanPayloads();
        return response;
      }
      const left = end - Date.now();
      if (left <= 0) break;
      if (this.polls.size >= 20) throw problem(429, 'too many phone polls');
      await sleepUntil(this.polls, left, signal);
    }
    return empty();
  }

  complete(b) {
    if (typeof b.id !== 'string' || typeof b.ok !== 'boolean' || !Object.hasOwn(b, 'data'))
      throw problem(400, 'expected id, ok and data');

    const rows = this.rows();
    const r = rows.find(x => x.id === b.id);
    if (!r || r.phase === 'queued' || r.phase === 'cancelled')
      throw problem(404, 'not dispatched');
    if (r.phase === 'done') return json(200, { ok: true });
    if (Date.now() >= r.until) throw problem(404, 'receipt window expired');

    const bytes = encoder.encode(JSON.stringify({ ok: b.ok, data: b.data }));
    if (bytes.length > 8 * MiB) throw problem(413, 'result too large');
    const kept = rows.filter(x => x.parts).sort((a, b) => a.order - b.order);
    r.order = (kept.at(-1)?.order || 0) + 1;
    let total = bytes.length + kept.reduce((n, x) => n + x.size, 0);
    while (kept.length >= 30 || total > 24 * MiB) {
      const victim = kept.findIndex(x => !this.downloads.has(x.id));
      if (victim < 0) throw problem(429, 'cached results in use');
      const [old] = kept.splice(victim, 1);
      this.drop(old);
      total -= old.size;
      old.parts = old.size = 0;
    }

    r.phase = 'done';
    r.until = Date.now();
    r.size = bytes.length;
    r.parts = Math.ceil(bytes.length / (64 * KiB));
    for (let i = 0; i < r.parts; i++) {
      this.db.put(r.id + '/' + i, bytes.slice(i * 64 * KiB, (i + 1) * 64 * KiB));
    }
    this.save(rows);
    this.wake(r.id);
    return json(200, { ok: true });
  }

  result(r) {
    if (!r.parts) throw problem(404, 'result evicted');
    if (this.readers >= 32) throw problem(429, 'too many downloads');
    const db = this.db;
    const pins = this.downloads;
    pins.set(r.id, (pins.get(r.id) || 0) + 1);
    this.readers++;

    let i = 0;
    let timer;
    let released = false;
    const release = () => {
      if (released) return;
      released = true;
      clearTimeout(timer);
      this.readers--;
      const n = pins.get(r.id) - 1;
      if (n) pins.set(r.id, n);
      else pins.delete(r.id);
    };
    const body = new ReadableStream({
      start(c) {
        timer = setTimeout(() => {
          release();
          c.error(new Error('download timeout'));
        }, 60000);
      },
      pull(c) {
        try {
          const chunk = db.get(r.id + '/' + i++);
          if (!chunk) throw new Error('incomplete cached result');
          c.enqueue(new Uint8Array(chunk));
          if (i === r.parts) {
            release();
            c.close();
          }
        } catch (e) {
          release();
          c.error(e);
        }
      },
      cancel: release,
    });
    return new Response(body, { headers: { ...headers, 'content-length': String(r.size) } });
  }

  async lookup(id, signal) {
    const end = Date.now() + 60000;
    while (!signal.aborted) {
      const r = this.rows().find(x => x.id === id);
      const now = Date.now();
      if (!r || (r.phase === 'queued' && now >= r.until))
        throw problem(404, 'unknown or expired command');
      if (r.phase === 'cancelled')
        return json(200, { ok: false, data: { reason: '中继已重启，命令未派发' } });
      if (r.phase === 'done') return this.result(r);
      if (r.phase === 'sent' && now >= r.until)
        return json(200, { ok: false, data: { reason: '未收到回执，执行状态未知，请先在手机上核实' } });
      if (now >= end) return json(200, { pending: true });
      if (this.waitCount >= 100) throw problem(429, 'too many result waiters');

      const set = this.waits.get(id) || new Set();
      this.waits.set(id, set);
      this.waitCount++;
      try {
        await sleepUntil(set, Math.min(end, r.until) - now, signal);
      } finally {
        this.waitCount--;
        if (!set.size && this.waits.get(id) === set) this.waits.delete(id);
      }
    }
    return empty();
  }

  async handle(req) {
    try {
      const { method, path, token, signal } = req;
      const route = method + ' ' + path;
      const result = method === 'GET' && path.startsWith('/agent/result/');
      if (!result && ![
        'GET /health', 'POST /agent/cmd', 'GET /phone/poll', 'POST /phone/result',
      ].includes(route)) throw problem(404, 'not found');

      await this.authenticated(token, path === '/health' ? 'any' : path.split('/')[1], req.peer);
      if (this.device && path.startsWith('/phone/') &&
          !this.equal(await digest(req.device || ''), await this.device))
        throw problem(401, 'unauthorized');
      if (signal.aborted) return empty();
      if (route === 'GET /health') return json(200, { ok: true });
      if (route === 'GET /phone/poll') return await this.poll(signal);
      if (result) {
        let id;
        try { id = decodeURIComponent(path.slice('/agent/result/'.length)); }
        catch { throw problem(400, 'invalid command id'); }
        if (!id) throw problem(400, 'invalid command id');
        return await this.lookup(id, signal);
      }
      if (route === 'POST /phone/result') {
        const b = await this.body(req, true);
        if (signal.aborted) throw problem(400, 'request aborted');
        return this.db.tx(() => this.complete(b));
      }

      const key = req.key || '';
      if (key && !/^[a-zA-Z0-9_-]{1,80}$/.test(key)) throw problem(400, 'invalid request ID');
      const bodyObj = await this.body(req, false);
      const cmd = bodyObj.cmd !== undefined ? bodyObj.cmd : bodyObj;
      const hash = key ? Array.from(await digest(JSON.stringify(cmd) || '')).join('.') : '';
      if (signal.aborted) throw problem(400, 'request aborted');
      const { id, fresh } = this.db.tx(() => this.submit(cmd, key, hash));
      if (fresh) {
        this.payloads.set(id, JSON.stringify({ action: cmd.action, params: cmd.params || {} }));
        this.cleanPayloads();
        Array.from(this.polls).pop()?.();
      }
      return json(200, { id });
    } catch (e) {
      return json(e.status || 500, { error: e.status ? e.message : 'internal error' });
    }
  }
}

module.exports = { Relay, MemoryStore, problem };
