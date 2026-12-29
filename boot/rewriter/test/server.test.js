'use strict';

const assert = require('node:assert/strict');
const path = require('node:path');
const { after, before, test } = require('node:test');

const { BIGDATA_OK, CSMP_OK, MDM_OK, METRIC_REPORT_OK, mockBody } = require('../routes');
const {
  CERT_PEM,
  REPO_ROOT,
  baseConfig,
  httpRequest,
  httpsRequest,
  makeTempDir,
  readJson,
  removeDir,
  startTestServers,
} = require('./helpers');

const MOCK_ENDPOINTS = [
  ['/mdm/teaManage/getTeaManageData', 'teamanage.json', 'teamanage'],
  ['/mdm/getUserStrategyListV4', 'user.json', 'user'],
  ['/mdm/getDevStrategyListV4', 'dev.json', 'dev'],
  ['/mdm/site/getLatestWOBSiteListV6', 'wob.json', 'wob'],
  ['/mdm/site/getAppSiteV1', 'appsite.json', 'appsite'],
];

const LEGACY_ENDPOINTS = [
  '/mdm/sendMessageV3',
  '/mdm/checkCodeV3',
  '/mdm/dev/insertViolationRecord',
  '/mdm/uploadViolationV4',
];

function recordingUpstream() {
  const calls = [];
  return {
    calls,
    forward(req, res, url) {
      req.resume();
      calls.push({ method: req.method, url: url.toString(), host: req.headers.host });
      res.writeHead(418, { 'content-type': 'text/plain; charset=utf-8' });
      res.end('upstream');
    },
    close() {},
  };
}

function rewritingUpstream(answer) {
  const calls = [];
  return {
    calls,
    forward(req, res, url, options = {}) {
      req.resume();
      const rewrite = options.rewrite;
      calls.push({
        method: req.method,
        url: url.toString(),
        rewritten: typeof rewrite === 'function',
      });
      const response = (typeof rewrite === 'function' ? rewrite(answer) : null) ?? answer;
      res.writeHead(response.status, response.headers);
      res.end(response.body);
    },
    close() {},
  };
}

let dir;
let runtime;
let httpPort;
let upstream;

before(async () => {
  dir = makeTempDir('tekit-rewriter-server-');
  upstream = recordingUpstream();
  const started = await startTestServers(dir, baseConfig(), {
    createUpstream: () => upstream,
  });
  runtime = started.runtime;
  httpPort = started.httpPort;
});

after(async () => {
  await runtime.close();
  removeDir(dir);
});

test('the http listener binds an ephemeral port and starts no TLS listener', () => {
  assert.ok(httpPort > 0);
  assert.equal(runtime.httpsServer, null);
});

test('the four legacy MDM control routes answer the empty success body', async () => {
  for (const requestPath of LEGACY_ENDPOINTS) {
    const response = await httpRequest(httpPort, {
      method: 'POST',
      requestPath,
      host: 'api.changyan.com',
      body: '{}',
    });
    assert.equal(response.status, 200, requestPath);
    assert.equal(response.headers['content-type'], 'application/json; charset=utf-8', requestPath);
    assert.deepEqual(JSON.parse(response.body), JSON.parse(MDM_OK), requestPath);
  }
});

test('the five strategy/site routes answer the embedded mock JSON', async () => {
  for (const [requestPath, file, name] of MOCK_ENDPOINTS) {
    const expected = readJson(path.join(REPO_ROOT, 'mock', file));
    const response = await httpRequest(httpPort, {
      method: 'POST',
      requestPath,
      host: 'api.changyan.com',
      body: '{}',
    });
    assert.equal(response.status, 200, requestPath);
    assert.equal(response.headers['content-type'], 'application/json;charset=utf-8', requestPath);
    assert.deepEqual(JSON.parse(response.body), expected, file);
    assert.deepEqual(JSON.parse(response.body), JSON.parse(mockBody(name)), file);
  }
});

test('the application query answers 403 regardless of method or body', async () => {
  for (const method of ['GET', 'POST']) {
    const response = await httpRequest(httpPort, {
      method,
      requestPath: '/mdm/dev/queryApplicationByConditionV7',
      host: 'api.changyan.com',
      body: method === 'POST' ? 'condition=abc&currentPage=2' : null,
    });
    assert.equal(response.status, 403);
    assert.equal(response.headers['content-type'], 'text/plain; charset=utf-8');
    assert.equal(response.body.toString('utf8'), 'Forbidden');
  }
});

