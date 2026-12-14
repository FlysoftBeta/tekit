'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { test } = require('node:test');

const {
  DEFAULT_CONFIG_REL,
  DEFAULT_PRIVATE_PORT,
  configCandidates,
  loadConfig,
  resolveConfigPath,
} = require('../config');
const { DEFAULT_MOCKS } = require('../routes');
const {
  BOOT_DIR,
  CERT_PATH,
  EXAMPLE_CONFIG,
  REPO_ROOT,
  baseConfig,
  makeTempDir,
  removeDir,
  writeConfigFile,
} = require('./helpers');

function configCase(t, raw) {
  const dir = makeTempDir('tekit-rewriter-config-');
  t.after(() => removeDir(dir));
  return { dir, file: writeConfigFile(dir, raw) };
}

function assertConfigError(t, raw, pattern) {
  const { file } = configCase(t, raw);
  assert.throws(() => loadConfig(file), pattern);
}

test('loadConfig applies listener, cert, mock and upstream defaults', t => {
  const dir = makeTempDir('tekit-rewriter-defaults-');
  t.after(() => removeDir(dir));

  // A minimal source layout: the default cert is develop/release/cert/iflytek.pem,
  // resolved against the config directory.
  fs.mkdirSync(path.join(dir, 'boot', 'config'), { recursive: true });
  fs.mkdirSync(path.join(dir, 'mock'));
  const certPath = path.join(dir, 'develop', 'release', 'cert', 'iflytek.pem');
  fs.mkdirSync(path.dirname(certPath), { recursive: true });
  fs.writeFileSync(certPath, 'placeholder');
  const file = path.join(dir, 'boot', 'config', 'rewriter.json');
  fs.writeFileSync(file, '{}');

  const config = loadConfig(file);
  assert.equal(config.configPath, path.resolve(file));
  assert.equal(config.httpPort, 80);
  assert.equal(config.httpsPort, 443);
  assert.equal(config.privatePort, DEFAULT_PRIVATE_PORT);
  assert.equal(config.cert, path.resolve(certPath));
  assert.deepEqual(config.mocks, DEFAULT_MOCKS);
  assert.equal(config.upstream, true);
});

test('loadConfig accepts listen with only defaults and the example config', t => {
  const config = loadConfig(configCase(t, { cert: CERT_PATH }).file);
  assert.equal(config.httpPort, 80);
  assert.equal(config.httpsPort, 443);
  assert.equal(config.privatePort, DEFAULT_PRIVATE_PORT);

  const example = loadConfig(EXAMPLE_CONFIG);
  assert.equal(example.httpPort, 80);
  assert.equal(example.httpsPort, 443);
  assert.equal(example.privatePort, 44752);
  assert.deepEqual(example.mocks, DEFAULT_MOCKS);
  assert.equal(example.upstream, true);
  assert.equal(example.cert, path.resolve(REPO_ROOT, 'develop', 'release', 'cert', 'iflytek.pem'));
});

test('loadConfig only accepts listen, cert, mocks and upstream', t => {
  assertConfigError(t, { ...baseConfig(), extra: true }, /unknown field "extra"/);
  for (const legacy of ['mockDir', 'httpPort', 'httpsPort', 'privatePort', 'routes']) {
    assertConfigError(t, { ...baseConfig(), [legacy]: null }, new RegExp(`unknown field "${legacy}"`));
  }
  assertConfigError(t, { ...baseConfig(), listen: { otherPort: 1 } }, /listen: unknown field "otherPort"/);
});

test('loadConfig requires an object listen and at least one listener', t => {
  assertConfigError(t, { ...baseConfig(), listen: 'nope' }, /listen must be an object/);
  assertConfigError(t, { ...baseConfig(), listen: null }, /listen must be an object/);
  assertConfigError(t, { ...baseConfig(), listen: [] }, /listen must be an object/);
  assertConfigError(
    t,
    { listen: { httpPort: null, httpsPort: null, privatePort: null }, cert: CERT_PATH },
    /at least one of listen\.httpPort, listen\.httpsPort and listen\.privatePort/,
  );

  const privateDefault = loadConfig(configCase(t, {
    listen: { httpPort: null, httpsPort: null },
    cert: CERT_PATH,
  }).file);
  assert.equal(privateDefault.httpPort, null);
  assert.equal(privateDefault.httpsPort, null);
  assert.equal(privateDefault.privatePort, DEFAULT_PRIVATE_PORT);
});

