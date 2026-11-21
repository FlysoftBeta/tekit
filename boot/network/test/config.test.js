'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { test } = require('node:test');
const { loadConfig } = require('../src/config');
const { makeTempDir, writeConfigFile, baseConfig, removeDir } = require('./helpers');

function configCase(t, raw) {
  const dir = makeTempDir('tekit-network-config-');
  t.after(() => removeDir(dir));
  return { dir, file: writeConfigFile(dir, raw) };
}

function assertConfigError(t, raw, pattern) {
  const { file } = configCase(t, raw);
  assert.throws(() => loadConfig(file), pattern);
}

test('loadConfig fails clearly for missing or invalid config files', t => {
  const dir = makeTempDir('tekit-network-config-');
  t.after(() => removeDir(dir));

  assert.throws(
    () => loadConfig(path.join(dir, 'absent.json')),
    /config: cannot read .*absent\.json/,
  );

  const badJson = path.join(dir, 'bad.json');
  fs.writeFileSync(badJson, '{ "httpPort": 80, ');
  assert.throws(() => loadConfig(badJson), /config: invalid JSON/);

  const notObject = path.join(dir, 'array.json');
  fs.writeFileSync(notObject, '[]');
  assert.throws(() => loadConfig(notObject), /config: top level must be a JSON object/);
});

test('loadConfig validates the top-level fields', t => {
  assertConfigError(t, ['httpPort', 'httpsPort', 'dns', 'routes'], /top level must be a JSON object/);
  assertConfigError(t, baseConfig({ extra: true }), /unknown field "extra"/);

  const { routes, ...withoutRoutes } = baseConfig();
  assertConfigError(t, withoutRoutes, /routes must be an array/);
  assertConfigError(t, { ...baseConfig(), routes: 'nope' }, /routes must be an array/);

  const { httpPort, ...withoutHttpPort } = baseConfig();
  assertConfigError(t, withoutHttpPort, /httpPort is required/);

  const { httpsPort, ...withoutHttpsPort } = baseConfig();
  assertConfigError(t, withoutHttpsPort, /httpsPort is required/);
});

test('loadConfig validates ports and requires at least one listener', t => {
  assertConfigError(t, baseConfig({ httpPort: null }), /at least one of httpPort, httpsPort/);
  assertConfigError(t, baseConfig({ httpPort: '80' }), /httpPort must be an integer/);
  assertConfigError(t, baseConfig({ httpPort: -1 }), /httpPort must be an integer/);
  assertConfigError(t, baseConfig({ httpPort: 70000 }), /httpPort must be an integer/);
  assertConfigError(t, baseConfig({ httpPort: 80.5 }), /httpPort must be an integer/);
  assertConfigError(t, baseConfig({ httpsPort: '443' }), /httpsPort must be an integer/);
});

test('loadConfig validates dns servers', t => {
  assertConfigError(t, baseConfig({ dns: [] }), /dns must be a non-empty array/);
  assertConfigError(t, baseConfig({ dns: '1.1.1.1' }), /dns must be a non-empty array/);
  assertConfigError(t, baseConfig({ dns: [''] }), /dns entries must be non-empty strings/);
  assertConfigError(t, baseConfig({ dns: ['not-an-ip'] }), /invalid dns servers/);
});

test('loadConfig requires a readable cert when https is enabled', t => {
  assertConfigError(t, baseConfig({ httpsPort: 443 }), /cert is required when httpsPort is set/);
  assertConfigError(
    t,
    baseConfig({ httpsPort: 443, cert: 'missing.pem' }),
    /cert file not readable: .*missing\.pem/,
  );
});

