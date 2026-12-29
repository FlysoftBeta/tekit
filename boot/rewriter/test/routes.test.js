'use strict';

const assert = require('node:assert/strict');
const path = require('node:path');
const { test } = require('node:test');

const {
  BIGDATA_OK,
  CSMP_OK,
  DEFAULT_MOCKS,
  JSON_CONTENT_TYPE,
  LEGACY_JSON_CONTENT_TYPE,
  MDM_OK,
  METRIC_REPORT_OK,
  MOCK_TOGGLES,
  ROUTES,
  matchRoute,
  mockBody,
} = require('../routes');
const { REPO_ROOT, readJson } = require('./helpers');

const MOCK_FILES = {
  teaManage: 'teamanage.json',
  userStrategy: 'user.json',
  devStrategy: 'dev.json',
  wobSite: 'wob.json',
  appSite: 'appsite.json',
};

const EXPECTED_ROUTES = [
  ['sendMessage', 'api.changyan.com', '/mdm/sendMessageV3'],
  ['checkCode', 'api.changyan.com', '/mdm/checkCodeV3'],
  ['insertViolationRecord', 'api.changyan.com', '/mdm/dev/insertViolationRecord'],
  ['uploadViolation', 'api.changyan.com', '/mdm/uploadViolationV4'],
  ['metricReport', 'api.changyan.com', '/tablet/v2/device/metricReport'],
  ['queryApplication', 'api.changyan.com', '/mdm/dev/queryApplicationByConditionV7'],
  ['loginWay', 'api.changyan.com', '/mdm/loginWayV3'],
  ['teaManage', 'api.changyan.com', '/mdm/teaManage/getTeaManageData'],
  ['userStrategy', 'api.changyan.com', '/mdm/getUserStrategyListV4'],
  ['devStrategy', 'api.changyan.com', '/mdm/getDevStrategyListV4'],
  ['wobSite', 'api.changyan.com', '/mdm/site/getLatestWOBSiteListV6'],
  ['appSite', 'api.changyan.com', '/mdm/site/getAppSiteV1'],
  ['dcpUpload', 'dcp.changyan.com', '/dcp-upload/upload'],
  ['csmpUpload', 'csmp.changyan.cn', '/admin/v3/log/upload'],
];

test('the route table matches the boot MDM endpoints in order', () => {
  assert.deepEqual(
    ROUTES.map(route => [route.toggle, route.host, route.path]),
    EXPECTED_ROUTES,
  );
  assert.deepEqual(MOCK_TOGGLES, EXPECTED_ROUTES.map(([toggle]) => toggle));
  assert.equal(new Set(ROUTES.map(route => `${route.host}${route.path}`)).size, ROUTES.length);
});

test('every mock toggle defaults to enabled', () => {
  assert.deepEqual(Object.keys(DEFAULT_MOCKS), MOCK_TOGGLES);
  assert.equal(Object.values(DEFAULT_MOCKS).every(value => value === true), true);
});

test('matchRoute is case-insensitive on host and exact on path', () => {
  assert.equal(matchRoute('api.changyan.com', '/mdm/sendMessageV3').toggle, 'sendMessage');
  assert.equal(matchRoute('API.CHANGYAN.COM', '/mdm/sendMessageV3').toggle, 'sendMessage');
  assert.equal(matchRoute('Api.ChangYan.Com', '/mdm/site/getAppSiteV1').toggle, 'appSite');
  assert.equal(matchRoute('dcp.changyan.com', '/dcp-upload/upload').toggle, 'dcpUpload');
  assert.equal(matchRoute('CSMP.CHANGYAN.CN', '/admin/v3/log/upload').toggle, 'csmpUpload');

  assert.equal(matchRoute('api.changyan.com', '/MDM/sendMessageV3'), null);
  assert.equal(matchRoute('api.changyan.com', '/mdm/sendMessageV3/'), null);
  assert.equal(matchRoute('api.changyan.com', '/mdm/sendMessageV3?x=1'), null);
  assert.equal(matchRoute('api.changyan.com', '/mdm/unknown'), null);
  assert.equal(matchRoute('other.changyan.com', '/mdm/sendMessageV3'), null);
  assert.equal(matchRoute('dcp.changyan.com', '/mdm/sendMessageV3'), null);
});

test('a disabled toggle removes the route and leaves the others alone', () => {
  assert.equal(
    matchRoute('api.changyan.com', '/mdm/getUserStrategyListV4', { userStrategy: false }),
    null,
  );
  assert.equal(
    matchRoute('api.changyan.com', '/mdm/getDevStrategyListV4', { userStrategy: false }).toggle,
    'devStrategy',
  );
  assert.equal(
    matchRoute('api.changyan.com', '/mdm/sendMessageV3', { sendMessage: true }).toggle,
    'sendMessage',
  );
  assert.equal(matchRoute('api.changyan.com', '/mdm/loginWayV3', { loginWay: false }), null);
});

test('the inline bodies and content types are the boot protocol answers', () => {
  const legacy = ROUTES.filter(route => route.contentType === LEGACY_JSON_CONTENT_TYPE);
  assert.deepEqual(
    legacy.map(route => route.body),
    [MDM_OK, MDM_OK, MDM_OK, MDM_OK, BIGDATA_OK],
  );

  const csmp = matchRoute('csmp.changyan.cn', '/admin/v3/log/upload');
  assert.equal(csmp.body, CSMP_OK);
  assert.equal(csmp.contentType, JSON_CONTENT_TYPE);

  const metric = matchRoute('api.changyan.com', '/tablet/v2/device/metricReport');
  assert.equal(metric.body, METRIC_REPORT_OK);
  assert.equal(metric.contentType, JSON_CONTENT_TYPE);
  assert.equal(
    METRIC_REPORT_OK,
    '{"code":200,"msg":"success","data":"{\\"batchResult\\":\\"OK\\",\\"groups\\":[]}"}',
  );
  assert.deepEqual(JSON.parse(JSON.parse(METRIC_REPORT_OK).data), { batchResult: 'OK', groups: [] });

  const mocked = ROUTES.filter(route => route.mock !== undefined);
  assert.equal(mocked.length, 5);
  for (const route of mocked) {
    assert.equal(route.contentType, JSON_CONTENT_TYPE);
  }

  assert.equal(
    matchRoute('api.changyan.com', '/mdm/dev/queryApplicationByConditionV7').action,
    'forbidden',
  );
  const loginWay = matchRoute('api.changyan.com', '/mdm/loginWayV3');
  assert.equal(loginWay.action, 'rewrite');
  assert.equal(loginWay.rewrite, 'loginWay');
});

test('mockBody serves the same JSON as the repository mock files', () => {
  for (const route of ROUTES.filter(entry => entry.mock !== undefined)) {
    const file = MOCK_FILES[route.toggle];
    assert.equal(typeof mockBody(route.mock), 'string', route.toggle);
    assert.deepEqual(JSON.parse(mockBody(route.mock)), readJson(path.join(REPO_ROOT, 'mock', file)), file);
  }
});

test('mockBody fails clearly for an unknown mock name', () => {
  assert.throws(() => mockBody('does-not-exist'), /no body for mock "does-not-exist"/);
});
