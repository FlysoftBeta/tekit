'use strict';

const assert = require('node:assert/strict');
const { test } = require('node:test');

const { createBufferedUpstream, createUpstream } = require('../upstream');
const { rewriteLoginWay } = require('../rewrites');
const {
  CERT_PEM,
  baseConfig,
  freePort,
  httpRequest,
  httpsRequest,
  makeTempDir,
  removeDir,
  startHttpOrigin,
  startHttpsOrigin,
  startTestServers,
} = require('./helpers');

test('unknown requests are forwarded to a local origin with method, headers and body', async () => {
  const dir = makeTempDir('tekit-rewriter-upstream-');
  const seen = [];
  const origin = await startHttpOrigin((req, res) => {
    const chunks = [];
    req.on('data', chunk => chunks.push(chunk));
    req.on('end', () => {
      seen.push({
        method: req.method,
        url: req.url,
        headers: req.headers,
        body: Buffer.concat(chunks).toString('utf8'),
      });
      res.writeHead(201, {
        'content-type': 'text/plain; charset=utf-8',
        'x-origin': 'yes',
      });
      res.end(`echo:${Buffer.concat(chunks).toString('utf8')}`);
    });
  });
  const started = await startTestServers(dir, baseConfig());

  try {
    const response = await httpRequest(started.httpPort, {
      method: 'POST',
      requestPath: '/forward/path?x=1',
      host: `127.0.0.1:${origin.port}`,
      headers: { 'x-test': 'abc', 'content-type': 'text/plain' },
      body: 'hello-origin',
    });

    assert.equal(response.status, 201);
    assert.equal(response.headers['x-origin'], 'yes');
    assert.equal(response.body.toString('utf8'), 'echo:hello-origin');

    assert.equal(seen.length, 1);
    assert.equal(seen[0].method, 'POST');
    assert.equal(seen[0].url, '/forward/path?x=1');
    assert.equal(seen[0].headers['x-test'], 'abc');
    assert.equal(seen[0].headers.host, `127.0.0.1:${origin.port}`);
    assert.equal(seen[0].body, 'hello-origin');
  } finally {
    await started.runtime.close();
    await origin.close();
    removeDir(dir);
  }
});

test('the origin response is streamed through to the client', async () => {
  const dir = makeTempDir('tekit-rewriter-stream-');
  const origin = await startHttpOrigin((req, res) => {
    req.resume();
    res.writeHead(200, { 'content-type': 'text/plain; charset=utf-8' });
    res.write('first-');
    setTimeout(() => res.end('second'), 20);
  });
  const started = await startTestServers(dir, baseConfig());

  try {
    const response = await httpRequest(started.httpPort, {
      requestPath: '/stream',
      host: `127.0.0.1:${origin.port}`,
    });
    assert.equal(response.status, 200);
    assert.equal(response.body.toString('utf8'), 'first-second');
  } finally {
    await started.runtime.close();
    await origin.close();
    removeDir(dir);
  }
});

test('a refused origin answers 502 Bad Gateway', async () => {
  const dir = makeTempDir('tekit-rewriter-refused-');
  const deadPort = await freePort();
  const started = await startTestServers(dir, baseConfig(), {
    createUpstream: () => createUpstream({ log: () => {} }),
  });

  try {
    const response = await httpRequest(started.httpPort, {
      requestPath: '/dead',
      host: `127.0.0.1:${deadPort}`,
    });
    assert.equal(response.status, 502);
    assert.equal(response.headers['content-type'], 'text/plain; charset=utf-8');
    assert.equal(response.body.toString('utf8'), 'Bad Gateway');
  } finally {
    await started.runtime.close();
    removeDir(dir);
  }
});

