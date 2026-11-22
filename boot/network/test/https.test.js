'use strict';

const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const { once } = require('node:events');
const fs = require('node:fs');
const http2 = require('node:http2');
const https = require('node:https');
const path = require('node:path');
const { test } = require('node:test');
const { loadConfig } = require('../src/config');
const { startServers } = require('../src/server');
const { makeTempDir, writeConfigFile, baseConfig, removeDir } = require('./helpers');

const MDM_OK = { message: '', class: 'com.iflytek.edu.mdm.model.ResultModel', status: '200' };

function findOpenssl() {
  const candidates = ['openssl'];
  if (process.platform === 'win32') {
    const programFiles = process.env.ProgramFiles ?? 'C:\\Program Files';
    candidates.push(path.join(programFiles, 'Git', 'usr', 'bin', 'openssl.exe'));
  }
  for (const command of candidates) {
    try {
      execFileSync(command, ['version'], { stdio: 'ignore' });
      return command;
    } catch {
      // Try the next candidate.
    }
  }
  return null;
}

const openssl = findOpenssl();

// The build-generated cert.data.js is not part of the checkout, so tests hand
// their own PEM to startServers exactly like src/index.js does.
function makeTlsPem(dir) {
  const keyFile = path.join(dir, 'key.pem');
  const certFile = path.join(dir, 'cert.pem');
  execFileSync(openssl, [
    'req', '-x509', '-newkey', 'rsa:2048', '-nodes',
    '-keyout', keyFile, '-out', certFile, '-days', '1',
    '-subj', '/CN=api.changyan.com',
    '-addext', 'subjectAltName=DNS:api.changyan.com',
  ], { stdio: 'ignore' });
  return Buffer.concat([
    fs.readFileSync(keyFile),
    fs.readFileSync(certFile),
  ]).toString('utf8');
}

function httpsRequest(port, options = {}) {
  const {
    method = 'GET',
    requestPath = '/',
    servername = 'api.changyan.com',
    host = 'api.changyan.com',
  } = options;
  return new Promise((resolve, reject) => {
    const request = https.request({
      host: '127.0.0.1',
      port,
      method,
      path: requestPath,
      servername,
      rejectUnauthorized: false,
      headers: { host },
      agent: false,
    }, response => {
      const chunks = [];
      response.on('data', chunk => chunks.push(chunk));
      response.on('end', () => resolve({
        status: response.statusCode,
        headers: response.headers,
        body: Buffer.concat(chunks),
      }));
    });
    request.on('error', reject);
    request.end();
  });
}

test('https listener serves HTTP/1.1 and HTTP/2 through SNI with the built-in cert', {
  skip: openssl ? false : 'openssl not available to generate a test certificate',
}, async t => {
  const dir = makeTempDir('tekit-network-tls-');
  let runtime;
  t.after(async () => {
    if (runtime) {
      await runtime.close();
    }
    removeDir(dir);
  });
  const certPem = makeTlsPem(dir);

  const config = loadConfig(writeConfigFile(dir, baseConfig({ httpPort: null, httpsPort: 0 })));
  runtime = await startServers(config, { certPem });
  const port = runtime.httpsServer.address().port;
  assert.equal(runtime.httpServer, null);

  // allowHTTP1 path: TLS 1.3 client with an SNI name that only the single
  // built-in PEM can serve.
  const http1 = await httpsRequest(port, { requestPath: '/mdm/sendMessageV3' });
  assert.equal(http1.status, 200);
  assert.equal(http1.headers['content-type'], 'application/json; charset=utf-8');
  assert.deepEqual(JSON.parse(http1.body), MDM_OK);

  const rejected = await httpsRequest(port, {
    requestPath: '/mdm/dev/queryApplicationByConditionV7',
  });
  assert.equal(rejected.status, 403);
  assert.equal(rejected.body.toString('utf8'), 'Forbidden');

  // HTTP/2 path: the same listener negotiates h2 via ALPN.
  const session = http2.connect(`https://localhost:${port}`, { rejectUnauthorized: false });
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
  const config = loadConfig(writeConfigFile(dir, baseConfig({ httpPort: null, httpsPort: 0 })));
  await assert.rejects(startServers(config), /cert: a certificate PEM is required/);
});

test('startServers fails clearly for an invalid certificate PEM', async t => {
  const dir = makeTempDir('tekit-network-badcert-');
  t.after(() => removeDir(dir));
  const config = loadConfig(writeConfigFile(dir, baseConfig({ httpPort: null, httpsPort: 0 })));
  await assert.rejects(
    startServers(config, { certPem: 'not a certificate' }),
    /cert: invalid PEM/,
  );
});