test('the dcp upload answers the bigdata success body', async () => {
  const response = await httpRequest(httpPort, {
    method: 'POST',
    requestPath: '/dcp-upload/upload',
    host: 'dcp.changyan.com',
    body: '{}',
  });
  assert.equal(response.status, 200);
  assert.equal(response.headers['content-type'], 'application/json; charset=utf-8');
  assert.deepEqual(JSON.parse(response.body), JSON.parse(BIGDATA_OK));
});

test('the csmp log upload answers the csmp success body', async () => {
  const response = await httpRequest(httpPort, {
    method: 'POST',
    requestPath: '/admin/v3/log/upload',
    host: 'csmp.changyan.cn',
    body: '{}',
  });
  assert.equal(response.status, 200);
  assert.equal(response.headers['content-type'], 'application/json;charset=utf-8');
  assert.deepEqual(JSON.parse(response.body), JSON.parse(CSMP_OK));
});

test('the device metric report answers the metric success body', async () => {
  const response = await httpRequest(httpPort, {
    method: 'POST',
    requestPath: '/tablet/v2/device/metricReport',
    host: 'api.changyan.com',
    body: '{}',
  });
  assert.equal(response.status, 200);
  assert.equal(response.headers['content-type'], 'application/json;charset=utf-8');
  assert.equal(response.body.toString('utf8'), METRIC_REPORT_OK);
});

test('matching ignores host case and the query string', async () => {
  const upperHost = await httpRequest(httpPort, {
    requestPath: '/mdm/sendMessageV3',
    host: 'API.CHANGYAN.COM',
  });
  assert.equal(upperHost.status, 200);
  assert.deepEqual(JSON.parse(upperHost.body), JSON.parse(MDM_OK));

  const withQuery = await httpRequest(httpPort, {
    requestPath: '/mdm/getUserStrategyListV4?serial=abc&v=1',
    host: 'api.changyan.com',
  });
  assert.equal(withQuery.status, 200);
  assert.equal(withQuery.headers['content-type'], 'application/json;charset=utf-8');
});

