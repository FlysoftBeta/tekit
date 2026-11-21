'use strict';

const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const { after, before, test } = require('node:test');
const {
  makeTempDir,
  baseConfig,
  startTestServers,
  httpRequest,
  removeDir,
} = require('./helpers');

const MDM_OK = { message: '', class: 'com.iflytek.edu.mdm.model.ResultModel', status: '200' };
const BIGDATA_OK = { code: 200, message: '', data: '' };

let dir;
let runtime;
let httpPort;
let apkBytes;
let apkMd5;

before(async () => {
  dir = makeTempDir('tekit-network-server-');
  apkBytes = Buffer.concat([Buffer.from('PK\u0003\u0004'), crypto.randomBytes(4096)]);
  apkMd5 = crypto.createHash('md5').update(apkBytes).digest('hex');
  fs.writeFileSync(path.join(dir, 'tekit.apk'), apkBytes);

  const started = await startTestServers(dir, baseConfig({
    apk: { host: 'api.changyan.com', pathPrefix: '/tekit/apk/', file: 'tekit.apk' },
    routes: [
      { host: 'api.changyan.com', path: '/mdm/sendMessageV3', mock: MDM_OK },
      { host: 'api.changyan.com', path: '/mdm/checkCodeV3', mock: 'accepted' },
      { host: 'api.changyan.com', path: '/mdm/dev/queryApplicationByConditionV7', reject: true },
      { host: 'api.changyan.com', path: '/mdm/*', mock: { fallback: true } },
      { host: 'dcp.changyan.com', path: '/dcp-upload/upload', mock: BIGDATA_OK },
      { host: 'api.changyan.com', path: '/tekit/*', mock: { other: true } },
    ],
  }));
  runtime = started.runtime;
  httpPort = started.httpPort;
});

after(async () => {
  await runtime.close();
  removeDir(dir);
});

test('http listener binds an ephemeral port from config', () => {
  assert.ok(httpPort > 0);
  assert.equal(runtime.httpsServer, null);
});

test('mock routes answer with JSON or text bodies', async () => {
  const jsonResponse = await httpRequest(httpPort, {
    method: 'POST',
    requestPath: '/mdm/sendMessageV3',
    host: 'api.changyan.com',
    body: '{}',
  });
  assert.equal(jsonResponse.status, 200);
  assert.equal(jsonResponse.headers['content-type'], 'application/json; charset=utf-8');
  assert.deepEqual(JSON.parse(jsonResponse.body), MDM_OK);

  const textResponse = await httpRequest(httpPort, {
    requestPath: '/mdm/checkCodeV3',
    host: 'api.changyan.com',
  });
  assert.equal(textResponse.status, 200);
  assert.equal(textResponse.headers['content-type'], 'text/plain; charset=utf-8');
  assert.equal(textResponse.body.toString('utf8'), 'accepted');
});

test('reject routes answer 403 and unmatched routes fall through to the wildcard', async () => {
  const rejected = await httpRequest(httpPort, {
    requestPath: '/mdm/dev/queryApplicationByConditionV7',
    host: 'api.changyan.com',
  });
  assert.equal(rejected.status, 403);
  assert.equal(rejected.headers['content-type'], 'text/plain; charset=utf-8');
  assert.equal(rejected.body.toString('utf8'), 'Forbidden');

  const fallback = await httpRequest(httpPort, {
    requestPath: '/mdm/dev/nowhere',
    host: 'api.changyan.com',
  });
  assert.equal(fallback.status, 200);
  assert.deepEqual(JSON.parse(fallback.body), { fallback: true });

  const other = await httpRequest(httpPort, {
    requestPath: '/dcp-upload/upload',
    host: 'dcp.changyan.com',
  });
  assert.equal(other.status, 200);
  assert.deepEqual(JSON.parse(other.body), BIGDATA_OK);
});

test('route matching ignores host case and the query string, first match wins', async () => {
  const upperHost = await httpRequest(httpPort, {
    requestPath: '/mdm/sendMessageV3',
    host: 'API.CHANGYAN.COM',
  });
  assert.equal(upperHost.status, 200);
  assert.deepEqual(JSON.parse(upperHost.body), MDM_OK);

  const withQuery = await httpRequest(httpPort, {
    requestPath: '/mdm/sendMessageV3?serial=abc&v=1',
    host: 'api.changyan.com',
  });
  assert.equal(withQuery.status, 200);
  assert.deepEqual(JSON.parse(withQuery.body), MDM_OK);
});

test('apk route streams the configured file with package content headers', async () => {
  const response = await httpRequest(httpPort, {
    requestPath: `/tekit/apk/${apkMd5}.apk`,
    host: 'api.changyan.com',
  });
  assert.equal(response.status, 200);
  assert.equal(response.headers['content-type'], 'application/vnd.android.package-archive');
  assert.equal(response.headers['content-length'], String(apkBytes.length));
  assert.deepEqual(response.body, apkBytes);
});

test('apk route answers 404 for malformed apk names', async () => {
  const malformed = [
    '/tekit/apk/tekit.apk',
    `/tekit/apk/${apkMd5.slice(1)}.apk`,
    '/tekit/apk/zzzz.apk',
    '/tekit/apk/',
    `/tekit/apk/${apkMd5}.apk/extra`,
  ];
  for (const requestPath of malformed) {
    const response = await httpRequest(httpPort, { requestPath, host: 'api.changyan.com' });
    assert.equal(response.status, 404, requestPath);
  }
});

test('apk handling only applies under its path prefix', async () => {
  const response = await httpRequest(httpPort, {
    requestPath: '/tekit/other',
    host: 'api.changyan.com',
  });
  assert.equal(response.status, 200);
  assert.deepEqual(JSON.parse(response.body), { other: true });
});

test('apk route answers 404 when the file is missing and keeps serving', async t => {
  const missingDir = makeTempDir('tekit-network-missing-apk-');
  let missingRuntime;
  t.after(async () => {
    if (missingRuntime) {
      await missingRuntime.close();
    }
    removeDir(missingDir);
  });

  const started = await startTestServers(missingDir, baseConfig({
    apk: { host: 'api.changyan.com', pathPrefix: '/tekit/apk/', file: 'missing.apk' },
    routes: [
      { host: 'api.changyan.com', path: '/mdm/sendMessageV3', mock: MDM_OK },
    ],
  }));
  missingRuntime = started.runtime;

  const missing = await httpRequest(started.httpPort, {
    requestPath: `/tekit/apk/${'a'.repeat(32)}.apk`,
    host: 'api.changyan.com',
  });
  assert.equal(missing.status, 404);

  const stillServing = await httpRequest(started.httpPort, {
    requestPath: '/mdm/sendMessageV3',
    host: 'api.changyan.com',
  });
  assert.equal(stillServing.status, 200);
  assert.deepEqual(JSON.parse(stillServing.body), MDM_OK);
});
