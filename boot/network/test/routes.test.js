'use strict';

const assert = require('node:assert/strict');
const { test } = require('node:test');
const { glob, compileRoutes, matchRoute, matchApkRequest } = require('../src/routes');

test('glob treats "*" as any run of characters and escapes the rest', () => {
  assert.equal(glob('api.changyan.com', 'i').test('API.CHANGYAN.COM'), true);
  assert.equal(glob('api.changyan.com', 'i').test('api.changyan.com.cn'), false);
  assert.equal(glob('*.changyan.com', 'i').test('api.changyan.com'), true);
  assert.equal(glob('*.changyan.com', 'i').test('changyan.com'), false);
  assert.equal(glob('/mdm/*', '').test('/mdm/sendMessageV3'), true);
  assert.equal(glob('/mdm/*', '').test('/mdm/dev/insertViolationRecord'), true);
  assert.equal(glob('/mdm/*', '').test('/mdm'), false);
  assert.equal(glob('/mdm/sendMessageV3', '').test('/mdm/sendMessageV4'), false);
  assert.equal(glob('/a.b+c', '').test('/a.b+c'), true);
  assert.equal(glob('/a.b+c', '').test('/axb+c'), false);
});

test('matchRoute returns the first matching route and null when nothing matches', () => {
  const routes = compileRoutes([
    { host: 'api.changyan.com', path: '/mdm/sendMessageV3', mock: { message: '' } },
    { host: 'api.changyan.com', path: '/mdm/dev/queryApplicationByConditionV7', reject: true },
    { host: '*.changyan.com', path: '/mdm/getDevStrategyListV4', handler: 'logStrategy' },
    { host: '*.changyan.com', path: '/mdm/*', mock: 'wildcard' },
    { host: '127.0.0.1', path: '/explicit', passthrough: true },
  ]);

  const specific = matchRoute(routes, 'api.changyan.com', '/mdm/sendMessageV3');
  assert.equal(specific.action, 'mock');
  assert.deepEqual(specific.mock, { message: '' });

  assert.equal(matchRoute(routes, 'api.changyan.com', '/mdm/dev/queryApplicationByConditionV7').action, 'reject');
  assert.equal(matchRoute(routes, 'api.changyan.com', '/mdm/getDevStrategyListV4').action, 'handler');
  assert.equal(matchRoute(routes, 'api.changyan.com', '/mdm/unknown').action, 'mock');
  assert.equal(matchRoute(routes, 'api.changyan.com', '/mdm/unknown').mock, 'wildcard');
  assert.equal(matchRoute(routes, '127.0.0.1', '/explicit').action, 'passthrough');
  assert.equal(matchRoute(routes, 'example.com', '/'), null);
});

test('route host matching is case-insensitive and path matching is case-sensitive', () => {
  const routes = compileRoutes([
    { host: 'api.changyan.com', path: '/mdm/sendMessageV3', mock: 'ok' },
  ]);
  assert.equal(matchRoute(routes, 'API.CHANGYAN.COM', '/mdm/sendMessageV3').action, 'mock');
  assert.equal(matchRoute(routes, 'api.changyan.com', '/MDM/sendMessageV3'), null);
});

test('route mocks keep their JSON type', () => {
  const mockObject = { message: '', class: 'com.iflytek.edu.mdm.model.ResultModel', status: '200' };
  const routes = compileRoutes([
    { host: 'a.test', path: '/object', mock: mockObject },
    { host: 'a.test', path: '/string', mock: 'accepted' },
  ]);
  assert.deepEqual(routes[0].mock, mockObject);
  assert.equal(routes[1].mock, 'accepted');
});

test('matchApkRequest recognizes well-formed APK names and rejects malformed ones', () => {
  const apk = { host: 'api.changyan.com', pathPrefix: '/tekit/apk/', file: '/tmp/tekit.apk' };
  const md5 = '0123456789abcdef0123456789abcdef';

  assert.deepEqual(matchApkRequest(apk, 'api.changyan.com', `/tekit/apk/${md5}.apk`), { md5 });
  assert.deepEqual(matchApkRequest(apk, 'API.CHANGYAN.COM', `/tekit/apk/${md5.toUpperCase()}.apk`), { md5 });
  assert.deepEqual(matchApkRequest(apk, 'api.changyan.com', '/tekit/apk/tekit.apk'), { md5: null });
  assert.deepEqual(matchApkRequest(apk, 'api.changyan.com', `/tekit/apk/${md5.slice(1)}.apk`), { md5: null });
  assert.deepEqual(matchApkRequest(apk, 'api.changyan.com', `/tekit/apk/${md5}.apk.bak`), { md5: null });
  assert.deepEqual(matchApkRequest(apk, 'api.changyan.com', `/tekit/apk/sub/${md5}.apk`), { md5: null });
  assert.equal(matchApkRequest(apk, 'dcp.changyan.com', `/tekit/apk/${md5}.apk`), null);
  assert.equal(matchApkRequest(apk, 'api.changyan.com', `/other/${md5}.apk`), null);
  assert.equal(matchApkRequest(null, 'api.changyan.com', `/tekit/apk/${md5}.apk`), null);
});
