'use strict';

const assert = require('node:assert/strict');
const zlib = require('node:zlib');
const { test } = require('node:test');

const {
  JSON_CONTENT_TYPE,
  MAX_REWRITE_BODY_BYTES,
  rewriteLoginWay,
} = require('../rewrites');

function origin(body, headers = { 'content-type': 'application/json;charset=utf-8' }) {
  return {
    status: 200,
    headers,
    body: Buffer.isBuffer(body) ? body : Buffer.from(body, 'utf8'),
  };
}

test('the login-way rewrite sets the field and keeps the rest of the answer', () => {
  const response = rewriteLoginWay(origin(
    '{"data":{"isMessageLogin":0,"other":"x"},"status":"200"}',
  ));
  const root = JSON.parse(response.body.toString('utf8'));
  assert.equal(root.status, '200');
  assert.equal(root.data.isMessageLogin, 1);
  assert.equal(root.data.other, 'x');
});

test('a missing field is added and the payload status is not consulted', () => {
  const missing = rewriteLoginWay(origin('{"data":{"other":"x"},"status":"200"}'));
  assert.equal(JSON.parse(missing.body.toString('utf8')).data.isMessageLogin, 1);

  const failedStatus = rewriteLoginWay(origin('{"data":{"other":"x"},"status":"500"}'));
  assert.equal(JSON.parse(failedStatus.body.toString('utf8')).data.isMessageLogin, 1);
});

test('missing or null data becomes an object with the field', () => {
  for (const body of ['{"status":"200"}', '{"data":null,"status":"200"}']) {
    const response = rewriteLoginWay(origin(body));
    assert.equal(JSON.parse(response.body.toString('utf8')).data.isMessageLogin, 1);
  }
});

test('non-object data and non-200 answers are left unchanged', () => {
  assert.equal(rewriteLoginWay(origin('{"data":[],"status":"200"}')), null);
  assert.equal(rewriteLoginWay(origin('{"data":"x"}')), null);
  assert.equal(rewriteLoginWay({
    status: 500,
    headers: { 'content-type': 'application/json' },
    body: Buffer.from('{"data":{}}'),
  }), null);
});

test('gzip is decoded before rewriting and removed from the answer headers', () => {
  const body = zlib.gzipSync(Buffer.from('{"data":{},"status":"200"}'));
  const response = rewriteLoginWay(origin(body, {
    'content-type': 'application/json',
    'content-encoding': 'gzip',
    'content-length': String(body.length),
  }));
  assert.equal(response.headers['content-encoding'], undefined);
  assert.equal(response.headers['content-length'], undefined);
  assert.equal(JSON.parse(response.body.toString('utf8')).data.isMessageLogin, 1);
});

test('an answer without a content type gets the JSON type', () => {
  const response = rewriteLoginWay(origin('{"data":{}}', {}));
  assert.equal(response.headers['content-type'], JSON_CONTENT_TYPE);
});

test('other encodings, invalid JSON and oversized bodies are left unchanged', () => {
  assert.equal(rewriteLoginWay(origin(Buffer.from('{"data":{}}'), {
    'content-encoding': 'br',
  })), null);
  assert.equal(rewriteLoginWay(origin('not json')), null);
  assert.equal(rewriteLoginWay(origin('["x"]')), null);
  assert.equal(
    rewriteLoginWay(origin(Buffer.alloc(MAX_REWRITE_BODY_BYTES + 1, 'x'))),
    null,
  );
});
