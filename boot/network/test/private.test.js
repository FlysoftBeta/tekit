'use strict';

const assert = require('node:assert/strict');
const http = require('node:http');
const { test } = require('node:test');
const {
  httpsRequest,
  makeTempDir,
  makeTlsPem,
  openssl,
  removeDir,
  startTestServers,
  tlsSkipReason,
} = require('./helpers');
const { connectWebSocket } = require('./ws-client');
const { OPCODE } = require('../src/websocket');
const { PASSTHROUGH_PATH, STATUS_BODY, STATUS_PATH } = require('../src/private');
const { createUpstream } = require('../src/upstream');

function base64(value) {
  return Buffer.from(value, 'utf8').toString('base64');
}

function decodeBase64(value) {
  return Buffer.from(value, 'base64').toString('utf8');
}

/** Local origin server: echoes requests, delays /slow so ordering is observable. */
async function startOrigin(t) {
  const requests = [];
  const respond = (res, requestUrl) => {
    res.writeHead(201, { 'x-origin': 'tekit', 'content-type': 'text/plain; charset=utf-8' });
    res.end(`origin:${requestUrl}`);
  };
  const server = http.createServer((req, res) => {
    const chunks = [];
    req.on('data', chunk => chunks.push(chunk));
    req.on('end', () => {
      requests.push({
        method: req.method,
        url: req.url,
        headers: req.headers,
        body: Buffer.concat(chunks).toString('utf8'),
      });
      if (req.url.startsWith('/slow')) {
        setTimeout(() => respond(res, req.url), 150);
        return;
      }
      respond(res, req.url);
    });
  });
  t.after(() => new Promise(resolve => server.close(resolve)));
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', resolve);
  });
  return { port: server.address().port, requests };
}

function headerValue(pairs, name) {
  const found = pairs.find(([key]) => String(key).toLowerCase() === name);
  return found === undefined ? null : found[1];
}

async function startPrivateNetwork(dir, certPem, options = {}) {
  return startTestServers(dir, {
    listen: { httpPort: null, httpsPort: null, privatePort: 0 },
  }, { certPem, ...options });
}

test('the private listener exposes status and rejects everything else', {
  skip: openssl ? false : tlsSkipReason,
}, async t => {
  const dir = makeTempDir('tekit-network-private-');
  t.after(() => removeDir(dir));
  const started = await startPrivateNetwork(dir, makeTlsPem(dir));
  t.after(() => started.runtime.close());
  assert.ok(started.privatePort > 0);
  assert.equal(started.runtime.httpServer, null);
  assert.equal(started.runtime.httpsServer, null);

  const status = await httpsRequest(started.privatePort, {
    requestPath: STATUS_PATH,
  });
  assert.equal(status.status, 200);
  assert.equal(status.headers['content-type'], 'application/json;charset=utf-8');
  assert.deepEqual(JSON.parse(status.body), JSON.parse(STATUS_BODY));
  assert.deepEqual(JSON.parse(status.body), { network: 'tekit', role: 'boot', version: 1 });

  const wrongMethod = await httpsRequest(started.privatePort, {
    method: 'POST',
    requestPath: STATUS_PATH,
  });
  assert.equal(wrongMethod.status, 405);

  const notWebSocket = await httpsRequest(started.privatePort, {
    requestPath: PASSTHROUGH_PATH,
  });
  assert.equal(notWebSocket.status, 426);

  const unknown = await httpsRequest(started.privatePort, {
    requestPath: '/unknown',
  });
  assert.equal(unknown.status, 404);
});

test('the private WebSocket relays requests to the origin and keeps ids', {
  skip: openssl ? false : tlsSkipReason,
}, async t => {
  const dir = makeTempDir('tekit-network-private-ws-');
  t.after(() => removeDir(dir));
  const certPem = makeTlsPem(dir);
  const origin = await startOrigin(t);
  const started = await startPrivateNetwork(dir, certPem, {
    createUpstreamImpl: () => createUpstream({ relayHosts: new Set(['127.0.0.1']) }),
  });
  t.after(() => started.runtime.close());
  const connection = await connectWebSocket({
    port: started.privatePort,
    path: PASSTHROUGH_PATH,
  });
  t.after(() => connection.close());

  connection.send({
    id: 1,
    method: 'POST',
    url: `http://127.0.0.1:${origin.port}/echo?x=1`,
    headers: [['content-type', 'text/plain'], ['x-client', 'a']],
    bodyBase64: base64('hello'),
  });
  const first = JSON.parse(await connection.nextText());
  assert.equal(first.id, 1);
  assert.equal(first.status, 201);
  assert.equal(headerValue(first.headers, 'x-origin'), 'tekit');
  assert.equal(decodeBase64(first.bodyBase64), 'origin:/echo?x=1');

  assert.equal(origin.requests.length, 1);
  assert.equal(origin.requests[0].method, 'POST');
  assert.equal(origin.requests[0].url, '/echo?x=1');
  assert.equal(origin.requests[0].headers['x-client'], 'a');
  assert.equal(origin.requests[0].body, 'hello');

  // Frames are handled concurrently: the fast request answers before the slow one.
  connection.send({
    id: 2,
    method: 'GET',
    url: `http://127.0.0.1:${origin.port}/slow`,
    headers: [],
    bodyBase64: null,
  });
  connection.send({
    id: 3,
    method: 'GET',
    url: `http://127.0.0.1:${origin.port}/fast`,
    headers: [],
    bodyBase64: null,
  });
  const second = JSON.parse(await connection.nextText());
  const third = JSON.parse(await connection.nextText());
  assert.deepEqual([second.id, third.id], [3, 2]);
  assert.equal(decodeBase64(second.bodyBase64), 'origin:/fast');
  assert.equal(decodeBase64(third.bodyBase64), 'origin:/slow');

  // Ping is answered with a pong carrying the same payload.
  connection.sendFrame(OPCODE.PING, 'hi');
  const pong = await connection.nextControl(OPCODE.PONG);
  assert.equal(pong.payload.toString('utf8'), 'hi');

  // A failing origin is reported with the same id instead of closing the socket.
  connection.send({
    id: 4,
    method: 'GET',
    url: 'http://127.0.0.1:1/refused',
    headers: [],
    bodyBase64: null,
  });
  const failure = JSON.parse(await connection.nextText());
  assert.equal(failure.id, 4);
  assert.equal(failure.status, 502);
  assert.match(decodeBase64(failure.bodyBase64), /Bad Gateway/);
});

test('the private WebSocket closes with 1008 on malformed frames', {
  skip: openssl ? false : tlsSkipReason,
}, async t => {
  const dir = makeTempDir('tekit-network-private-bad-');
  t.after(() => removeDir(dir));
  const certPem = makeTlsPem(dir);
  const started = await startPrivateNetwork(dir, certPem);
  t.after(() => started.runtime.close());

  const connection = await connectWebSocket({ port: started.privatePort, path: PASSTHROUGH_PATH });
  t.after(() => connection.close());
  connection.sendFrame(OPCODE.TEXT, 'this is not json');
  const close = await connection.nextControl(OPCODE.CLOSE);
  assert.equal(close.payload.length >= 2, true);
  assert.equal(close.payload.readUInt16BE(0), 1008);
});
