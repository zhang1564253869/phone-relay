import core from '../relay/core.cjs';
const { Relay, problem } = core;

class SqlStore {
  constructor(storage) {
    this.storage = storage;
    this.sql = storage.sql;
    this.sql.exec('CREATE TABLE IF NOT EXISTS relay_v2 (k TEXT PRIMARY KEY, v BLOB NOT NULL)');
  }
  get(k) {
    for (const row of this.sql.exec('SELECT v FROM relay_v2 WHERE k=?', k)) return row.v;
  }
  put(k, v) {
    const value = typeof v === 'string' ? v : v.buffer.slice(v.byteOffset, v.byteOffset + v.byteLength);
    this.sql.exec('INSERT OR REPLACE INTO relay_v2 VALUES (?,?)', k, value);
  }
  del(k) { this.sql.exec('DELETE FROM relay_v2 WHERE k=?', k); }
  tx(fn) { return this.storage.transactionSync(fn); }
}

async function read(request, max) {
  const signal = request.signal;
  const length = Number(request.headers.get('content-length'));
  if (length > max) {
    request.body?.cancel().catch(() => {});
    throw problem(413, 'body too large');
  }
  if (!request.body || signal.aborted) throw problem(400, 'missing or aborted body');

  const reader = request.body.getReader();
  let expired = false;
  const cancel = () => { reader.cancel().catch(() => {}); };
  const timer = setTimeout(() => {
    expired = true;
    cancel();
  }, 30000);
  signal.addEventListener('abort', cancel, { once: true });
  try {
    const size = Number.isSafeInteger(length) && length > 0 ? Math.min(length, max) : max;
    const buf = new Uint8Array(size);
    let n = 0;
    for (;;) {
      const { done, value } = await reader.read();
      if (expired) throw problem(408, 'upload timed out');
      if (signal.aborted) throw problem(400, 'request aborted');
      if (done) break;
      if (value.length > buf.length - n) {
        cancel();
        throw problem(413, 'body too large');
      }
      buf.set(value, n);
      n += value.length;
    }
    if (length > 0 && n !== length) throw problem(400, 'truncated body');
    return buf.subarray(0, n);
  } finally {
    clearTimeout(timer);
    signal.removeEventListener('abort', cancel);
    reader.releaseLock();
  }
}

export class RelayDO {
  constructor(state, env) {
    this.storage = state.storage;
    this.relay = new Relay(new SqlStore(this.storage), env,
      (a, b) => crypto.subtle.timingSafeEqual(a, b));
  }

  async alarm() {
    if (this.relay.gc()) await this.storage.setAlarm(Date.now() + 60000);
  }

  async fetch(r) {
    const response = await this.relay.handle({
      method: r.method,
      path: new URL(r.url).pathname,
      signal: r.signal,
      key: r.headers.get('idempotency-key'),
      token: r.headers.get('x-auth-token'),
      device: r.headers.get('x-relay-device'),
      peer: r.headers.get('cf-connecting-ip') || 'unknown',
      read: max => read(r, max),
    });
    if (r.method === 'POST' && response.ok && await this.storage.getAlarm() == null)
      await this.storage.setAlarm(Date.now() + 60000);
    return response;
  }
}

export default {
  fetch(r, env) {
    if (!env.RELAY) return Response.json({ error: 'relay binding missing' }, { status: 500 });
    return env.RELAY.get(env.RELAY.idFromName('main')).fetch(r);
  },
};
