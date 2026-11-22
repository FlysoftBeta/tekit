'use strict';

const assert = require('node:assert/strict');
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

before(async () => {
  dir = makeTempDir('tekit-network-server-');
  const started = await startTestServers(dir, baseConfig());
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

test('the MDM control routes answer the empty success body as JSON', async () => {
  for (const requestPath of [
    '/mdm/sendMessageV3',
    '/mdm/checkCodeV3',
    '/mdm/dev/insertViolationRecord',
    '/mdm/uploadViolationV4',
  ]) {
    const response = await httpRequest(httpPort, {
      method: 'POST',
      requestPath,
      host: 'api.changyan.com',
      body: '{}',
    });
    assert.equal(response.status, 200, requestPath);
    assert.equal(response.headers['content-type'], 'application/json; charset=utf-8', requestPath);
    assert.deepEqual(JSON.parse(response.body), MDM_OK, requestPath);
  }
});

test('the application query route answers 403 Forbidden', async () => {
  const response = await httpRequest(httpPort, {
    requestPath: '/mdm/dev/queryApplicationByConditionV7',
    host: 'api.changyan.com',
  });
  assert.equal(response.status, 403);
  assert.equal(response.headers['content-type'], 'text/plain; charset=utf-8');
  assert.equal(response.body.toString('utf8'), 'Forbidden');
});

test('the dcp upload route answers the bigdata success body', async () => {
  const response = await httpRequest(httpPort, {
    method: 'POST',
    requestPath: '/dcp-upload/upload',
    host: 'dcp.changyan.com',
    body: '{}',
  });
  assert.equal(response.status, 200);
  assert.equal(response.headers['content-type'], 'application/json; charset=utf-8');
  assert.deepEqual(JSON.parse(response.body), BIGDATA_OK);
});

test('route matching ignores host case and the query string', async () => {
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
