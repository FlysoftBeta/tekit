'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { test } = require('node:test');
const { loadConfig, resolveConfigPath, configCandidates } = require('../src/config');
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
  fs.writeFileSync(badJson, '{ "listen": ');
  assert.throws(() => loadConfig(badJson), /config: invalid JSON/);

  const notObject = path.join(dir, 'array.json');
  fs.writeFileSync(notObject, '[]');
  assert.throws(() => loadConfig(notObject), /config: top level must be a JSON object/);
});

test('loadConfig only accepts the listen block', t => {
  assertConfigError(t, {}, /listen must be an object/);
  assertConfigError(t, { listen: 'nope' }, /listen must be an object/);
  assertConfigError(t, { ...baseConfig(), extra: true }, /unknown field "extra"/);
  assertConfigError(
    t,
    { listen: { httpPort: 0, httpsPort: null, dns: ['1.1.1.1'] } },
    /listen: unknown field "dns"/,
  );

  for (const legacy of ['httpPort', 'httpsPort', 'cert', 'dns', 'apk', 'routes']) {
    assertConfigError(t, { ...baseConfig(), [legacy]: null }, new RegExp(`unknown field "${legacy}"`));
  }
});

test('loadConfig requires httpPort and httpsPort and at least one listener', t => {
  assertConfigError(t, { listen: { httpsPort: null } }, /listen\.httpPort is required/);
  assertConfigError(t, { listen: { httpPort: 0 } }, /listen\.httpsPort is required/);
  assertConfigError(t, { listen: { httpPort: null, httpsPort: null } }, /at least one of/);
});

test('loadConfig validates ports', t => {
  for (const value of ['80', -1, 70000, 80.5]) {
    assertConfigError(t, baseConfig({ httpPort: value }), /listen\.httpPort must be an integer/);
  }
  assertConfigError(t, baseConfig({ httpsPort: '443' }), /listen\.httpsPort must be an integer/);
});

test('loadConfig normalizes a valid config without rewriting the ports', t => {
  const { file } = configCase(t, baseConfig({ httpPort: 18080, httpsPort: 18443 }));
  const config = loadConfig(file);
  assert.equal(config.configPath, path.resolve(file));
  assert.equal(config.httpPort, 18080);
  assert.equal(config.httpsPort, 18443);

  const httpOnly = loadConfig(configCase(t, baseConfig()).file);
  assert.equal(httpOnly.httpPort, 0);
  assert.equal(httpOnly.httpsPort, null);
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
