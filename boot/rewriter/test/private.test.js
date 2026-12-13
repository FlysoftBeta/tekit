'use strict';

const assert = require('node:assert/strict');
const { test } = require('node:test');

const {
  PASSTHROUGH_HOST,
  PRIVATE_PASSTHROUGH_PATH,
  PRIVATE_PATH_PREFIX,
  PRIVATE_STATUS_BODY,
  PRIVATE_STATUS_CONTENT_TYPE,
  PRIVATE_STATUS_PATH,
} = require('../private');
const {
  CERT_PEM,
  baseConfig,
  httpsRequest,
  makeTempDir,
  removeDir,
  startTestServers,
} = require('./helpers');

function recordingUpstream() {
  const calls = [];
  return {
    calls,
    forward(req, res, url) {
      req.resume();
      calls.push({ method: req.method, url: url.toString() });
      res.writeHead(418, { 'content-type': 'text/plain; charset=utf-8' });
      res.end('upstream');
    },
    close() {},
  };
}

async function startPrivate(t) {
  const dir = makeTempDir('tekit-rewriter-private-');
  t.after(() => removeDir(dir));
  const upstream = recordingUpstream();
  const started = await startTestServers(
    dir,
    baseConfig({ listen: { httpPort: null, httpsPort: null, privatePort: 0 } }),
    { certPem: CERT_PEM, createUpstream: () => upstream },
  );
  t.after(() => started.runtime.close());
  return { started, upstream };
}

test('the private path prefix and status path form the fixed contract', () => {
  assert.equal(PRIVATE_PATH_PREFIX, '/edeb7378-8a9a-4d61-9ab3-569b84d9d37b');
  assert.equal(PRIVATE_STATUS_PATH, `${PRIVATE_PATH_PREFIX}/status`);
  assert.equal(PRIVATE_STATUS_BODY, '{"network":"tekit","role":"boot","version":1}');
  assert.equal(PRIVATE_STATUS_CONTENT_TYPE, 'application/json;charset=utf-8');
});

test('the private listener answers GET the status document over TLS', async t => {
  const { started, upstream } = await startPrivate(t);

  assert.equal(started.runtime.httpServer, null);
  assert.equal(started.runtime.httpsServer, null);
  assert.ok(started.privatePort > 0);

  const response = await httpsRequest(started.privatePort, {
    requestPath: PRIVATE_STATUS_PATH,
    servername: 'api.changyan.com',
    host: 'api.changyan.com',
  });
  assert.equal(response.status, 200);
  assert.equal(response.headers['content-type'], PRIVATE_STATUS_CONTENT_TYPE);
  assert.equal(response.body.toString('utf8'), PRIVATE_STATUS_BODY);
  assert.equal(response.peer.subject.CN, 'localhost');
  assert.equal(upstream.calls.length, 0);
});

test('the status path rejects every method except GET', async t => {
  const { started, upstream } = await startPrivate(t);

  for (const method of ['POST', 'PUT', 'DELETE']) {
    const response = await httpsRequest(started.privatePort, {
      method,
      requestPath: PRIVATE_STATUS_PATH,
      servername: 'api.changyan.com',
      host: 'api.changyan.com',
      body: '{}',
    });
    assert.equal(response.status, 405, method);
    assert.equal(response.headers.allow, 'GET', method);
  }
  assert.equal(upstream.calls.length, 0);
});

test('every other private path answers 404 without upstream or mocks', async t => {
  const { started, upstream } = await startPrivate(t);

  const paths = [
    PRIVATE_PATH_PREFIX,
    `${PRIVATE_PATH_PREFIX}/other`,
    `${PRIVATE_PATH_PREFIX}/status/extra`,
    '/status',
    '/',
  ];
  for (const requestPath of paths) {
    for (const method of ['GET', 'POST']) {
      const response = await httpsRequest(started.privatePort, {
        method,
        requestPath,
        servername: 'api.changyan.com',
        host: 'api.changyan.com',
        body: method === 'POST' ? '{}' : null,
      });
      assert.equal(response.status, 404, `${method} ${requestPath}`);
      assert.equal(response.body.toString('utf8'), 'Not Found', `${method} ${requestPath}`);
    }
  }
  assert.equal(upstream.calls.length, 0);
});