test('loadConfig validates every port and allows null or 0 to disable/bind ephemeral', t => {
  for (const value of ['80', -1, 65536, 80.5, 1.5, true]) {
    assertConfigError(t, baseConfig({ listen: { httpPort: value } }), /listen\.httpPort must be an integer/);
    assertConfigError(t, baseConfig({ listen: { httpsPort: value, httpPort: null } }), /listen\.httpsPort must be an integer/);
    assertConfigError(t, baseConfig({ listen: { privatePort: value, httpPort: null } }), /listen\.privatePort must be an integer/);
  }

  const config = loadConfig(configCase(t, baseConfig({ listen: { httpPort: null, httpsPort: 0 } })).file);
  assert.equal(config.httpPort, null);
  assert.equal(config.httpsPort, 0);

  const httpOnly = loadConfig(configCase(t, baseConfig({ listen: { httpPort: 0, httpsPort: null } })).file);
  assert.equal(httpOnly.httpPort, 0);
  assert.equal(httpOnly.httpsPort, null);
  assert.equal(httpOnly.privatePort, null);

  const privateOnly = loadConfig(configCase(t, baseConfig({
    listen: { httpPort: null, httpsPort: null, privatePort: 0 },
  })).file);
  assert.equal(privateOnly.httpPort, null);
  assert.equal(privateOnly.httpsPort, null);
  assert.equal(privateOnly.privatePort, 0);

  const disabled = loadConfig(configCase(t, baseConfig({
    listen: { privatePort: null },
  })).file);
  assert.equal(disabled.privatePort, null);
});

test('loadConfig validates individual mock toggles and fills the rest', t => {
  const config = loadConfig(configCase(t, { ...baseConfig(), mocks: { userStrategy: false } }).file);
  assert.deepEqual(config.mocks, { ...DEFAULT_MOCKS, userStrategy: false });

  const rewrite = loadConfig(configCase(t, { ...baseConfig(), mocks: { loginWay: false } }).file);
  assert.deepEqual(rewrite.mocks, { ...DEFAULT_MOCKS, loginWay: false });

  assertConfigError(t, { ...baseConfig(), mocks: 'nope' }, /mocks must be an object/);
  assertConfigError(t, { ...baseConfig(), mocks: [] }, /mocks must be an object/);
  assertConfigError(t, { ...baseConfig(), mocks: null }, /mocks must be an object/);
  assertConfigError(t, { ...baseConfig(), mocks: { other: true } }, /mocks: unknown field "other"/);
  assertConfigError(t, { ...baseConfig(), mocks: { userStrategy: 1 } }, /mocks\.userStrategy must be a boolean/);
});

test('loadConfig validates cert and upstream types', t => {
  assertConfigError(t, { ...baseConfig(), cert: 1 }, /cert must be a non-empty path string/);
  assertConfigError(t, { ...baseConfig(), cert: '   ' }, /cert must be a non-empty path string/);
  assertConfigError(t, { ...baseConfig(), upstream: 'yes' }, /upstream must be a boolean/);

  const config = loadConfig(configCase(t, { ...baseConfig(), upstream: false }).file);
  assert.equal(config.upstream, false);
});

test('loadConfig fails clearly for missing, invalid or non-object JSON', t => {
  const dir = makeTempDir('tekit-rewriter-bad-');
  t.after(() => removeDir(dir));

  assert.throws(
    () => loadConfig(path.join(dir, 'absent.json')),
    /config: cannot read .*absent\.json/,
  );

  const badJson = path.join(dir, 'bad.json');
  fs.writeFileSync(badJson, '{ "listen": ');
  assert.throws(() => loadConfig(badJson), /config: invalid JSON/);

  const arrayJson = path.join(dir, 'array.json');
  fs.writeFileSync(arrayJson, '[]');
  assert.throws(() => loadConfig(arrayJson), /config: top level must be a JSON object/);
});

test('loadConfig tolerates a UTF-8 BOM', t => {
  const { file } = configCase(t, '\uFEFF' + JSON.stringify(baseConfig({ listen: { httpPort: 18080 } })));
  assert.equal(loadConfig(file).httpPort, 18080);
});

test('configCandidates and resolveConfigPath find boot/config/rewriter.json', t => {
  const cwd = path.resolve('tekit-rewriter-test-cwd');
  const candidates = configCandidates(cwd);
  assert.equal(candidates[0], path.resolve(cwd, DEFAULT_CONFIG_REL));
  assert.ok(candidates.includes(path.resolve(cwd, 'config', 'rewriter.json')));
  assert.ok(candidates.includes(path.resolve(BOOT_DIR, 'config', 'rewriter.json')));

  const dir = makeTempDir('tekit-rewriter-search-');
  t.after(() => removeDir(dir));
  const file = path.join(dir, 'boot', 'config', 'rewriter.json');
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, JSON.stringify(baseConfig()));
  assert.equal(resolveConfigPath(dir), path.resolve(file));
});
