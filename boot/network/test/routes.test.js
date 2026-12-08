'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { test } = require('node:test');
const {
  BIGDATA_OK,
  DEFAULT_MOCKS,
  JSON_CONTENT_TYPE,
  LEGACY_JSON_CONTENT_TYPE,
  MDM_OK,
  MOCK_TOGGLES,
  ROUTES,
  matchRoute,
  mockBody,
} = require('../src/routes');
const { ensureGenerated } = require('../../scripts/generate-mocks');

ensureGenerated();

const MDM_OK_JSON = JSON.parse(MDM_OK);
const BIGDATA_OK_JSON = JSON.parse(BIGDATA_OK);

const REPO_MOCK = path.join(__dirname, '..', '..', '..', 'mock');

const MOCK_PATHS = [
  ['teaManage', '/mdm/teaManage/getTeaManageData', 'teamanage.json'],
  ['userStrategy', '/mdm/getUserStrategyListV4', 'user.json'],
  ['devStrategy', '/mdm/getDevStrategyListV4', 'dev.json'],
  ['wobSite', '/mdm/site/getLatestWOBSiteListV6', 'wob.json'],
  ['appSite', '/mdm/site/getAppSiteV1', 'appsite.json'],
];

test('the legacy MDM control routes answer the empty success body', () => {
  for (const requestPath of [
    '/mdm/sendMessageV3',
    '/mdm/checkCodeV3',
    '/mdm/dev/insertViolationRecord',
    '/mdm/uploadViolationV4',
  ]) {
    const route = matchRoute('api.changyan.com', requestPath);
    assert.equal(route.action, 'mock', requestPath);
    assert.equal(route.contentType, LEGACY_JSON_CONTENT_TYPE, requestPath);
    assert.deepEqual(JSON.parse(route.body), MDM_OK_JSON, requestPath);
  }
});

test('the five strategy/site routes are mock routes with the new content type', () => {
  for (const [toggle, requestPath] of MOCK_PATHS) {
    const route = matchRoute('api.changyan.com', requestPath);
    assert.notEqual(route, null, requestPath);
    assert.equal(route.action, 'mock', requestPath);
    assert.equal(route.mock, toggle, requestPath);
    assert.equal(route.contentType, JSON_CONTENT_TYPE, requestPath);
  }
});

test('generated mock bodies match the repository mock JSON files', () => {
  for (const [toggle, , file] of MOCK_PATHS) {
    const expected = JSON.parse(fs.readFileSync(path.join(REPO_MOCK, file), 'utf8'));
    assert.deepEqual(JSON.parse(mockBody(toggle)), expected, file);
  }
});

test('every route is disabled by its own toggle only', () => {
  for (const route of ROUTES) {
    const off = { ...DEFAULT_MOCKS, [route.toggle]: false };
    assert.equal(matchRoute(route.host, route.path, off), null);
    for (const other of ROUTES) {
      if (other !== route) {
        assert.equal(matchRoute(other.host, other.path, off), other, `${route.toggle}=false must not disable ${other.path}`);
      }
    }
  }
});

test('every toggle names exactly one route', () => {
  assert.equal(new Set(MOCK_TOGGLES).size, ROUTES.length);
  assert.ok(ROUTES.every(route => typeof route.toggle === 'string'));
});

test('the application query route is a fixed 403, dcp upload answers bigdata', () => {
  assert.equal(
    matchRoute('api.changyan.com', '/mdm/dev/queryApplicationByConditionV7').action,
    'forbidden',
  );

  const upload = matchRoute('dcp.changyan.com', '/dcp-upload/upload');
  assert.equal(upload.action, 'mock');
  assert.equal(upload.contentType, LEGACY_JSON_CONTENT_TYPE);
  assert.deepEqual(JSON.parse(upload.body), BIGDATA_OK_JSON);
});

test('route matching is case-insensitive on the host and exact on the path', () => {
  assert.ok(matchRoute('API.CHANGYAN.COM', '/mdm/sendMessageV3'));
  assert.ok(matchRoute('Api.ChangYan.Com', '/mdm/getUserStrategyListV4'));
  assert.equal(matchRoute('api.changyan.com', '/MDM/sendMessageV3'), null);
  assert.equal(matchRoute('api.changyan.com.evil', '/mdm/sendMessageV3'), null);
  assert.equal(matchRoute('api.changyan.com', '/mdm/sendMessageV3/extra'), null);
  assert.equal(matchRoute('dcp.changyan.com', '/mdm/sendMessageV3'), null);
  assert.equal(matchRoute('example.com', '/mdm/sendMessageV3'), null);
});

test('there are no APK or unrelated strategy routes', () => {
  assert.equal(matchRoute('api.changyan.com', `/tekit/apk/${'a'.repeat(32)}.apk`), null);
  assert.equal(matchRoute('api.changyan.com', '/tekit/apk/tekit.apk'), null);
  assert.equal(matchRoute('api.changyan.com', '/mdm/getUserStrategyListV3'), null);
});