test('an origin that never answers hits the timeout and answers 502', async () => {
  const dir = makeTempDir('tekit-rewriter-timeout-');
  const origin = await startHttpOrigin((req, res) => {
    req.resume();
    // Deliberately never respond.
  });
  const started = await startTestServers(dir, baseConfig(), {
    createUpstream: () => createUpstream({ timeoutMs: 150, log: () => {} }),
  });

  try {
    const response = await httpRequest(started.httpPort, {
      requestPath: '/hang',
      host: `127.0.0.1:${origin.port}`,
    });
    assert.equal(response.status, 502);
    assert.equal(response.body.toString('utf8'), 'Bad Gateway');
  } finally {
    await started.runtime.close();
    await origin.close();
    removeDir(dir);
  }
});

test('the https listener forwards unknown requests over verified https', async () => {
  const dir = makeTempDir('tekit-rewriter-upstream-tls-');
  const origin = await startHttpsOrigin((req, res) => {
    req.resume();
    res.writeHead(200, { 'content-type': 'text/plain; charset=utf-8' });
    res.end('secure-origin');
  });
  const started = await startTestServers(dir, baseConfig({ listen: { httpPort: null, httpsPort: 0 } }), {
    certPem: CERT_PEM,
    createUpstream: () => createUpstream({ ca: CERT_PEM, log: () => {} }),
  });

  try {
    const response = await httpsRequest(started.httpsPort, {
      requestPath: '/secure',
      servername: 'localhost',
      host: `localhost:${origin.port}`,
    });
    assert.equal(response.status, 200);
    assert.equal(response.body.toString('utf8'), 'secure-origin');
  } finally {
    await started.runtime.close();
    await origin.close();
    removeDir(dir);
  }
});

test('the default upstream buffers a rewrite answer and replaces its body and length', async () => {
  const origin = await startHttpOrigin((req, res) => {
    req.resume();
    const body = Buffer.from('{"data":{},"status":"200"}', 'utf8');
    res.writeHead(200, {
      'content-type': 'application/json',
      'content-length': String(body.length),
      'x-origin': 'yes',
    });
    res.end(body);
  });
  const upstream = createUpstream({ log: () => {} });
  const proxy = await startHttpOrigin((req, res) => {
    upstream.forward(
      req,
      res,
      new URL(`http://127.0.0.1:${origin.port}${req.url}`),
      { rewrite: rewriteLoginWay },
    );
  });

  try {
    const response = await httpRequest(proxy.port, {
      method: 'POST',
      requestPath: '/mdm/loginWayV3',
      host: 'api.changyan.com',
      body: '{}',
    });
    assert.equal(response.status, 200);
    assert.equal(response.headers['x-origin'], 'yes');
    if (response.headers['content-length'] !== undefined) {
      assert.equal(Number(response.headers['content-length']), response.body.length);
    }
    assert.equal(JSON.parse(response.body).data.isMessageLogin, 1);
  } finally {
    upstream.close();
    await proxy.close();
    await origin.close();
  }
});

test('the buffered passthrough forwards one frame over verified https', async () => {
  const seen = [];
  const origin = await startHttpsOrigin((req, res) => {
    const chunks = [];
    req.on('data', chunk => chunks.push(chunk));
    req.on('end', () => {
      seen.push({ method: req.method, url: req.url, body: Buffer.concat(chunks).toString('utf8') });
      res.writeHead(201, { 'content-type': 'application/json;charset=utf-8' });
      res.end('{"origin":true}');
    });
  });
  const passthrough = createBufferedUpstream({ ca: CERT_PEM, log: () => {} });

  try {
    const response = await passthrough.forward({
      method: 'POST',
      url: `https://localhost:${origin.port}/mdm/dev/queryApplicationByConditionV7?x=1`,
      headers: { 'content-type': 'application/x-www-form-urlencoded', 'x-test': 'yes' },
      body: Buffer.from('param=%7B%7D'),
    });

    assert.equal(response.status, 201);
    assert.equal(response.headers['content-type'], 'application/json;charset=utf-8');
    assert.equal(response.body.toString('utf8'), '{"origin":true}');
    assert.equal(seen.length, 1);
    assert.equal(seen[0].method, 'POST');
    assert.equal(seen[0].url, '/mdm/dev/queryApplicationByConditionV7?x=1');
    assert.equal(seen[0].body, 'param=%7B%7D');
  } finally {
    await origin.close();
  }
});