test('the private passthrough relays one frame to the origin', async t => {
  const dir = makeTempDir('tekit-rewriter-passthrough-');
  t.after(() => removeDir(dir));
  const seen = [];
  const passthrough = {
    async forward(frame) {
      seen.push(frame);
      return {
        status: 201,
        headers: { 'content-type': 'application/json;charset=utf-8' },
        body: Buffer.from('{"origin":true}'),
      };
    },
    close() {},
  };
  const started = await startTestServers(
    dir,
    baseConfig({ listen: { httpPort: null, httpsPort: null, privatePort: 0 } }),
    { certPem: CERT_PEM, createUpstream: () => recordingUpstream(), createPassthrough: () => passthrough },
  );
  t.after(() => started.runtime.close());

  const frame = {
    method: 'POST',
    url: `https://${PASSTHROUGH_HOST}/mdm/dev/queryApplicationByConditionV7`,
    headers: [['S-Auth-Nonce', 'nonce'], ['Content-Type', 'application/x-www-form-urlencoded']],
    bodyBase64: Buffer.from('param=%7B%7D').toString('base64'),
  };
  const response = await httpsRequest(started.privatePort, {
    method: 'POST',
    requestPath: PRIVATE_PASSTHROUGH_PATH,
    servername: 'api.changyan.com',
    host: 'api.changyan.com',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify(frame),
  });

  assert.equal(response.status, 200);
  const decoded = JSON.parse(response.body.toString('utf8'));
  assert.equal(decoded.status, 201);
  assert.equal(Buffer.from(decoded.bodyBase64, 'base64').toString('utf8'), '{"origin":true}');
  assert.deepEqual(seen[0].headers, {
    'S-Auth-Nonce': 'nonce',
    'Content-Type': 'application/x-www-form-urlencoded',
  });
  assert.equal(seen[0].method, 'POST');
  assert.equal(seen[0].body.toString('utf8'), 'param=%7B%7D');
});

test('the private passthrough rejects a URL outside api.changyan.com', async t => {
  const dir = makeTempDir('tekit-rewriter-passthrough-bad-');
  t.after(() => removeDir(dir));
  let called = 0;
  const passthrough = {
    async forward() {
      called += 1;
      return { status: 200, headers: {}, body: Buffer.alloc(0) };
    },
    close() {},
  };
  const started = await startTestServers(
    dir,
    baseConfig({ listen: { httpPort: null, httpsPort: null, privatePort: 0 } }),
    { certPem: CERT_PEM, createUpstream: () => recordingUpstream(), createPassthrough: () => passthrough },
  );
  t.after(() => started.runtime.close());

  const response = await httpsRequest(started.privatePort, {
    method: 'POST',
    requestPath: PRIVATE_PASSTHROUGH_PATH,
    servername: 'api.changyan.com',
    host: 'api.changyan.com',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({
      method: 'POST',
      url: 'https://example.com/mdm/dev/queryApplicationByConditionV7',
      headers: [],
      bodyBase64: null,
    }),
  });

  assert.equal(response.status, 400);
  assert.equal(called, 0);
});

test('privatePort:null starts no private listener', async t => {
  const dir = makeTempDir('tekit-rewriter-private-off-');
  t.after(() => removeDir(dir));
  const started = await startTestServers(
    dir,
    baseConfig({ listen: { httpPort: 0, httpsPort: null, privatePort: null } }),
    { createUpstream: () => recordingUpstream() },
  );
  t.after(() => started.runtime.close());

  assert.equal(started.runtime.privateServer, null);
  assert.equal(started.privatePort, null);
  assert.ok(started.httpPort > 0);
});

test('the private listener requires the combined PEM', async t => {
  const missingDir = makeTempDir('tekit-rewriter-private-missing-');
  t.after(() => removeDir(missingDir));
  await assert.rejects(
    startTestServers(
      missingDir,
      baseConfig({ listen: { httpPort: null, httpsPort: null, privatePort: 0 } }),
      { createUpstream: () => recordingUpstream() },
    ),
    /cert: a certificate PEM is required/,
  );

  const badDir = makeTempDir('tekit-rewriter-private-bad-');
  t.after(() => removeDir(badDir));
  await assert.rejects(
    startTestServers(
      badDir,
      baseConfig({ listen: { httpPort: null, httpsPort: null, privatePort: 0 } }),
      { certPem: 'nope', createUpstream: () => recordingUpstream() },
    ),
    /cert: invalid PEM/,
  );
});
