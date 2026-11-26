'use strict';

const assert = require('node:assert/strict');
const { once } = require('node:events');
const http2 = require('node:http2');
const { test } = require('node:test');
const {
  baseConfig,
  httpsRequest,
  makeTempDir,
  makeTlsPem,
  openssl,
  removeDir,
  startTestServers,
  tlsSkipReason,
} = require('./helpers');

const MDM_OK = { message: '', class: 'com.iflytek.edu.mdm.model.ResultModel', status: '200' };

test('the https listener serves HTTP/1.1 and HTTP/2 through SNI with the built-in cert', {
  skip: openssl ? false : tlsSkipReason,
}, async t => {
  const dir = makeTempDir('tekit-network-tls-');
  t.after(() => removeDir(dir));
  const certPem = makeTlsPem(dir);

  const started = await startTestServers(
    dir,
    baseConfig({ httpPort: null, httpsPort: 0 }),
    { certPem },
  );
  t.after(() => started.runtime.close());
  assert.equal(started.runtime.httpServer, null);
  assert.equal(started.runtime.privateServer, null);

  // allowHTTP1 path: TLS 1.3 client with an SNI name that only the single
  // built-in PEM can serve.
  const http1 = await httpsRequest(started.httpsPort, { requestPath: '/mdm/sendMessageV3' });
  assert.equal(http1.status, 200);
  assert.equal(http1.headers['content-type'], 'application/json; charset=utf-8');
  assert.deepEqual(JSON.parse(http1.body), MDM_OK);

  const mocked = await httpsRequest(started.httpsPort, { requestPath: '/mdm/getDevStrategyListV4' });
  assert.equal(mocked.status, 200);
  assert.equal(mocked.headers['content-type'], 'application/json;charset=utf-8');

  const rejected = await httpsRequest(started.httpsPort, {
    requestPath: '/mdm/dev/queryApplicationByConditionV7',
  });
  assert.equal(rejected.status, 403);
  assert.equal(rejected.body.toString('utf8'), 'Forbidden');

  // HTTP/2 path: the same listener negotiates h2 via ALPN.
  const session = http2.connect(`https://localhost:${started.httpsPort}`, { rejectUnauthorized: false });
  try {
    await once(session, 'connect');
    const stream = session.request({
      ':method': 'GET',
      ':path': '/mdm/sendMessageV3',
      ':authority': 'api.changyan.com',
    });
    const [headers] = await once(stream, 'response');
    assert.equal(headers[':status'], 200);
    const chunks = [];
    for await (const chunk of stream) {
      chunks.push(chunk);
    }
    assert.deepEqual(JSON.parse(Buffer.concat(chunks)), MDM_OK);
  } finally {
    session.close();
  }
});

test('startServers refuses https without a certificate PEM', async t => {
  const dir = makeTempDir('tekit-network-tls-');
  t.after(() => removeDir(dir));
  await assert.rejects(
    startTestServers(dir, baseConfig({ httpPort: null, httpsPort: 0 })),
    /cert: a certificate PEM is required/,
  );
});

test('startServers refuses the private listener without a certificate PEM', async t => {
  const dir = makeTempDir('tekit-network-tls-');
  t.after(() => removeDir(dir));
  await assert.rejects(
    startTestServers(dir, baseConfig({ httpPort: null, httpsPort: null, privatePort: 0 })),
    /cert: a certificate PEM is required/,
  );
});

test('startServers fails clearly for an invalid certificate PEM', async t => {
  const dir = makeTempDir('tekit-network-badcert-');
  t.after(() => removeDir(dir));
  await assert.rejects(
    startTestServers(dir, baseConfig({ httpPort: null, httpsPort: 0 }), { certPem: 'not a certificate' }),
    /cert: invalid PEM/,
  );
  await assert.rejects(
    startTestServers(dir, baseConfig({ httpPort: null, httpsPort: null, privatePort: 0 }), {
      certPem: 'not a certificate',
    }),
    /cert: invalid PEM/,
  );
});
