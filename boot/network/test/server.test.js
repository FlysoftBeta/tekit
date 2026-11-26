'use strict';

const assert = require('node:assert/strict');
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

const JSON_CONTENT_TYPE = 'application/json;charset=utf-8';
const LEGACY_JSON_CONTENT_TYPE = 'application/json; charset=utf-8';
const MDM_OK = { message: '', class: 'com.iflytek.edu.mdm.model.ResultModel', status: '200' };
const BIGDATA_OK = { code: 200, message: '', data: '' };

const MOCK_ENDPOINTS = [
  ['/mdm/teaManage/getTeaManageData', 'teamanage.json'],
  ['/mdm/getUserStrategyListV4', 'user.json'],
  ['/mdm/getDevStrategyListV4', 'dev.json'],
  ['/mdm/site/getLatestWOBSiteListV6', 'wob.json'],
  ['/mdm/site/getAppSiteV1', 'appsite.json'],
];

/** Upstream double: passthrough records the call and answers 418; relay is unused. */
function recordingUpstream() {
  const calls = [];
  return {
    calls,
    relay: async () => {
      throw new Error('relay is not expected on the mock listeners');
    },
    passthrough(req, res, url) {
      calls.push({ method: req.method, url: url.toString() });
      res.writeHead(418, { 'content-type': 'text/plain; charset=utf-8' });
      res.end('upstream');
    },
    close() {},
  };
}

function v7Files(dir) {
  const directory = path.join(dir, 'data', 'network', 'v7');
  if (!fs.existsSync(directory)) {
    return [];
  }
  return fs.readdirSync(directory).filter(name => name.endsWith('.form'));
}

let dir;
let runtime;
let httpPort;

before(async () => {
  dir = makeTempDir('tekit-network-server-');
  const started = await startTestServers(dir, baseConfig(), {
    createUpstreamImpl: recordingUpstream,
  });
  runtime = started.runtime;
  httpPort = started.httpPort;
});

after(async () => {
  await runtime.close();
  removeDir(dir);
});

test('http listener binds an ephemeral port and no TLS listeners are started', () => {
  assert.ok(httpPort > 0);
  assert.equal(runtime.httpsServer, null);
  assert.equal(runtime.privateServer, null);
});

test('the legacy MDM control routes answer the empty success body as JSON', async () => {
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
    assert.equal(response.headers['content-type'], LEGACY_JSON_CONTENT_TYPE, requestPath);
    assert.deepEqual(JSON.parse(response.body), MDM_OK, requestPath);
  }
});

test('the five strategy/site mocks answer 200 with the repository mock JSON', async () => {
  for (const [requestPath, file] of MOCK_ENDPOINTS) {
    const expected = JSON.parse(fs.readFileSync(path.join(__dirname, '..', '..', '..', 'mock', file), 'utf8'));
    const response = await httpRequest(httpPort, {
      method: 'POST',
      requestPath,
      host: 'api.changyan.com',
      body: '{}',
    });
    assert.equal(response.status, 200, requestPath);
    assert.equal(response.headers['content-type'], JSON_CONTENT_TYPE, requestPath);
    assert.deepEqual(JSON.parse(response.body), expected, requestPath);
  }
});

test('the application query route answers 403 and records the original form body', async () => {
  const body = 'condition=abc&currentPage=2&pageSize=50';
  const response = await httpRequest(httpPort, {
    method: 'POST',
    requestPath: '/mdm/dev/queryApplicationByConditionV7',
    host: 'api.changyan.com',
    headers: { 'content-type': 'application/x-www-form-urlencoded' },
    body,
  });
  assert.equal(response.status, 403);
  assert.equal(response.headers['content-type'], 'text/plain; charset=utf-8');
  assert.equal(response.body.toString('utf8'), 'Forbidden');

  const files = v7Files(dir);
  assert.equal(files.length, 1);
  assert.match(files[0], /^\d+-[0-9a-f]+\.form$/);
  assert.equal(fs.readFileSync(path.join(dir, 'data', 'network', 'v7', files[0]), 'utf8'), body);
});

test('the dcp upload route answers the bigdata success body', async () => {
  const response = await httpRequest(httpPort, {
    method: 'POST',
    requestPath: '/dcp-upload/upload',
    host: 'dcp.changyan.com',
    body: '{}',
  });
  assert.equal(response.status, 200);
  assert.equal(response.headers['content-type'], LEGACY_JSON_CONTENT_TYPE);
  assert.deepEqual(JSON.parse(response.body), BIGDATA_OK);
});

test('mock matching ignores host case and the query string', async () => {
  const upperHost = await httpRequest(httpPort, {
    requestPath: '/mdm/sendMessageV3',
    host: 'API.CHANGYAN.COM',
  });
  assert.equal(upperHost.status, 200);
  assert.deepEqual(JSON.parse(upperHost.body), MDM_OK);

  const withQuery = await httpRequest(httpPort, {
    requestPath: '/mdm/getUserStrategyListV4?serial=abc&v=1',
    host: 'api.changyan.com',
  });
  assert.equal(withQuery.status, 200);
  assert.equal(withQuery.headers['content-type'], JSON_CONTENT_TYPE);
});

test('a disabled mock and every unmatched route go upstream', async () => {
  const localDir = makeTempDir('tekit-network-toggles-');
  const localUpstream = recordingUpstream();
  const started = await startTestServers(
    localDir,
    { ...baseConfig(), mocks: { userStrategy: false } },
    { createUpstreamImpl: () => localUpstream },
  );
  try {
    const disabled = await httpRequest(started.httpPort, {
      method: 'POST',
      requestPath: '/mdm/getUserStrategyListV4',
      host: 'api.changyan.com',
      body: '{}',
    });
    assert.equal(disabled.status, 418);
    assert.equal(disabled.body.toString('utf8'), 'upstream');

    const otherMock = await httpRequest(started.httpPort, {
      method: 'POST',
      requestPath: '/mdm/getDevStrategyListV4',
      host: 'api.changyan.com',
      body: '{}',
    });
    assert.equal(otherMock.status, 200);
    assert.equal(JSON.parse(otherMock.body).dataList.length > 0, true);

    const unmatched = await httpRequest(started.httpPort, {
      method: 'GET',
      requestPath: '/some/other/path?x=1',
      host: 'api.changyan.com',
    });
    assert.equal(unmatched.status, 418);
    assert.equal(localUpstream.calls.length, 2);
    assert.equal(localUpstream.calls[0].method, 'POST');
    assert.equal(localUpstream.calls[1].url, 'http://api.changyan.com/some/other/path?x=1');
  } finally {
    await started.runtime.close();
    removeDir(localDir);
  }
});

test('V7 keeps answering 403 when the form body cannot be recorded', async () => {
  const localDir = makeTempDir('tekit-network-v7fail-');
  // data/network must be a directory before the listener starts creating v7/.
  fs.mkdirSync(path.join(localDir, 'data'), { recursive: true });
  fs.writeFileSync(path.join(localDir, 'data', 'network'), 'not a directory');
  const started = await startTestServers(localDir, baseConfig(), {
    createUpstreamImpl: recordingUpstream,
  });
  try {
    const response = await httpRequest(started.httpPort, {
      method: 'POST',
      requestPath: '/mdm/dev/queryApplicationByConditionV7',
      host: 'api.changyan.com',
      body: 'a=1',
    });
    assert.equal(response.status, 403);
    assert.equal(response.body.toString('utf8'), 'Forbidden');
  } finally {
    await started.runtime.close();
    removeDir(localDir);
  }
});
