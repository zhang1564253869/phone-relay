'use strict';

const http = require('node:http');
const { timingSafeEqual } = require('node:crypto');
const { Readable } = require('node:stream');
const { pipeline } = require('node:stream/promises');
const { Relay, MemoryStore, problem } = require('./core.cjs');

const relay = new Relay(new MemoryStore(), process.env, timingSafeEqual);
if (!relay.keys) {
  throw new Error('both relay roles need a token');
}

setInterval(() => relay.gc(), 60000).unref();

const host = process.env.HOST || '127.0.0.1';
const port = Number(process.env.PORT || 8787);

function read(req, limit, signal) {
  return new Promise((resolve, reject) => {
    if (signal.aborted || req.destroyed) {
      return reject(problem(400, 'request aborted'));
    }

    const contentLength = Number(req.headers['content-length']);
    if (contentLength > limit) {
      return reject(problem(413, 'body too large'));
    }

    const buffer = Buffer.alloc(Math.min(limit, contentLength || limit));
    let bytesRead = 0;

    function cleanup() {
      clearTimeout(timer);
      req.off('data', onData);
      req.off('end', onEnd);
      signal.removeEventListener('abort', onAbort);
    }

    function fail(status, message) {
      req.pause();
      cleanup();
      reject(problem(status, message));
    }

    function onAbort() {
      fail(400, 'request aborted');
    }

    function onData(chunk) {
      if (chunk.length > buffer.length - bytesRead) {
        return fail(413, 'body too large');
      }

      chunk.copy(buffer, bytesRead);
      bytesRead += chunk.length;
    }

    function onEnd() {
      cleanup();
      if (!req.complete) {
        reject(problem(400, 'request aborted'));
      } else {
        resolve(buffer.subarray(0, bytesRead));
      }
    }

    const timer = setTimeout(() => fail(408, 'upload timed out'), 30000);
    signal.addEventListener('abort', onAbort, { once: true });
    req.on('end', onEnd);
    req.on('data', onData);
  });
}

const server = http.createServer(async (req, res) => {
  const controller = new AbortController();
  const abort = () => controller.abort();
  res.once('close', abort);
  req.once('aborted', abort);
  req.on('error', abort);

  if (req.aborted || res.destroyed || res.closed) {
    abort();
  }

  try {
    let path;
    try {
      const target = req.url.startsWith('/') ? 'http://localhost' + req.url : req.url;
      path = new URL(target).pathname;
    } catch {
      throw problem(400, 'invalid request url');
    }

    const reply = await relay.handle({
      path,
      method: req.method,
      signal: controller.signal,
      token: req.headers['x-auth-token'],
      key: req.headers['idempotency-key'],
      device: req.headers['x-relay-device'],
      peer: req.socket.remoteAddress || 'local',
      read: limit => read(req, limit, controller.signal),
    });

    if (res.destroyed || res.writableEnded) {
      await reply.body?.cancel();
      return;
    }

    const headers = Object.fromEntries(reply.headers);
    if (!req.complete || (req.method === 'POST' && !req.readableEnded)) {
      headers.connection = 'close';
    }

    res.writeHead(reply.status, headers);
    if (reply.body) {
      await pipeline(Readable.fromWeb(reply.body), res);
    } else {
      res.end();
    }
  } catch (error) {
    if (res.headersSent || res.destroyed) {
      res.destroy();
    } else {
      res.writeHead(error.status || 500, {
        'content-type': 'application/json',
        connection: 'close',
      });
      res.end(JSON.stringify({ error: error.status ? error.message : 'internal error' }));
    }
  } finally {
    res.off('close', abort);
  }
});

server.listen(port, host, () => console.log('phone relay listening', host, port));