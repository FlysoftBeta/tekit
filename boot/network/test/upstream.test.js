'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');

const { RELAY_HOSTS, createUpstream } = require('../src/upstream');

test('the passthrough relay only reaches the MDM origin', () => {
  assert.deepEqual([...RELAY_HOSTS], ['api.changyan.com']);
});

test('the passthrough relay refuses other hosts before connecting', async (t) => {
  const upstream = createUpstream();
  t.after(() => upstream.close());
  for (const url of [
    'http://127.0.0.1:8080/',
    'https://[::1]/',
    'https://example.com/mdm/dev/queryApplicationByConditionV7',
    'https://api.changyan.com.evil.test/',
  ]) {
    await assert.rejects(upstream.relay({ url }), /is not allowed/, url);
  }
});