test('a disabled toggle and every unmatched request go upstream', async () => {
  const localDir = makeTempDir('tekit-rewriter-toggle-');
  const localUpstream = recordingUpstream();
  const started = await startTestServers(localDir, { ...baseConfig(), mocks: { userStrategy: false } }, {
    createUpstream: () => localUpstream,
  });
  try {
    const disabled = await httpRequest(started.httpPort, {
      method: 'POST',
      requestPath: '/mdm/getUserStrategyListV4',
      host: 'api.changyan.com',
      body: '{}',
    });
    assert.equal(disabled.status, 418);

    const otherMock = await httpRequest(started.httpPort, {
      method: 'POST',
      requestPath: '/mdm/getDevStrategyListV4',
      host: 'api.changyan.com',
      body: '{}',
    });
    assert.equal(otherMock.status, 200);

    const unmatched = await httpRequest(started.httpPort, {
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

test('the login-way route rewrites the origin answer only for the enabled POST route', async () => {
  const localDir = makeTempDir('tekit-rewriter-loginway-');
  const answer = {
    status: 200,
    headers: { 'content-type': 'application/json' },
    body: Buffer.from('{"data":{},"status":"200"}', 'utf8'),
  };
  const localUpstream = rewritingUpstream(answer);
  const started = await startTestServers(localDir, baseConfig(), {
    createUpstream: () => localUpstream,
  });
  try {
    const post = await httpRequest(started.httpPort, {
      method: 'POST',
      requestPath: '/mdm/loginWayV3?query=1',
      host: 'api.changyan.com',
      body: '{}',
    });
    assert.equal(post.status, 200);
    assert.equal(JSON.parse(post.body).data.isMessageLogin, 1);

    const get = await httpRequest(started.httpPort, {
      method: 'GET',
      requestPath: '/mdm/loginWayV3',
      host: 'api.changyan.com',
    });
    assert.equal(get.status, 200);
    assert.deepEqual(JSON.parse(get.body), JSON.parse(answer.body));

    assert.deepEqual(localUpstream.calls.map(call => call.rewritten), [true, false]);
  } finally {
    await started.runtime.close();
    removeDir(localDir);
  }
});

test('a disabled loginWay toggle sends the request upstream unchanged', async () => {
  const localDir = makeTempDir('tekit-rewriter-loginway-off-');
  const answer = {
    status: 200,
    headers: { 'content-type': 'application/json' },
    body: Buffer.from('{"data":{},"status":"200"}', 'utf8'),
  };
  const localUpstream = rewritingUpstream(answer);
  const started = await startTestServers(localDir, { ...baseConfig(), mocks: { loginWay: false } }, {
    createUpstream: () => localUpstream,
  });
  try {
    const response = await httpRequest(started.httpPort, {
      method: 'POST',
      requestPath: '/mdm/loginWayV3',
      host: 'api.changyan.com',
      body: '{}',
    });
    assert.equal(response.status, 200);
    assert.deepEqual(JSON.parse(response.body), JSON.parse(answer.body));
    assert.equal(localUpstream.calls.length, 1);
    assert.equal(localUpstream.calls[0].rewritten, false);
  } finally {
    await started.runtime.close();
    removeDir(localDir);
  }
});

test('upstream:false answers 404 for a rewrite route and does not forward it', async () => {
  const localDir = makeTempDir('tekit-rewriter-loginway-no-upstream-');
  let forwarded = false;
  const started = await startTestServers(localDir, { ...baseConfig(), upstream: false }, {
    createUpstream: () => ({
      forward() {
        forwarded = true;
      },
      close() {},
    }),
  });
  try {
    const response = await httpRequest(started.httpPort, {
      method: 'POST',
      requestPath: '/mdm/loginWayV3',
      host: 'api.changyan.com',
      body: '{}',
    });
    assert.equal(response.status, 404);
    assert.equal(response.body.toString('utf8'), 'Not Found');
    assert.equal(forwarded, false);
  } finally {
    await started.runtime.close();
    removeDir(localDir);
  }
});

test('upstream:false answers 404 and does not construct a forwarding request', async () => {
  const localDir = makeTempDir('tekit-rewriter-no-upstream-');
  let forwarded = false;
  const started = await startTestServers(localDir, { ...baseConfig(), upstream: false }, {
    createUpstream: () => ({
      forward() {
        forwarded = true;
      },
      close() {},
    }),
  });
  try {
    const response = await httpRequest(started.httpPort, {
      requestPath: '/mdm/unknown',
      host: 'api.changyan.com',
    });
    assert.equal(response.status, 404);
    assert.equal(response.body.toString('utf8'), 'Not Found');
    assert.equal(forwarded, false);

    const status = await httpRequest(started.httpPort, {
      requestPath: '/status',
      host: 'api.changyan.com',
    });
    assert.equal(status.status, 404);
    assert.equal(forwarded, false);
  } finally {
    await started.runtime.close();
    removeDir(localDir);
  }
});

test('the https listener serves mocks through SNI with the combined PEM', async () => {
  const localDir = makeTempDir('tekit-rewriter-https-');
  const started = await startTestServers(localDir, baseConfig({ listen: { httpPort: null, httpsPort: 0 } }), {
    certPem: CERT_PEM,
    createUpstream: () => recordingUpstream(),
  });
  try {
    assert.equal(started.runtime.httpServer, null);
    assert.ok(started.httpsPort > 0);

    const mocked = await httpsRequest(started.httpsPort, {
      method: 'POST',
      requestPath: '/mdm/getDevStrategyListV4',
      servername: 'api.changyan.com',
      host: 'api.changyan.com',
      body: '{}',
    });
    assert.equal(mocked.status, 200);
    assert.equal(mocked.headers['content-type'], 'application/json;charset=utf-8');
    assert.equal(JSON.parse(mocked.body).dataList.length, 2);

    const rejected = await httpsRequest(started.httpsPort, {
      method: 'POST',
      requestPath: '/mdm/dev/queryApplicationByConditionV7',
      servername: 'api.changyan.com',
      host: 'api.changyan.com',
    });
    assert.equal(rejected.status, 403);

    const unknownSni = await httpsRequest(started.httpsPort, {
      requestPath: '/mdm/sendMessageV3',
      servername: 'unrelated.example',
      host: 'api.changyan.com',
    });
    assert.equal(unknownSni.status, 200);
    assert.equal(unknownSni.peer.subject.CN, 'localhost');
  } finally {
    await started.runtime.close();
    removeDir(localDir);
  }
});

test('startServers refuses https without a cert and an invalid cert', async t => {
  const dirHttps = makeTempDir('tekit-rewriter-https-missing-');
  t.after(() => removeDir(dirHttps));
  await assert.rejects(
    startTestServers(dirHttps, baseConfig({ listen: { httpPort: null, httpsPort: 0 } })),
    /cert: a certificate PEM is required/,
  );

  const dirBad = makeTempDir('tekit-rewriter-https-bad-');
  t.after(() => removeDir(dirBad));
  await assert.rejects(
    startTestServers(dirBad, baseConfig({ listen: { httpPort: null, httpsPort: 0 } }), { certPem: 'nope' }),
    /cert: invalid PEM/,
  );
});

test('close is idempotent', async t => {
  const localDir = makeTempDir('tekit-rewriter-close-');
  t.after(() => removeDir(localDir));
  const started = await startTestServers(localDir, baseConfig(), {
    createUpstream: () => recordingUpstream(),
  });
  await started.runtime.close();
  await started.runtime.close();
});
