'use strict';

const assert = require('node:assert/strict');
const { test } = require('node:test');

const { parseArgs } = require('../index');

test('parseArgs defaults to the built-in config search', () => {
  assert.deepEqual(parseArgs([]), { configPath: null, help: false });
});

test('parseArgs accepts --config in both forms', () => {
  assert.deepEqual(parseArgs(['--config', 'a.json']), { configPath: 'a.json', help: false });
  assert.deepEqual(parseArgs(['--config=b.json']), { configPath: 'b.json', help: false });
});

test('parseArgs accepts help and rejects invalid arguments', () => {
  assert.deepEqual(parseArgs(['--help']), { configPath: null, help: true });
  assert.deepEqual(parseArgs(['-h']), { configPath: null, help: true });

  assert.throws(() => parseArgs(['--config']), /--config requires a path/);
  assert.throws(() => parseArgs(['--config=']), /--config requires a path/);
  assert.throws(
    () => parseArgs(['--config', 'a.json', '--config', 'b.json']),
    /--config specified more than once/,
  );
  assert.throws(() => parseArgs(['--port', '80']), /unknown argument "--port"/);
});
