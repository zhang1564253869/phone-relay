import core from '../relay/core.cjs';

const { Relay, problem } = core;
const UPLOAD_TIMEOUT_MS = 30000;
const GC_ALARM_DELAY_MS = 60000;

class SqlStore {
  constructor(storage) {
    this.storage = storage;
    this.sql = storage.sql;
    this.sql.exec('CREATE TABLE IF NOT EXISTS relay_v2 (k TEXT PRIMARY KEY, v BLOB NOT NULL)');
  }

  get(key) {
    for (const row of this.sql.exec('SELECT v FROM relay_v2 WHERE k=?', key)) {
      return row.v;
    }
  }

  put(key, value) {
    const storedValue = typeof value === 'string'
      ? value
      : value.buffer.slice(value.byteOffset, value.byteOffset + value.byteLength);
    this.sql.exec('INSERT OR REPLACE INTO relay_v2 VALUES (?,?)', key, storedValue);
  }

  del(key) {
    this.sql.exec('DELETE FROM relay_v2 WHERE k=?', key);
  }

  tx(callback) {
    return this.storage.transactionSync(callback);
  }
}

async function read(request, maxBytes) {
  const signal = request.signal;
  const contentLength = Number(request.headers.get('content-length'));

  if (contentLength > maxBytes) {
    request.body?.cancel().catch(() => {});
    throw problem(413, 'body too large');
  }
  if (!request.body || signal.aborted) {
    throw problem(400, 'missing or aborted body');
  }

  const reader = request.body.getReader();
  let timedOut = false;
  const cancelRead = () => {
    reader.cancel().catch(() => {});
  };
  const timeoutId = setTimeout(() => {
    timedOut = true;
    cancelRead();
  }, UPLOAD_TIMEOUT_MS);

  signal.addEventListener('abort', cancelRead, { once: true });
  try {
    const bufferSize = Number.isSafeInteger(contentLength) && contentLength > 0
      ? Math.min(contentLength, maxBytes)
      : maxBytes;
    const buffer = new Uint8Array(bufferSize);
    let bytesRead = 0;

    for (;;) {
      const { done, value: chunk } = await reader.read();
      if (timedOut) {
        throw problem(408, 'upload timed out');
      }
      if (signal.aborted) {
        throw problem(400, 'request aborted');
      }
      if (done) {
        break;
      }
      if (chunk.length > buffer.length - bytesRead) {
        cancelRead();
        throw problem(413, 'body too large');
      }
      buffer.set(chunk, bytesRead);
      bytesRead += chunk.length;
    }

    if (contentLength > 0 && bytesRead !== contentLength) {
      throw problem(400, 'truncated body');
    }
    return buffer.subarray(0, bytesRead);
  } finally {
    clearTimeout(timeoutId);
    signal.removeEventListener('abort', cancelRead);
    reader.releaseLock();
  }
}

export class RelayDO {
  constructor(state, env) {
    this.storage = state.storage;
    this.relay = new Relay(
      new SqlStore(this.storage),
      env,
      (a, b) => crypto.subtle.timingSafeEqual(a, b),
    );
  }

  async alarm() {
    if (this.relay.gc()) {
      await this.storage.setAlarm(Date.now() + GC_ALARM_DELAY_MS);
    }
  }

  async fetch(request) {
    const response = await this.relay.handle({
      method: request.method,
      path: new URL(request.url).pathname,
      signal: request.signal,
      key: request.headers.get('idempotency-key'),
      token: request.headers.get('x-auth-token'),
      device: request.headers.get('x-relay-device'),
      peer: request.headers.get('cf-connecting-ip') || 'unknown',
      read: maxBytes => read(request, maxBytes),
    });

    if (request.method === 'POST' && response.ok && (await this.storage.getAlarm()) == null) {
      await this.storage.setAlarm(Date.now() + GC_ALARM_DELAY_MS);
    }
    return response;
  }
}

export default {
  fetch(request, env) {
    if (!env.RELAY) {
      return Response.json({ error: 'relay binding missing' }, { status: 500 });
    }
    return env.RELAY.get(env.RELAY.idFromName('main')).fetch(request);
  },
};