test('loadConfig validates the apk block', t => {
  assertConfigError(t, baseConfig({ apk: 'tekit.apk' }), /apk must be an object/);
  assertConfigError(t, baseConfig({ apk: [] }), /apk must be an object/);
  assertConfigError(
    t,
    baseConfig({ apk: { host: 'api.changyan.com', pathPrefix: '/tekit/apk/', file: 'a.apk', extra: 1 } }),
    /unknown apk field "extra"/,
  );
  assertConfigError(
    t,
    baseConfig({ apk: { host: '', pathPrefix: '/tekit/apk/', file: 'a.apk' } }),
    /apk.host must be a non-empty string/,
  );
  assertConfigError(
    t,
    baseConfig({ apk: { host: 'api.changyan.com', pathPrefix: 'tekit/apk/', file: 'a.apk' } }),
    /apk.pathPrefix/,
  );
  assertConfigError(
    t,
    baseConfig({ apk: { host: 'api.changyan.com', pathPrefix: '/tekit/apk', file: 'a.apk' } }),
    /apk.pathPrefix/,
  );
  assertConfigError(
    t,
    baseConfig({ apk: { host: 'api.changyan.com', pathPrefix: '/tekit/apk/', file: '' } }),
    /apk.file must be a non-empty string/,
  );
});

test('loadConfig validates route actions', t => {
  function invalidRoute(route, pattern) {
    assertConfigError(t, baseConfig({ routes: [route] }), pattern);
  }

  invalidRoute('nope', /routes\[0\] must be an object/);
  invalidRoute({ host: 'a.test', path: '/' }, /exactly one action/);
  invalidRoute({ host: 'a.test', path: '/', mock: 'x', reject: true }, /exactly one action/);
  invalidRoute({ host: 'a.test', path: '/', reject: false }, /reject must be true/);
  invalidRoute({ host: 'a.test', path: '/', handler: 'nope' }, /handler must be one of: logStrategy/);
  invalidRoute({ host: 'a.test', path: '/', passthrough: false }, /passthrough must be true/);
  invalidRoute({ host: 'a.test', path: '/', mock: null }, /mock must be a JSON object or a string/);
  invalidRoute({ host: 'a.test', path: '/', mock: [1] }, /mock must be a JSON object or a string/);
  invalidRoute({ host: 'a.test', path: '/', mock: 1 }, /mock must be a JSON object or a string/);
  invalidRoute({ host: '', path: '/', mock: {} }, /host must be a non-empty glob string/);
  invalidRoute({ host: 'a.test', path: '', mock: {} }, /path must be a non-empty glob string/);
  invalidRoute({ host: 'a.test', path: '/', mock: {}, hostRe: /x/ }, /unknown field "hostRe"/);
});

test('loadConfig normalizes a valid config relative to its own directory', t => {
  const dir = makeTempDir('tekit-network-config-');
  t.after(() => removeDir(dir));
  fs.writeFileSync(path.join(dir, 'iflytek.pem'), 'dummy');
  const file = writeConfigFile(dir, baseConfig({
    httpsPort: 443,
    cert: 'iflytek.pem',
    apk: { host: 'API.ChangYan.com', pathPrefix: '/tekit/apk/', file: 'apps/tekit.apk' },
    routes: [
      { host: 'api.changyan.com', path: '/mdm/sendMessageV3', mock: { message: '' } },
      { host: 'dcp.changyan.com', path: '/dcp-upload/upload', mock: 'ok' },
    ],
  }));

  const config = loadConfig(file);
  assert.equal(config.configPath, path.resolve(file));
  assert.equal(config.configDir, path.resolve(dir));
  assert.equal(config.httpPort, 0);
  assert.equal(config.httpsPort, 443);
  assert.equal(config.certPath, path.resolve(dir, 'iflytek.pem'));
  assert.deepEqual(config.dns, ['1.1.1.1']);
  assert.equal(config.apk.host, 'api.changyan.com');
  assert.equal(config.apk.pathPrefix, '/tekit/apk/');
  assert.equal(config.apk.file, path.resolve(dir, 'apps', 'tekit.apk'));
  assert.equal(config.routes.length, 2);
  assert.equal(config.routes[0].action, 'mock');
  assert.equal(config.routes[1].mock, 'ok');
  assert.equal(config.routes[0].hostRe.test('API.CHANGYAN.COM'), true);
});

test('loadConfig accepts an http-only config without cert or apk', t => {
  const { file } = configCase(t, baseConfig());
  const config = loadConfig(file);
  assert.equal(config.httpPort, 0);
  assert.equal(config.httpsPort, null);
  assert.equal(config.certPath, null);
  assert.equal(config.apk, null);
  assert.deepEqual(config.routes, []);
});
