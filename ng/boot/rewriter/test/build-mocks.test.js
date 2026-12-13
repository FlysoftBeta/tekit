'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { test } = require('node:test');

const { buildMocks, readMockDir, renderMocks } = require('../../scripts/build-mocks');
const { REWRITER_DIR, makeTempDir, removeDir } = require('./helpers');

const MOCK_DATA = path.join(REWRITER_DIR, 'mock.data.js');

test('the committed mock.data.js is up to date with mock/*.json', () => {
  assert.equal(fs.readFileSync(MOCK_DATA, 'utf8'), renderMocks());
});

test('readMockDir embeds every repository mock as a JSON string', () => {
  const bodies = readMockDir();
  assert.deepEqual(Object.keys(bodies), ['appsite', 'dev', 'teamanage', 'user', 'wob']);
  for (const body of Object.values(bodies)) {
    assert.equal(typeof body, 'string');
    JSON.parse(body);
  }
});

test('buildMocks writes a loadable CommonJS module', t => {
  const dir = makeTempDir('tekit-rewriter-mocks-');
  t.after(() => removeDir(dir));
  const output = path.join(dir, 'nested', 'mock.data.js');

  const result = buildMocks({ output });
  assert.equal(result.output, output);
  assert.equal(result.mocks.length, 5);
  assert.equal(fs.readFileSync(output, 'utf8'), renderMocks());

  const loaded = require(output);
  assert.deepEqual(Object.keys(loaded), ['appsite', 'dev', 'teamanage', 'user', 'wob']);
  assert.equal(JSON.parse(loaded.teamanage).status, '200');
});

test('buildMocks fails clearly for a missing, empty or invalid mock directory', t => {
  const dir = makeTempDir('tekit-rewriter-mocks-bad-');
  t.after(() => removeDir(dir));

  assert.throws(
    () => renderMocks(path.join(dir, 'absent')),
    /build-mocks: cannot read mock directory/,
  );

  const empty = path.join(dir, 'empty');
  fs.mkdirSync(empty);
  assert.throws(() => renderMocks(empty), /build-mocks: no \*\.json files/);

  const invalid = path.join(dir, 'invalid');
  fs.mkdirSync(invalid);
  fs.writeFileSync(path.join(invalid, 'bad.json'), '{');
  assert.throws(() => renderMocks(invalid), /build-mocks: .*bad\.json is not valid JSON/);
});
