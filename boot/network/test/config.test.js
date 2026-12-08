'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { test } = require('node:test');
const { loadConfig, resolveConfigPath, configCandidates } = require('../src/config');
const { makeTempDir, writeConfigFile, baseConfig, removeDir } = require('./helpers');

const DEFAULT_MOCKS = {
  sendMessage: true,
  checkCode: true,
  insertViolationRecord: true,
  uploadViolation: true,
  queryApplication: true,
  teaManage: true,
  userStrategy: true,
  devStrategy: true,
  wobSite: true,
  appSite: true,
  dcpUpload: true,
};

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
  fs.writeFileSync(badJson, '{ "listen": ');
  assert.throws(() => loadConfig(badJson), /config: invalid JSON/);

  const notObject = path.join(dir, 'array.json');
  fs.writeFileSync(notObject, '[]');
  assert.throws(() => loadConfig(notObject), /config: top level must be a JSON object/);
});

test('loadConfig applies the documented listener and mock defaults', t => {
  const { file } = configCase(t, { listen: {} });
  const config = loadConfig(file);
  assert.equal(config.httpPort, null);
  assert.equal(config.httpsPort, 443);
  assert.equal(config.privatePort, 44752);
  assert.deepEqual(config.mocks, DEFAULT_MOCKS);
});

test('loadConfig only accepts listen and mocks top-level fields', t => {
  assertConfigError(t, {}, /listen must be an object/);
  assertConfigError(t, { listen: 'nope' }, /listen must be an object/);
  assertConfigError(t, { ...baseConfig(), extra: true }, /unknown field "extra"/);
  assertConfigError(
    t,
    { listen: { httpPort: 0, httpsPort: null, privatePort: null, dns: ['1.1.1.1'] } },
    /listen: unknown field "dns"/,
  );

  for (const legacy of ['httpPort', 'httpsPort', 'cert', 'dns', 'apk', 'routes']) {
    assertConfigError(t, { ...baseConfig(), [legacy]: null }, new RegExp(`unknown field "${legacy}"`));
  }
});

test('loadConfig requires at least one listener', t => {
  assertConfigError(
    t,
    { listen: { httpPort: null, httpsPort: null, privatePort: null } },
    /at least one of/,
  );
});

test('loadConfig validates every port and allows null to disable', t => {
  for (const value of ['80', -1, 70000, 80.5]) {
    assertConfigError(t, baseConfig({ httpPort: value }), /listen\.httpPort must be an integer/);
    assertConfigError(t, baseConfig({ httpsPort: value }), /listen\.httpsPort must be an integer/);
    assertConfigError(t, baseConfig({ privatePort: value }), /listen\.privatePort must be an integer/);
  }

  const { file } = configCase(t, baseConfig({ httpPort: null, httpsPort: 18443, privatePort: 0 }));
  const config = loadConfig(file);
  assert.equal(config.httpPort, null);
  assert.equal(config.httpsPort, 18443);
  assert.equal(config.privatePort, 0);
});

test('loadConfig validates the mock toggles', t => {
  const { file } = configCase(t, { ...baseConfig(), mocks: { teaManage: false } });
  const config = loadConfig(file);
  assert.deepEqual(config.mocks, { ...DEFAULT_MOCKS, teaManage: false });

  assertConfigError(t, { ...baseConfig(), mocks: 'nope' }, /mocks must be an object/);
  assertConfigError(t, { ...baseConfig(), mocks: [] }, /mocks must be an object/);
  assertConfigError(t, { ...baseConfig(), mocks: { other: true } }, /mocks: unknown field "other"/);
  assertConfigError(t, { ...baseConfig(), mocks: { userStrategy: 1 } }, /mocks\.userStrategy must be a boolean/);
});

test('loadConfig keeps explicit ports and the config path', t => {
  const { file } = configCase(t, baseConfig({ httpPort: 18080, httpsPort: 18443, privatePort: 44753 }));
  const config = loadConfig(file);
  assert.equal(config.configPath, path.resolve(file));
  assert.equal(config.httpPort, 18080);
  assert.equal(config.httpsPort, 18443);
  assert.equal(config.privatePort, 44753);
});

test('loadConfig tolerates a UTF-8 BOM', t => {
  const { file } = configCase(t, '\uFEFF' + JSON.stringify(baseConfig({ httpPort: 18082 })));
  assert.equal(loadConfig(file).httpPort, 18082);
});

test('configCandidates looks next to the working directory first, then the data roots', () => {
  const srcDir = path.dirname(require.resolve('../src/config.js'));
  const cwd = path.resolve('tekit-test-cwd');
  assert.deepEqual(configCandidates(cwd), [
    path.resolve(cwd, 'data', 'config', 'network.json'),
    path.resolve(srcDir, '..', '..', '..', 'data', 'config', 'network.json'),
    path.resolve(srcDir, '..', '..', 'data', 'config', 'network.json'),
  ]);
});

test('resolveConfigPath prefers data/config/network.json under the working directory', t => {
  const dir = makeTempDir('tekit-network-search-');
  t.after(() => removeDir(dir));
  const file = writeConfigFile(dir, baseConfig());
  assert.equal(resolveConfigPath(dir), path.resolve(file));
});

test('loadConfig resolves data/config/network.json from the working directory', t => {
  const dir = makeTempDir('tekit-network-cwd-');
  const previous = process.cwd();
  t.after(() => {
    process.chdir(previous);
    removeDir(dir);
  });
  const file = writeConfigFile(dir, baseConfig({ httpPort: 18083 }));
  process.chdir(dir);

  const config = loadConfig();
  assert.equal(config.configPath, path.resolve(file));
  assert.equal(config.httpPort, 18083);
});

test('data/config.examples/network.json documents the new listener and mock structure', () => {
  const examplePath = path.join(__dirname, '..', '..', '..', 'data', 'config.examples', (__filename.includes('network') ? 'network.json' : 'installer.json'));
  const config = loadConfig(examplePath);
  assert.equal(config.httpPort, null);
  assert.equal(config.httpsPort, 443);
  assert.equal(config.privatePort, 44752);
  assert.deepEqual(config.mocks, DEFAULT_MOCKS);
});
