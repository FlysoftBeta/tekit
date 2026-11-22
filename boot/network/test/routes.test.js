'use strict';

const assert = require('node:assert/strict');
const { test } = require('node:test');
const { matchRoute } = require('../src/routes');

const MDM_OK = { message: '', class: 'com.iflytek.edu.mdm.model.ResultModel', status: '200' };
const BIGDATA_OK = { code: 200, message: '', data: '' };

test('the four MDM control routes answer the empty success body', () => {
  for (const path of [
    '/mdm/sendMessageV3',
    '/mdm/checkCodeV3',
    '/mdm/dev/insertViolationRecord',
    '/mdm/uploadViolationV4',
  ]) {
    const route = matchRoute('api.changyan.com', path);
    assert.equal(route.action, 'mock', path);
    assert.deepEqual(JSON.parse(route.body), MDM_OK, path);
  }
});

test('the application query route is a reject and dcp upload answers bigdata', () => {
  assert.equal(
    matchRoute('api.changyan.com', '/mdm/dev/queryApplicationByConditionV7').action,
    'reject',
  );

  const upload = matchRoute('dcp.changyan.com', '/dcp-upload/upload');
  assert.equal(upload.action, 'mock');
  assert.deepEqual(JSON.parse(upload.body), BIGDATA_OK);
});

test('route matching is case-insensitive on the host and exact on the path', () => {
  assert.ok(matchRoute('API.CHANGYAN.COM', '/mdm/sendMessageV3'));
  assert.equal(matchRoute('api.changyan.com', '/MDM/sendMessageV3'), null);
  assert.equal(matchRoute('api.changyan.com.evil', '/mdm/sendMessageV3'), null);
  assert.equal(matchRoute('api.changyan.com', '/mdm/sendMessageV3/extra'), null);
  assert.equal(matchRoute('dcp.changyan.com', '/mdm/sendMessageV3'), null);
  assert.equal(matchRoute('example.com', '/mdm/sendMessageV3'), null);
});

test('there are no APK or strategy routes', () => {
  assert.equal(matchRoute('api.changyan.com', `/tekit/apk/${'a'.repeat(32)}.apk`), null);
  assert.equal(matchRoute('api.changyan.com', '/tekit/apk/tekit.apk'), null);
  assert.equal(matchRoute('api.changyan.com', '/mdm/getDevStrategyListV4'), null);
  assert.equal(matchRoute('api.changyan.com', '/mdm/getUserStrategyListV4'), null);
});
