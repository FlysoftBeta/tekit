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

function recordedFiles(dir) {
  const found = [];
  const walk = (directory) => {
    for (const entry of fs.readdirSync(directory, { withFileTypes: true })) {
      const full = path.join(directory, entry.name);
      if (entry.isDirectory()) {
        walk(full);
      } else if (entry.name.endsWith('.form')) {
        found.push(full);
      }
    }
  };
  if (fs.existsSync(dir)) {
    walk(dir);
  }
  return found;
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

test('the application query route answers 403 and records nothing', async () => {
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

  assert.deepEqual(recordedFiles(dir), []);
  assert.equal(fs.existsSync(path.join(dir, 'data', 'network')), false);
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

test('the V7 rejection is independent of the request body', async () => {
  const localDir = makeTempDir('tekit-network-v7-');
  const started = await startTestServers(localDir, baseConfig(), {
    createUpstreamImpl: recordingUpstream,
  });
  try {
    for (const body of ['a=1', '', JSON.stringify({ condition: 'x' })]) {
      const response = await httpRequest(started.httpPort, {
        method: 'POST',
        requestPath: '/mdm/dev/queryApplicationByConditionV7',
        host: 'api.changyan.com',
        body,
      });
      assert.equal(response.status, 403);
      assert.equal(response.body.toString('utf8'), 'Forbidden');
    }
    assert.deepEqual(recordedFiles(localDir), []);
  } finally {
    await started.runtime.close();
    removeDir(localDir);
  }
});
